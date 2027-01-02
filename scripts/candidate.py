#!/usr/bin/env python3
"""Build once, verify every candidate extraction, never publish or change a tag."""
import argparse
import gzip
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tarfile
import xml.etree.ElementTree as ET
import zipfile


def require(value, why):
    if not value:
        raise SystemExit(why)


def digest(path):
    with path.open("rb") as data:
        return hashlib.file_digest(data, "sha256").hexdigest()


def git(*args):
    return subprocess.check_output(["git", *args], text=True).strip()


pom = ET.parse("pom.xml").getroot()
name = pom.findtext("{*}artifactId")
version = pom.findtext("{*}version")
require(name == "webdav-server" and re.fullmatch(r"\d+\.\d+\.\d+", version), "Unexpected coordinates")
dependency, = [node for node in pom.findall("{*}dependencies/{*}dependency")
               if node.findtext("{*}groupId") == "org.busystack"
               and node.findtext("{*}artifactId") == "dav-server-common"]
library = dependency.findtext("{*}version")
require(re.fullmatch(r"\d+\.\d+\.\d+", library), "Exact common version required")
revision = git("rev-parse", "HEAD")
require(not git("status", "--porcelain"), "Use an unmodified checkout")
require(revision == os.environ.get("GITHUB_SHA", revision), "Wrong checkout for this workflow")
jar = f"{name}-{version}.jar"
expected = {
    "README.md", "LICENSE", "NOTICE", "THIRD-PARTY-NOTICES", "image.tar.gz", "image.env",
    "scripts/image-config.py", "image.id", "SOURCE", jar, "compose.yaml", "tls.yaml", "hardened.yaml", "database-access.conf", "HARDENING.md", "application.cdx.json", "docs/conformance.md", "docs/requirements.tsv",
    "docs/GETTING_STARTED.md", "scripts/init-db.sh", "scripts/initialize.sh", "scripts/backup.sh",
    "scripts/restore.sh", "scripts/recover-local.sh", "scripts/s3-snapshot.py", "openapi.json",
}
release = Path("target/candidate")
archive = release / f"{name}-{version}-linux-amd64.tar.gz"
receipt = release / "candidate.json"


def verify(directory):
    require({str(p.relative_to(directory)) for p in directory.rglob("*") if not p.is_dir()}
            == expected | {"SHA256SUMS"}, "Unexpected bundle inventory")
    require(not any(p.is_symlink() for p in directory.rglob("*")), "Symlink in bundle")
    seen = set()
    for line in (directory / "SHA256SUMS").read_text().splitlines():
        checksum, filename = line.split("  ", 1)
        require(filename in expected and filename not in seen, "Invalid checksum inventory")
        require(digest(directory / filename) == checksum, "Checksum mismatch in " + filename)
        seen.add(filename)
    require(seen == expected, "Incomplete checksum inventory")
    require((directory / "SOURCE").read_text().strip() == revision, "Wrong source")
    require((directory / "image.env").read_text() ==
            f"BUSYSTACK_APPLICATION_IMAGE=busystack/{name}:{version}-{revision[:12]}\n",
            "Image reference mismatch")
    for entry in expected:
        if entry.startswith("scripts/") or entry in {"compose.yaml", "tls.yaml", "hardened.yaml", "database-access.conf", "HARDENING.md", "docs/conformance.md", "docs/requirements.tsv", "README.md",
                                                    "LICENSE", "NOTICE", "THIRD-PARTY-NOTICES"}:
            require(digest(Path(entry)) == digest(directory / entry), "Source mismatch in " + entry)
    require(digest(Path("docs/openapi.json")) == digest(directory / "openapi.json"), "API definition mismatch")
    sbom = (directory / "application.cdx.json").read_bytes()
    require(json.loads(sbom)["bomFormat"] == "CycloneDX", "Expected CycloneDX SBOM")
    with zipfile.ZipFile(directory / jar) as executable:
        common, = [e for e in executable.namelist() if e.startswith("BOOT-INF/lib/dav-server-common-")]
        require(common == f"BOOT-INF/lib/dav-server-common-{library}.jar", "Embedded common version")
        common_sha = hashlib.sha256(executable.read(common)).hexdigest()
        embedded, = [e for e in executable.namelist() if e.endswith("META-INF/sbom/application.cdx.json")]
        require(executable.read(embedded) == sbom, "SBOM does not match the tested JAR")
        props = executable.read(f"META-INF/maven/org.busystack/{name}/pom.properties").decode().splitlines()
        require("version=" + version in props and "artifactId=" + name in props, "Executable coordinates")
        require("Main-Class: org.springframework.boot.loader." in executable.read("META-INF/MANIFEST.MF").decode(),
                "Missing Spring Boot launcher")
    return {"name": name, "version": version, "revision": revision,
            "imageId": (directory / "image.id").read_text().strip(),
            "commonVersion": library, "commonSha256": common_sha,
            "jarSha256": digest(directory / jar), "inventorySha256": digest(directory / "SHA256SUMS")}


def pack():
    source = Path("target/distribution")
    metadata = verify(source)
    image = json.loads(subprocess.check_output(["docker", "image", "inspect", f"busystack/{name}:{version}-{revision[:12]}"]))[0]
    labels = image["Config"]["Labels"]
    require(labels["org.opencontainers.image.revision"] == revision and
            labels["org.opencontainers.image.version"] == version and
            labels["org.opencontainers.image.source"] == "https://github.com/busystack/" + name and
            image["Architecture"] == "amd64" and image["Os"] == "linux" and
            image["Config"]["User"] == "10001:10001", "Wrong runtime image")
    if "BUSYSTACK_DAV_STAGE" in os.environ:
        stage = Path(os.environ["BUSYSTACK_DAV_STAGE"])
        staged = stage / "org/busystack/dav-server-common" / library / f"dav-server-common-{library}.jar"
        require(metadata["commonSha256"] == digest(staged), "Embedded common does not match candidate")
        metadata["commonSource"] = (stage / "SOURCE").read_text().strip()
        metadata["resolution"] = "staged"
    else:
        metadata["resolution"] = "unstaged"
    release.mkdir(exist_ok=False)
    stamp = int(git("show", "-s", "--format=%ct", "HEAD"))
    with archive.open("xb") as raw, gzip.GzipFile(filename="", fileobj=raw, mode="wb",
                                                  compresslevel=1, mtime=stamp) as gz:
        with tarfile.open(fileobj=gz, mode="w|") as target:
            for entry in sorted(expected | {"SHA256SUMS"}):
                item = tarfile.TarInfo(entry)
                item.size = (source / entry).stat().st_size
                item.mode = 0o755 if entry.startswith("scripts/") else 0o644
                item.mtime = stamp
                with (source / entry).open("rb") as handle:
                    target.addfile(item, handle)
    metadata["archiveSha256"] = digest(archive)
    receipt.write_text(json.dumps(metadata, indent=2, sort_keys=True) + "\n")
    (release / "SHA256SUMS").write_text("".join(f"{digest(f)}  {f.name}\n" for f in (archive, receipt)))
    print(receipt.read_text())


def unpack(directory):
    require(directory.is_dir() and not any(directory.iterdir()), "Need an empty directory")
    record = json.loads(receipt.read_bytes())
    require(record["archiveSha256"] == digest(archive), "Archive checksum mismatch")
    require(record["revision"] == revision, "Expected exact source revision")
    with tarfile.open(archive, mode="r:gz") as bundle:
        seen = set()
        for item in bundle:
            require(item.isfile() and item.name in expected | {"SHA256SUMS"} and item.name not in seen,
                    "Unexpected archive member")
            seen.add(item.name)
            output = directory / item.name
            output.parent.mkdir(exist_ok=True, parents=True)
            with bundle.extractfile(item) as data, output.open("xb") as dest:
                while block := data.read(1024 * 1024):
                    dest.write(block)
            output.chmod(0o755 if item.name.startswith("scripts/") else 0o644)
    actual = verify(directory)
    require(all(record[key] == value for key, value in actual.items()), "Receipt does not match payload")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    action = parser.add_mutually_exclusive_group(required=True)
    action.add_argument("--pack", action="store_true")
    action.add_argument("--extract", type=Path, metavar="EMPTY_DIRECTORY")
    args = parser.parse_args()
    if args.pack:
        pack()
    else:
        unpack(args.extract)
