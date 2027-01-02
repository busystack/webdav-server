#!/usr/bin/env bash
set -euo pipefail
umask 077

if [[ $# != 1 ]]; then
  printf 'Usage: %s NEW_ARCHIVE_PATH\n' "$0" >&2
  exit 2
fi
archive=$1
running=$(docker compose ps --status running --services)
if grep -Fxq application <<< "$running"; then
  echo 'Stop all application instances and jobs before making a backup.' >&2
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
if [[ ! "$backend" =~ ^(filesystem|s3)$ || -e "$archive.blobs" || -e "$archive.blobs.sha256" ]]; then
  echo 'Choose filesystem or s3 and a new archive path.' >&2
  exit 2
fi

if [[ -e "$archive" || -e "$archive.sha256" ]]; then
  printf 'Refusing to replace an existing backup or checksum.\n' >&2
  exit 2
fi
temporary=$(mktemp "${archive}.partial.XXXXXXXX")
trap 'rm -f -- "$temporary"' EXIT
docker compose exec -T database pg_dump --username postgres --dbname busystack --format custom --no-owner --no-acl > "$temporary"
test -s "$temporary"
archive_directory=$(dirname -- "$archive")
archive_filename=$(basename -- "$archive")
objects=$(mktemp "${archive}.blobs.partial.XXXXXXXX")
trap 'rm -f -- "$temporary" "$objects"' EXIT
if [[ "$backend" == s3 ]]; then
  python3 scripts/s3-snapshot.py backup "$objects"
else
  docker compose exec -T database psql -X -qAt -v ON_ERROR_STOP=1 -U postgres -d busystack \
    -c "SELECT id FROM public.file_objects WHERE state='PUBLISHED' ORDER BY id" |
    docker compose run -T --rm --no-deps --entrypoint tar application -C /var/lib/busystack -cf - -T - > "$objects"
fi
python3 scripts/s3-snapshot.py verify "$objects"
# Publish the database archive only after the complete object set validates.
ln -T -- "$objects" "$archive.blobs"
ln -T -- "$temporary" "$archive"
(cd "$archive_directory" && sha256sum -- "$archive_filename.blobs") > "$archive.blobs.sha256"
(cd "$archive_directory" && sha256sum -- "$archive_filename") > "$archive.sha256"
printf 'Created database and content archives with checksums. Back up deployment configuration and secret files separately.\n'
