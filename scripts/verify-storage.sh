#!/usr/bin/env bash
# Supply only disposable fixture credentials to the Maven child process.
set -euo pipefail
umask 077
image=dxflrs/garage:v2.6.0@sha256:4b5a318fc9fe2fbec5d3af590eeafe05d83492e6411266fa0b9e215c20264013
dir=$(mktemp -d)
name=garage-$(openssl rand -hex 10)
source_name=$name
cleanup() {
  name=$source_name
  docker rm -f "$name" "$name-restore" >/dev/null 2>&1 || true
  docker volume rm "$name-restore-meta" "$name-restore-data" >/dev/null 2>&1 || true
  docker volume rm "$name-meta" "$name-data" >/dev/null 2>&1 || true
  rm -rf -- "$dir"
}
trap cleanup EXIT
cat > "$dir/garage.toml" <<EOF
metadata_dir = "/var/lib/garage/meta"
data_dir = "/var/lib/garage/data"
db_engine = "sqlite"
replication_factor = 1
rpc_bind_addr = "[::]:3901"
rpc_public_addr = "127.0.0.1:3901"
rpc_secret = "$(openssl rand -hex 32)"
[s3_api]
s3_region = "garage"
api_bind_addr = "[::]:3900"
EOF
GARAGE_DEFAULT_ACCESS_KEY="GK$(openssl rand -hex 16)"
GARAGE_DEFAULT_SECRET_KEY=$(openssl rand -hex 32)
export GARAGE_DEFAULT_ACCESS_KEY GARAGE_DEFAULT_SECRET_KEY GARAGE_DEFAULT_BUCKET=objects
docker volume create "$name-meta" >/dev/null
docker volume create "$name-data" >/dev/null
docker run -d --name "$name" -p 127.0.0.1::3900 \
  -v "$dir/garage.toml:/etc/garage.toml:ro" \
  -v "$name-meta:/var/lib/garage/meta" -v "$name-data:/var/lib/garage/data" \
  -e GARAGE_DEFAULT_ACCESS_KEY -e GARAGE_DEFAULT_SECRET_KEY -e GARAGE_DEFAULT_BUCKET \
  "$image" /garage server --single-node --default-bucket >/dev/null
export AWS_ACCESS_KEY_ID=$GARAGE_DEFAULT_ACCESS_KEY AWS_SECRET_ACCESS_KEY=$GARAGE_DEFAULT_SECRET_KEY
export AWS_DEFAULT_REGION=garage AWS_EC2_METADATA_DISABLED=true
ready() {
  GARAGE_ENDPOINT=http://$(docker port "$name" 3900/tcp)
  export GARAGE_ENDPOINT
  for ((i=0;i<60;i++)); do
    if aws --endpoint-url "$GARAGE_ENDPOINT" s3api head-bucket --bucket objects >/dev/null 2>&1; then
      return 0
    fi
    sleep 1
  done
  docker exec "$name" /garage status
  return 1
}
ready
if [[ ${1:-} == --verify-interruptions ]]; then
  python3 -u qualification/storage/checkpoints.py "${2:?supply packaged application JAR}"
  exit 0
fi
if [[ ${1:-} == --verify-package ]]; then
  export GARAGE_SOURCE=$name GARAGE_SOURCE_ENDPOINT=$GARAGE_ENDPOINT
  name="$source_name-restore"
docker volume create "$name-meta" >/dev/null
docker volume create "$name-data" >/dev/null
docker run -d --name "$name" -p 127.0.0.1::3900 \
  -v "$dir/garage.toml:/etc/garage.toml:ro" \
  -v "$name-meta:/var/lib/garage/meta" -v "$name-data:/var/lib/garage/data" \
  -e GARAGE_DEFAULT_ACCESS_KEY -e GARAGE_DEFAULT_SECRET_KEY -e GARAGE_DEFAULT_BUCKET \
  "$image" /garage server --single-node --default-bucket >/dev/null
  ready
  name=$source_name
  export GARAGE_RESTORE="$name-restore" GARAGE_RESTORE_ENDPOINT=$GARAGE_ENDPOINT
  export BUSYSTACK_STORAGE=s3 BUSYSTACK_S3_REGION=garage BUSYSTACK_S3_BUCKET=objects
  export AWS_REQUEST_CHECKSUM_CALCULATION=when_required AWS_RESPONSE_CHECKSUM_VALIDATION=when_required
  bash scripts/verify-package.sh
  exit 0
fi
./mvnw -B -ntp clean verify
docker restart "$name" >/dev/null
ready
count=$(aws --endpoint-url "$GARAGE_ENDPOINT" s3api list-objects-v2 --bucket objects --prefix objects/ --no-paginate --query 'length(Contents || `[]`)' --output text)
test "$count" -ge 2
test "$(aws --endpoint-url "$GARAGE_ENDPOINT" s3api list-multipart-uploads --bucket objects --query 'length(Uploads || `[]`)' --output text)" = 0
