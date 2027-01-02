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
(cd "$archive_directory" && sha256sum -- "$archive_filename" | cmp -s - "$archive_filename.sha256")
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
(cd "$archive_directory" && sha256sum -- "$archive_filename.blobs" | cmp -s - "$archive_filename.blobs.sha256")
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
python3 scripts/s3-snapshot.py manifest "$archive.blobs" > "$work/manifest"
if [[ "$backend" == s3 ]]; then
  python3 scripts/s3-snapshot.py preflight "$archive.blobs"
fi

# Hold a single, explicit transaction open until content read-back succeeds.
# A producer error or signal closes the pipe without COMMIT. In particular, do
# not use psql --single-transaction, which could commit a truncated SQL stream.
coproc RESTORE {
  docker compose exec -T database psql -X -qAt -U busystack -d busystack -v ON_ERROR_STOP=1
}
pid=$RESTORE_PID
exec 3>&"${RESTORE[1]}" 4<&"${RESTORE[0]}"
printf 'BEGIN;\n' >&3
docker compose exec -T database pg_restore --file=- --exit-on-error --no-owner --no-acl < "$archive" >&3
cat >&3 <<'SQL'
SET search_path = public, pg_catalog;
CREATE TEMP TABLE restored_objects (
  id uuid PRIMARY KEY, bytes bigint NOT NULL, checksum text NOT NULL
) ON COMMIT DROP;
COPY restored_objects FROM stdin;
SQL
cat "$work/manifest" >&3
cat >&3 <<'SQL'
\.
DO $recovery$
DECLARE
  affected integer;
BEGIN
  IF NOT EXISTS (SELECT 1 FROM dav_common_migrations.flyway_schema_history WHERE version='1' AND success)
     OR (SELECT count(DISTINCT version) FROM webdav_migrations.flyway_schema_history WHERE version IN ('1','2','3','4','5','6','7','8') AND success)<>8
     OR EXISTS (SELECT 1 FROM dav_common_migrations.flyway_schema_history WHERE NOT success OR version <> '1')
     OR EXISTS (SELECT 1 FROM webdav_migrations.flyway_schema_history WHERE NOT success OR version NOT IN ('1','2','3','4','5','6','7','8','9','10','11','12')) THEN
    RAISE EXCEPTION 'Unsupported migration history. Keep the application stopped.';
  END IF;
  IF EXISTS (
    SELECT 1 FROM public.file_objects b FULL JOIN restored_objects r USING(id)
    WHERE b.id IS NULL OR (b.state='PUBLISHED' AND
      (r.id IS NULL OR r.bytes<>b.bytes OR r.checksum IS DISTINCT FROM b.checksum OR
       NOT EXISTS (SELECT FROM public.file_versions v WHERE v.object_id=b.id)))
  ) THEN
    RAISE EXCEPTION 'Object inventory, size or digest differs from backup metadata';
  END IF;
  IF EXISTS (
    SELECT 1 FROM public.file_versions v
      JOIN public.file_nodes n ON (n.owner_id,n.id)=(v.owner_id,v.node_id)
      LEFT JOIN public.file_objects b ON (b.owner_id,b.id)=(v.owner_id,v.object_id)
    WHERE n.folder OR (n.purged_at IS NULL AND b.state IS DISTINCT FROM 'PUBLISHED')
      OR (n.purged_at IS NOT NULL AND v.object_id IS NOT NULL)
  ) OR EXISTS (
    SELECT 1 FROM public.file_nodes WHERE NOT folder
      AND (current_version IS NULL)<>(purged_at IS NOT NULL)
  ) THEN
    RAISE EXCEPTION 'Invalid current, retained or deleted file version';
  END IF;
  IF EXISTS (
    SELECT FROM public.file_quota q FULL JOIN (
      SELECT v.owner_id,sum(b.bytes) AS retained FROM public.file_versions v
        JOIN public.file_objects b ON b.id=v.object_id GROUP BY v.owner_id
    ) totals USING(owner_id)
    WHERE q.used IS DISTINCT FROM COALESCE(totals.retained,0)
  ) THEN
    RAISE EXCEPTION 'Restored quota does not match retained versions';
  END IF;
  -- These deadlines belong to the source store. A verified empty restore
  -- volume or bucket never inherits delayed deletes for the old destination.
  IF to_regclass('public.file_retired_keys') IS NOT NULL THEN
    DELETE FROM public.file_retired_keys;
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
\echo inventory_verified
SQL
# pg_restore may issue SELECT set_config(...) or SELECT setval(...).
while IFS= read -r line <&4; do
  if [[ "$line" == inventory_verified ]]; then break; fi
done
[[ "$line" == inventory_verified ]]
if [[ "$backend" == s3 ]]; then
  python3 scripts/s3-snapshot.py restore "$archive.blobs" "$work/manifest"
else
  docker compose run -T --rm --no-deps --entrypoint bash application -ec '
    cd /var/lib/busystack
    test -z "$(find . -mindepth 1 -print -quit)"
    tar --no-same-owner --exclude="*.part" -xf -
    sync
  ' < "$archive.blobs"
  docker compose run -T --rm --no-deps --entrypoint bash application -ec '
    cd /var/lib/busystack
    while read -r id length digest; do
      test "$(stat -c %s "$id")" = "$length"
      sha256sum --check --status <<< "$digest  $id"
    done
  ' < "$work/manifest"
fi
printf 'COMMIT;\n\\q\n' >&3
wait "$pid"
printf 'Restored database, disabled all accounts, changed recovery epoch, removed DAV credentials, passkeys and OAuth grants, and revoked refresh families.\n'
printf 'Keep every application instance stopped. Verify each user identity, then use the documented local or external offline account-recovery command to enable only that verified account. Later schemas require a reviewed recovery procedure.\n'
