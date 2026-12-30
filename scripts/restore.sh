#!/usr/bin/env bash
set -euo pipefail
umask 077

if [[ $# != 1 ]]; then
  printf 'Usage: %s ARCHIVE_PATH\nRestore requires a stopped application and an empty database.\n' "$0" >&2
  exit 2
fi
archive=$1
test -r "$archive"
test -r "$archive.sha256"
archive_directory=$(dirname -- "$archive")
archive_filename=$(basename -- "$archive")
(cd "$archive_directory" && sha256sum --check --status "$archive_filename.sha256")
running=$(docker compose ps --status running --services)
while IFS= read -r service; do
  if [[ "$service" == application ]]; then
    printf 'Stop the application before restoring; database must remain running.\n' >&2
    exit 2
  fi
done <<< "$running"
table_count=$(docker compose exec -T database psql --username postgres --dbname busystack --no-psqlrc --tuples-only --no-align --set ON_ERROR_STOP=1 --command "SELECT count(*) FROM pg_tables WHERE schemaname NOT IN ('pg_catalog','information_schema');")
if [[ "$table_count" != 0 ]]; then
  printf 'Restore target is not empty. Use an isolated, newly initialized database; this script does not delete existing data.\n' >&2
  exit 2
fi
backend=${BUSYSTACK_STORAGE:-filesystem}
# Resolve the actual application profile without logging the generated Compose configuration.
docker compose config --format json | python3 -c '
import json, os, sys
service=json.load(sys.stdin)["services"]["application"].get("environment", {})
if service.get("BUSYSTACK_STORAGE","filesystem") != sys.argv[1]:
    sys.exit("Select the same storage backend in Compose and the operator environment")
if sys.argv[1]=="s3" and service.get("BUSYSTACK_S3_BUCKET") != os.environ["BUSYSTACK_S3_BUCKET"]:
    sys.exit("Check the configured private bucket")
' "$backend"
[[ "$backend" =~ ^(filesystem|s3)$ ]]
(cd "$archive_directory" && sha256sum --check --status "$archive_filename.blobs.sha256")
if [[ "$backend" == s3 ]]; then
  python3 scripts/s3-snapshot.py preflight "$archive.blobs"
else
docker compose run -T --rm --no-deps --entrypoint bash application -ec '
  cd /var/lib/busystack
  test -z "$(find . -mindepth 1 -print -quit)"
  tar --no-same-owner -xf -
  sync
' < "$archive.blobs"
fi
docker compose exec -T database pg_restore --username postgres --role busystack --dbname busystack --exit-on-error --single-transaction --no-owner --no-acl < "$archive"
docker compose exec -T database psql --username postgres --dbname busystack --no-psqlrc --set ON_ERROR_STOP=1 --single-transaction <<'SQL'
DO $recovery$
DECLARE
  affected integer;
BEGIN
  IF NOT EXISTS (SELECT 1 FROM dav_common_migrations.flyway_schema_history WHERE version='1' AND success)
     OR NOT EXISTS (SELECT 1 FROM webdav_migrations.flyway_schema_history WHERE version='8' AND success)
     OR EXISTS (SELECT 1 FROM dav_common_migrations.flyway_schema_history WHERE NOT success OR version <> '1')
     OR EXISTS (SELECT 1 FROM webdav_migrations.flyway_schema_history WHERE NOT success OR version NOT IN ('1','2','3','4','5','6','7','8')) THEN
    RAISE EXCEPTION 'Unsupported migration history. Keep the application stopped.';
  END IF;
  DELETE FROM public.file_downloads;
  DELETE FROM public.file_pages;
  DELETE FROM public.file_shared_tokens;
  DELETE FROM public.file_locks;
  DELETE FROM public.file_uploads;
  UPDATE public.file_objects SET state='CLEANUP',deadline=now() WHERE state='STAGING';
  UPDATE public.file_quota SET reserved=0;
  IF to_regclass('public.installation_state') IS NOT NULL THEN
    UPDATE installation_state SET code_verifier=NULL,expires_at=NULL,failed_attempts=0,
      initialized=initialized OR EXISTS(SELECT 1 FROM accounts),
      welcome_completed_at=CASE WHEN initialized THEN now() ELSE welcome_completed_at END;
  END IF;
  UPDATE system_state SET recovery_epoch = gen_random_uuid();
  GET DIAGNOSTICS affected = ROW_COUNT;
  IF affected <> 1 THEN
    RAISE EXCEPTION 'Expected exactly one system_state row';
  END IF;
  DELETE FROM dav_credentials;
  UPDATE accounts SET enabled = false;
  IF to_regclass('public.oauth_refresh_families') IS NOT NULL THEN
    UPDATE oauth_refresh_families SET revoked_at = COALESCE(revoked_at, now());
  END IF;
  IF to_regclass('public.oauth2_authorization') IS NOT NULL THEN
    DELETE FROM oauth2_authorization;
    DELETE FROM oauth2_authorization_consent;
  END IF;
  IF to_regclass('public.user_credentials') IS NOT NULL THEN
    DELETE FROM user_credentials;
    DELETE FROM user_entities;
  END IF;
  IF to_regclass('public.external_identities') IS NOT NULL THEN
    UPDATE external_identities SET last_verified_at = timestamptz '1970-01-01 00:00:00+00';
  END IF;
  IF to_regclass('public.browser_issuance_intents') IS NOT NULL THEN
    DELETE FROM browser_issuance_intents;
  END IF;
  IF to_regclass('public.browser_flow_state') IS NOT NULL THEN
    DELETE FROM browser_flow_state;
  END IF;
  IF to_regclass('public.spring_session') IS NOT NULL THEN
    DELETE FROM spring_session;
    DELETE FROM account_recovery_codes;
    DELETE FROM webauthn_ceremonies;
    DELETE FROM login_throttle;
    UPDATE accounts SET security_epoch = gen_random_uuid();
    INSERT INTO security_audit(action,outcome) VALUES ('DATABASE_RESTORE','SUCCESS');
  END IF;
END;
$recovery$;
SQL
# Compare every retained blob to PostgreSQL before permitting the service to start.
if [[ "$backend" == s3 ]]; then
  python3 scripts/s3-snapshot.py restore "$archive.blobs"
else
docker compose exec -T database psql --username postgres --dbname busystack --no-psqlrc --tuples-only --no-align --set ON_ERROR_STOP=1 --command "SELECT checksum || '  ' || id FROM file_objects WHERE state='PUBLISHED'" |
  docker compose run -T --rm --no-deps --entrypoint bash application -ec '
    cd /var/lib/busystack
    while IFS= read -r item; do
      [[ $item =~ ^[0-9a-f]{64}[[:space:]]{2}[0-9a-f-]{36}$ ]]
      sha256sum --check --status <<< "$item"
    done'
fi
printf 'Restored database, disabled all accounts, changed recovery epoch, removed DAV credentials, passkeys and OAuth grants, and revoked refresh families.\n'
printf 'Keep every application instance stopped. Verify each user identity, then use the documented local or external offline account-recovery command to enable only that verified account. Later schemas require a reviewed recovery procedure.\n'
