#!/usr/bin/env bash
set -euo pipefail
python3 scripts/test-image-config.py
read -r name version < <(python3 - <<'PY'
import re, xml.etree.ElementTree as ET
root=ET.parse('pom.xml').getroot()
name=root.findtext('{*}artifactId')
version=root.findtext('{*}version')
assert name=='webdav-server' and re.fullmatch(r'\d+\.\d+\.\d+',version)
print(name,version)
PY
)
revision=$(git rev-parse HEAD)
test -z "$(git status --porcelain --untracked-files=normal)"
jar="$name-$version.jar"
out=target/distribution
build=$(mktemp -d)
trap 'rm -rf "$build"' EXIT
mkdir -p "$out/scripts"
install -m 0444 "target/$jar" "$build/application.jar"
cp Dockerfile LICENSE NOTICE THIRD-PARTY-NOTICES "$build/"
image="busystack/$name:$version-${revision:0:12}"
docker build --build-arg "APPLICATION_VERSION=$version" --build-arg "SOURCE_REVISION=$revision" -t "$image" "$build"
test "$(docker inspect --format '{{.Config.User}}' "$image")" = "10001:10001"
test "$(docker inspect --format '{{index .Config.Labels "org.opencontainers.image.version"}}' "$image")" = "$version"
test "$(docker run --rm --entrypoint sha256sum "$image" application.jar | cut -d' ' -f1)" = "$(sha256sum "target/$jar" | cut -d' ' -f1)"
docker save "$image" | gzip -n > "$out/image.tar.gz"
cp "target/$jar" compose.yaml tls.yaml hardened.yaml database-access.conf HARDENING.md README.md LICENSE NOTICE THIRD-PARTY-NOTICES "$out/"
cp docs/openapi.json "$out/"
cp scripts/s3-snapshot.py scripts/{init-db,initialize,backup,restore,recover-local}.sh "$out/scripts/"
cp scripts/image-config.py "$out/scripts/"
cp target/classes/META-INF/sbom/application.cdx.json "$out/"
mkdir -p "$out/docs"
cp README.md "$out/docs/GETTING_STARTED.md"
cp docs/conformance.md docs/requirements.tsv "$out/docs/"
echo "BUSYSTACK_APPLICATION_IMAGE=$image" > "$out/image.env"
python3 scripts/image-config.py --archive "$out/image.tar.gz" > "$out/image.id"
echo "$revision" > "$out/SOURCE"
(cd "$out" && sha256sum "$jar" image.* compose.yaml tls.yaml hardened.yaml database-access.conf HARDENING.md scripts/*.sh scripts/*.py docs/*.md docs/requirements.tsv README.md LICENSE NOTICE THIRD-PARTY-NOTICES SOURCE application.cdx.json openapi.json > SHA256SUMS)
python3 scripts/candidate.py --pack
