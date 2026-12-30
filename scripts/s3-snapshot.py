#!/usr/bin/env python3
"""Offline S3 transfer for published content. Invoke through backup.sh or restore.sh."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tarfile
import tempfile
import uuid


def require(ok, message):
    if not ok:
        raise SystemExit(message)


def inventory():
    process = subprocess.run([
        "docker", "compose", "exec", "-T", "database", "psql", "-X", "-qAt",
        "-U", "postgres", "-d", "busystack", "-v", "ON_ERROR_STOP=1",
        "-c", "SELECT id, bytes, checksum FROM public.file_objects WHERE state='PUBLISHED' ORDER BY id"
    ], check=True, capture_output=True, text=True)
    for line in process.stdout.splitlines():
        identifier, length, digest = line.split("|")
        require(identifier == str(uuid.UUID(identifier)) and int(length) >= 0
                and re.fullmatch("[0-9a-f]{64}", digest), "Invalid blob inventory")
        yield identifier, int(length), digest


def check(path, length, digest):
    with path.open("rb") as data:
        require(path.stat().st_size == length and hashlib.file_digest(data, "sha256").hexdigest() == digest,
                "Bucket content differs from the database inventory")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["backup", "preflight", "restore"])
    parser.add_argument("archive", type=Path)
    args = parser.parse_args()
    endpoint = os.environ["BUSYSTACK_S3_ENDPOINT"]
    bucket = os.environ["BUSYSTACK_S3_BUCKET"]
    require(re.fullmatch("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]", bucket), "Invalid bucket")
    command = ["aws", "--no-cli-pager", "--endpoint-url", endpoint, "--region",
               os.environ["BUSYSTACK_S3_REGION"]]
    restoring = args.action != "backup"
    if restoring:
        result = subprocess.check_output(command + [
            "s3api", "list-objects-v2", "--bucket", bucket, "--max-keys", "1",
            "--no-paginate", "--output", "json"])
        require(json.loads(result).get("KeyCount") == 0, "Use a new, empty private restore bucket")
    if args.action == "preflight":
        return
    with tempfile.TemporaryDirectory(prefix="busystack-content-") as work:
        path = Path(work) / "object"
        with tarfile.open(args.archive, "r|" if restoring else "w|") as archive:
            for identifier, length, digest in inventory():
                remote = "s3://" + bucket + "/objects/" + identifier
                copy = command + ["s3", "cp", "--only-show-errors", "--no-progress"]
                if restoring:
                    item = archive.next()
                    require(item is not None and item.isfile() and item.name == identifier
                            and item.size == length, "Object archive does not match the restored database")
                    with archive.extractfile(item) as source, path.open("xb") as output:
                        shutil.copyfileobj(source, output, length=1024*1024)
                    check(path, length, digest)
                    subprocess.run(copy + [str(path), remote], check=True)
                    path.unlink()
                # Verify actual bytes for both export and import. Never compare provider ETags.
                subprocess.run(copy + [remote, str(path)], check=True)
                check(path, length, digest)
                if not restoring:
                    archive.add(path, arcname=identifier, recursive=False)
                path.unlink()
            if restoring:
                require(archive.next() is None, "Unexpected content in object archive")
    print("Verified the length and SHA-256 of every published S3 object.")


if __name__ == "__main__":
    main()
