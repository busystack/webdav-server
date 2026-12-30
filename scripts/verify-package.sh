#!/usr/bin/env bash
set -euo pipefail
umask 077
dir=$(mktemp -d)
cp -R target/distribution/. "$dir"
cd "$dir"
sha256sum -c SHA256SUMS
docker load -i image.tar.gz
set -a
source image.env
set +a
test "$(docker inspect --format '{{.Id}}' "$BUSYSTACK_APPLICATION_IMAGE")" = "$(cat image.id)"
export BUSYSTACK_PUBLIC_BASE_URL=https://localhost/team BUSYSTACK_ISSUER=https://localhost/team
export BUSYSTACK_DATABASE_PASSWORD_FILE="$dir/service" BUSYSTACK_POSTGRES_ADMIN_PASSWORD_FILE="$dir/admin"
openssl rand -hex 32 > service
openssl rand -hex 32 > admin
chmod 0444 service admin
chmod 0755 scripts/init-db.sh
export COMPOSE_PROJECT_NAME="bswebdav${GITHUB_RUN_ID:?}${GITHUB_RUN_ATTEMPT:?}"
original="$COMPOSE_PROJECT_NAME"
cleanup() {
  docker compose -p "$original" down -v --remove-orphans
  docker compose -p "${original}restore" down -v --remove-orphans
  rm -rf -- "$dir"
}
trap cleanup EXIT
sql() { docker compose exec -T database psql -X -qAt -v ON_ERROR_STOP=1 -U postgres -d busystack "$@"; }
docker compose up -d --wait --wait-timeout 180
sql <<'SQL'
INSERT INTO public.accounts(id,username,display_name) VALUES ('00000000-0000-4000-8000-000000000001','fixture','Example');
INSERT INTO public.dav_credentials(id,account_id,label,verifier,expires_at) SELECT gen_random_uuid(),id,'test','fixture',now()+interval '1 day' FROM public.accounts;
INSERT INTO public.file_nodes(id,owner_id,folder,name) VALUES ('00000000-0000-4000-8000-000000000002','00000000-0000-4000-8000-000000000001',true,'');
INSERT INTO public.file_nodes(id,owner_id,parent_id,folder,name) VALUES ('00000000-0000-4000-8000-000000000003','00000000-0000-4000-8000-000000000001','00000000-0000-4000-8000-000000000002',false,'sample');
INSERT INTO public.file_objects(id,owner_id,bytes,state,checksum) VALUES ('00000000-0000-4000-8000-000000000004','00000000-0000-4000-8000-000000000001',3,'PUBLISHED',encode(sha256('abc'::bytea),'hex'));
INSERT INTO public.file_versions(id,owner_id,node_id,object_id,media_type) VALUES ('00000000-0000-4000-8000-000000000005','00000000-0000-4000-8000-000000000001','00000000-0000-4000-8000-000000000003','00000000-0000-4000-8000-000000000004','text/plain');
UPDATE public.file_nodes SET current_version='00000000-0000-4000-8000-000000000005' WHERE name='sample';
INSERT INTO public.file_quota(owner_id,used,quota) SELECT id,3,65536 FROM accounts;
SQL
epoch=$(sql -c 'SELECT recovery_epoch FROM public.system_state')
docker compose restart application
docker compose up -d --wait --wait-timeout 180
test "$(sql -c 'SELECT count(*) FROM public.dav_credentials')" = 1
test "$(sql -c 'SELECT recovery_epoch FROM public.system_state')" = "$epoch"
docker compose stop application
docker compose run -T --no-deps --rm --entrypoint bash application -ec 'printf abc > /var/lib/busystack/00000000-0000-4000-8000-000000000004'
bash scripts/backup.sh "$dir/snapshot"
export COMPOSE_PROJECT_NAME="${original}restore"
docker compose up -d --wait --wait-timeout 180 database
bash scripts/restore.sh "$dir/snapshot"
test "$(sql -c 'SELECT count(*) FROM public.dav_credentials')" = 0
test "$(sql -c 'SELECT count(*) FROM public.accounts WHERE NOT enabled')" = 1
test "$(sql -c 'SELECT recovery_epoch FROM public.system_state')" != "$epoch"
test "$(sql -c 'SELECT count(*) FROM public.file_versions')" = 1
docker compose up -d --wait --wait-timeout 180
echo "Packaged startup, restart and isolated restore passed."
