#!/usr/bin/env bash
set -euo pipefail
umask 077
dir=$(mktemp -d)
python3 scripts/candidate.py --extract "$dir"
cd "$dir"
sha256sum -c SHA256SUMS
docker load -i image.tar.gz
set -a
source image.env
set +a
python3 scripts/image-config.py --verify "$BUSYSTACK_APPLICATION_IMAGE"
if [[ ${BUSYSTACK_STORAGE:-filesystem} == filesystem ]]; then
  # Exercise the exact packaged classes as the image's unprivileged runtime user.
  docker run --rm -i --network none --read-only --cap-drop ALL --security-opt no-new-privileges \
    --tmpfs /tmp:size=48m,mode=1777 --tmpfs /store:size=1m,mode=0700,uid=10001,gid=10001 \
    --entrypoint bash "$BUSYSTACK_APPLICATION_IMAGE" -ec '
      cd /tmp
      cat > DiskPressure.java
      jar xf /opt/busystack/application.jar BOOT-INF/classes
      javac -J-XX:ActiveProcessorCount=1 -J-XX:TieredStopAtLevel=1 -cp BOOT-INF/classes -d . DiskPressure.java
      java -XX:ActiveProcessorCount=1 -XX:TieredStopAtLevel=1 -Xmx32m -cp .:BOOT-INF/classes org.busystack.webdav.DiskPressure
    ' <<'JAVA'
package org.busystack.webdav;
import java.io.*;
import java.nio.file.*;
import java.util.*;

public class DiskPressure {
  public static void main(String[] args) throws Exception {
    Path root=Path.of("/store");
    var store=new LocalBlobs(root);
    var original=UUID.randomUUID();
    store.write(original,new ByteArrayInputStream(new byte[]{73}),1);
    var interrupted=UUID.randomUUID();
    try {
      store.write(interrupted,new ByteArrayInputStream(new byte[2*1024*1024]),2*1024*1024);
      throw new AssertionError("Expected bounded mount to fill");
    } catch(IOException failure) {
      if(!failure.getMessage().contains("No space left on device"))throw failure;
    }
    if(Files.exists(root.resolve(interrupted.toString()))||Files.size(root.resolve(interrupted+".part"))==0)
      throw new AssertionError("Partial publication");
    store.remove(interrupted);
    store.remove(interrupted);
    try {
      store.write(original,new ByteArrayInputStream(new byte[]{17}),1);
      throw new AssertionError("Immutable object was replaced");
    } catch(FileAlreadyExistsException expected) {}
    try(var read=store.open(original)){
      if(read.read()!=73||read.read()!=-1)throw new AssertionError("Prior object changed");
    }
    store.remove(original);
    try(var entries=Files.list(root)){
      if(entries.findAny().isPresent())throw new AssertionError("Abandoned local bytes");
    }
    System.out.println("Packaged local ENOSPC, immutable collision and replayed cleanup passed");
  }
}
JAVA
fi
export BUSYSTACK_PUBLIC_BASE_URL=https://localhost/team BUSYSTACK_ISSUER=https://localhost/team
export BUSYSTACK_DATABASE_PASSWORD_FILE="$dir/service" BUSYSTACK_POSTGRES_ADMIN_PASSWORD_FILE="$dir/admin"
openssl rand -hex 32 > service
openssl rand -hex 32 > admin
chmod 0444 service admin
chmod 0755 scripts/init-db.sh
export COMPOSE_PROJECT_NAME="bswebdav${GITHUB_RUN_ID:?}${GITHUB_RUN_ATTEMPT:?}"
original="$COMPOSE_PROJECT_NAME"
if [[ ${BUSYSTACK_STORAGE:-filesystem} == s3 ]]; then
  export COMPOSE_FILE=compose.yaml:s3.yaml
  export BUSYSTACK_S3_ENDPOINT="${GARAGE_SOURCE_ENDPOINT:?}"
  cat > s3.yaml <<'YAML'
services:
  application:
    environment:
      BUSYSTACK_STORAGE: s3
      BUSYSTACK_S3_BUCKET: objects
      BUSYSTACK_S3_REGION: garage
      BUSYSTACK_S3_ENDPOINT: http://garage:3900
      AWS_ACCESS_KEY_ID: ${AWS_ACCESS_KEY_ID:?}
      AWS_SECRET_ACCESS_KEY: ${AWS_SECRET_ACCESS_KEY:?}
      AWS_EC2_METADATA_DISABLED: "true"
YAML
fi
cleanup() {
  if [[ ${BUSYSTACK_STORAGE:-filesystem} == s3 ]]; then
    docker network disconnect "${original}_default" "$GARAGE_SOURCE" || true
    docker network disconnect "${original}restore_default" "$GARAGE_RESTORE" || true
  fi
  docker compose -p "$original" down -v --remove-orphans
  docker compose -p "${original}restore" down -v --remove-orphans
  rm -rf -- "$dir"
}
trap cleanup EXIT
sql() { docker compose exec -T database psql -X -qAt -v ON_ERROR_STOP=1 -U postgres -d busystack "$@"; }
if [[ ${BUSYSTACK_STORAGE:-filesystem} == s3 ]]; then
  docker compose up -d --wait --wait-timeout 180 database
  docker network connect --alias garage "${original}_default" "$GARAGE_SOURCE"
fi
docker compose up -d --wait --wait-timeout 180
sql <<'SQL'
INSERT INTO public.accounts(id,username,display_name) VALUES ('00000000-0000-4000-8000-000000000001','fixture','Example');
INSERT INTO public.dav_credentials(id,account_id,label,verifier,expires_at) SELECT gen_random_uuid(),id,'test','fixture',now()+interval '1 day' FROM public.accounts;
INSERT INTO public.file_nodes(id,owner_id,folder,name) VALUES ('00000000-0000-4000-8000-000000000002','00000000-0000-4000-8000-000000000001',true,'');
INSERT INTO public.file_nodes(id,owner_id,parent_id,folder,name) VALUES ('00000000-0000-4000-8000-000000000003','00000000-0000-4000-8000-000000000001','00000000-0000-4000-8000-000000000002',false,'sample');
INSERT INTO public.file_objects(id,owner_id,bytes,state,checksum) VALUES ('00000000-0000-4000-8000-000000000004','00000000-0000-4000-8000-000000000001',3,'PUBLISHED',encode(sha256('abc'::bytea),'hex'));
INSERT INTO public.file_versions(id,owner_id,node_id,object_id,media_type) VALUES ('00000000-0000-4000-8000-000000000005','00000000-0000-4000-8000-000000000001','00000000-0000-4000-8000-000000000003','00000000-0000-4000-8000-000000000004','text/plain');
UPDATE public.file_nodes SET current_version='00000000-0000-4000-8000-000000000005' WHERE name='sample';
INSERT INTO public.file_quota(owner_id,used,quota) SELECT id,6,65536 FROM accounts;
INSERT INTO public.file_objects(id,owner_id,bytes,state,checksum) VALUES ('00000000-0000-4000-8000-000000000006','00000000-0000-4000-8000-000000000001',3,'PUBLISHED',encode(sha256('old'::bytea),'hex'));
INSERT INTO public.file_versions(id,owner_id,node_id,object_id,media_type) VALUES ('00000000-0000-4000-8000-000000000007','00000000-0000-4000-8000-000000000001','00000000-0000-4000-8000-000000000003','00000000-0000-4000-8000-000000000006','text/plain');
INSERT INTO public.file_nodes(id,owner_id,parent_id,folder,name,deleted_at)
  SELECT '00000000-0000-4000-8000-000000000008',owner_id,parent_id,false,'trashed',now()
  FROM public.file_nodes WHERE name='sample';
INSERT INTO public.file_versions(id,owner_id,node_id,object_id,media_type)
  SELECT '00000000-0000-4000-8000-000000000009',owner_id,'00000000-0000-4000-8000-000000000008',object_id,media_type
  FROM public.file_versions WHERE id='00000000-0000-4000-8000-000000000007';
UPDATE public.file_nodes SET current_version='00000000-0000-4000-8000-000000000009' WHERE name='trashed';
INSERT INTO public.file_objects(id,owner_id,bytes,state,deadline)
  SELECT gen_random_uuid(),id,256,'STAGING',now()+interval '1 day' FROM public.accounts;
UPDATE public.file_quota SET used=9,reserved=256;
INSERT INTO public.file_retired_keys(id,recheck_at) VALUES (gen_random_uuid(),now()+interval '48 hours');
INSERT INTO public.file_checkpoints(owner_id,folder_id,revision)
  SELECT owner_id,id,revision FROM public.file_nodes WHERE folder;
INSERT INTO public.sharing_groups(id,name,created_by) SELECT gen_random_uuid(),'Readers',id FROM public.accounts;
INSERT INTO public.file_grants(folder_id,principal_id,writable,position) SELECT '00000000-0000-4000-8000-000000000002',id,false,0 FROM public.sharing_groups;
UPDATE public.file_nodes SET dead='<prop xmlns="DAV:"><value xmlns="urn:restore">unchanged</value></prop>'::bytea WHERE name='sample';
SQL
epoch=$(sql -c 'SELECT recovery_epoch FROM public.system_state')
docker compose restart application
docker compose up -d --wait --wait-timeout 180
test "$(sql -c 'SELECT count(*) FROM public.dav_credentials')" = 1
test "$(sql -c 'SELECT recovery_epoch FROM public.system_state')" = "$epoch"
docker compose stop application
if [[ ${BUSYSTACK_STORAGE:-filesystem} == s3 ]]; then
  printf abc > live
  printf old > retained
  aws --endpoint-url "$BUSYSTACK_S3_ENDPOINT" s3 cp live s3://objects/objects/00000000-0000-4000-8000-000000000004 --only-show-errors
  aws --endpoint-url "$BUSYSTACK_S3_ENDPOINT" s3 cp retained s3://objects/objects/00000000-0000-4000-8000-000000000006 --only-show-errors
  if python3 scripts/s3-snapshot.py preflight unused; then
    echo "Restore accepted a nonempty destination" >&2
    exit 1
  fi
else
  docker compose run -T --no-deps --rm --entrypoint bash application -ec '
    printf abc > /var/lib/busystack/00000000-0000-4000-8000-000000000004
    printf old > /var/lib/busystack/00000000-0000-4000-8000-000000000006'
fi
bash scripts/backup.sh "$dir/snapshot"
# An internally checksummed database with a mismatched retained object must
# fail before credential state or partially restored data can become visible.
sql -c "UPDATE public.file_objects SET checksum=repeat('0',64) WHERE id='00000000-0000-4000-8000-000000000006'"
docker compose exec -T database pg_dump --username postgres --dbname busystack --format custom --no-owner --no-acl > mismatch
sha256sum mismatch > mismatch.sha256
ln snapshot.blobs mismatch.blobs
sha256sum mismatch.blobs > mismatch.blobs.sha256
if bash scripts/backup.sh "$dir/inconsistent"; then exit 1; fi
test ! -e inconsistent
test ! -e inconsistent.blobs
export COMPOSE_PROJECT_NAME="${original}restore"
docker compose up -d --wait --wait-timeout 180 database
if [[ ${BUSYSTACK_STORAGE:-filesystem} == s3 ]]; then
  export BUSYSTACK_S3_ENDPOINT="${GARAGE_RESTORE_ENDPOINT:?}"
  docker network connect --alias garage "${original}restore_default" "$GARAGE_RESTORE"
  aws_restore=(aws --endpoint-url "$BUSYSTACK_S3_ENDPOINT" s3api)
  pending=$("${aws_restore[@]}" create-multipart-upload --bucket objects --key objects/unfinished \
    --query UploadId --output text)
  if python3 scripts/s3-snapshot.py preflight unused > pending.log 2>&1; then exit 1; fi
  grep -q 'no pending multipart uploads' pending.log || { cat pending.log; exit 1; }
  "${aws_restore[@]}" abort-multipart-upload --bucket objects --key objects/unfinished --upload-id "$pending"
  python3 scripts/s3-snapshot.py preflight unused
  echo "Confirmed outstanding multipart upload blocks restoration even without completed keys"
fi
if bash scripts/restore.sh "$dir/mismatch" > invalid.log 2>&1; then exit 1; fi
grep -q 'Object inventory, size or digest differs from backup metadata' invalid.log || { cat invalid.log; exit 1; }
test "$(sql -c "SELECT count(*) FROM pg_tables WHERE schemaname NOT IN ('pg_catalog','information_schema')")" = 0
echo 'Rejected retained object mismatch with no committed database tables'
bash scripts/restore.sh "$dir/snapshot"
test "$(sql -c 'SELECT count(*) FROM public.dav_credentials')" = 0
test "$(sql -c 'SELECT count(*) FROM public.accounts WHERE NOT enabled')" = 1
test "$(sql -c 'SELECT recovery_epoch FROM public.system_state')" != "$epoch"
test "$(sql -c 'SELECT count(*) FROM public.file_versions')" = 3
test "$(sql -c "SELECT count(*) FROM public.file_nodes WHERE name='trashed' AND deleted_at IS NOT NULL")" = 1
test "$(sql -c "SELECT count(*) FROM public.file_quota WHERE used=9 AND reserved=0")" = 1
test "$(sql -c "SELECT count(*) FROM public.file_objects WHERE state='STAGING'")" = 0
test "$(sql -c 'SELECT count(*) FROM public.file_checkpoints')" = 0
test "$(sql -c 'SELECT count(*) FROM public.file_retired_keys')" = 0
test "$(sql -c 'SELECT count(*) FROM public.file_grants WHERE NOT writable')" = 1
test "$(sql -c "SELECT convert_from(dead,'UTF8') FROM public.file_nodes WHERE name='sample'")" = '<prop xmlns="DAV:"><value xmlns="urn:restore">unchanged</value></prop>'
test "$(sql -c "SELECT current_version FROM public.file_nodes WHERE name='sample'")" = 00000000-0000-4000-8000-000000000005
docker compose up -d --wait --wait-timeout 180
echo "Packaged startup, restart and isolated restore passed."
