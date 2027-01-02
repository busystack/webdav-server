#!/usr/bin/env python3
"""Offline content inventory and S3 transfer. Invoke through backup.sh or restore.sh."""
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
    with subprocess.Popen([
        "docker", "compose", "exec", "-T", "database", "psql", "-X", "-qAt",
        "-U", "postgres", "-d", "busystack", "-v", "ON_ERROR_STOP=1",
        "-c", "SELECT id, bytes, checksum FROM public.file_objects WHERE state='PUBLISHED' ORDER BY id"
    ], stdout=subprocess.PIPE, text=True) as process:
        for line in process.stdout:
            identifier, length, digest = line.rstrip("\n").split("|")
            require(identifier == str(uuid.UUID(identifier)) and int(length) >= 0
                    and re.fullmatch("[0-9a-f]{64}", digest), "Invalid blob inventory")
            yield identifier, int(length), digest
        require(process.wait() == 0, "Inventory query failed")


def members(archive, legacy):
    # V8 filesystem snapshots also contain ./, unpublished UUIDs and partial
    # files. Never extract partial files. PostgreSQL will check all other IDs.
    for item in archive:
        archive.members.clear()
        if legacy and item.isdir() and item.name == ".":
            continue
        name = item.name.removeprefix("./") if legacy else item.name
        require(item.isfile() and not item.issparse(), "Unexpected link, directory or special archive entry")
        if legacy and name.endswith(".part") and name[:-5] == str(uuid.UUID(name[:-5])):
            continue
        require(name == str(uuid.UUID(name)), "Expected a canonical object identifier")
        yield name, item


def manifest(path, verify):
    expected = inventory() if verify else None
    with tarfile.open(path, "r|") as archive:
        for identifier, item in members(archive, not verify and os.getenv("BUSYSTACK_STORAGE") != "s3"):
            with archive.extractfile(item) as source:
                digest = hashlib.file_digest(source, "sha256").hexdigest()
            row = identifier, item.size, digest
            if verify:
                require(next(expected, None) == row, "Snapshot differs from the database inventory")
            else:
                print(*row, sep="\t")
    if verify:
        require(next(expected, None) is None, "Incomplete snapshot")


def check(path, length, digest):
    with path.open("rb") as data:
        require(path.stat().st_size == length and hashlib.file_digest(data, "sha256").hexdigest() == digest,
                "Bucket content differs from the database inventory")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["backup", "preflight", "restore", "manifest", "verify"])
    parser.add_argument("archive", type=Path)
    parser.add_argument("inventory", nargs="?", type=Path)
    args = parser.parse_args()
    if args.action in ("manifest", "verify"):
        return manifest(args.archive, args.action == "verify")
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
        # A listing of completed keys cannot reveal pending multipart writes.
        result = subprocess.check_output(command + [
            "s3api", "list-multipart-uploads", "--bucket", bucket, "--max-uploads", "1",
            "--no-paginate", "--output", "json"])
        page = json.loads(result)
        require(not page.get("Uploads") and page.get("IsTruncated") is False,
                "Use a fresh restore bucket with no pending multipart uploads")
    if args.action == "preflight":
        return
    copy = command + ["s3", "cp", "--only-show-errors", "--no-progress"]
    prefix = "s3://" + bucket + "/objects/"
    with tempfile.TemporaryDirectory(prefix="busystack-content-") as work:
        path = Path(work) / "object"
        if restoring:
            with tarfile.open(args.archive, "r|") as archive, args.inventory.open() as rows:
                for identifier, item in members(archive, False):
                    name, length, digest = rows.readline().strip().split("\t")
                    require(name == identifier and int(length) == item.size, "Archive changed after validation")
                    with archive.extractfile(item) as source, path.open("xb") as output:
                        shutil.copyfileobj(source, output, length=1024*1024)
                    check(path, item.size, digest)
                    subprocess.run(copy + [str(path), prefix + identifier], check=True)
                    path.unlink()
                    # Compare actual stored bytes. Provider ETags do not establish integrity.
                    subprocess.run(copy + [prefix + identifier, str(path)], check=True)
                    check(path, item.size, digest)
                    path.unlink()
                require(not rows.readline(), "Incomplete snapshot")
        else:
            with tarfile.open(args.archive, "w|") as archive:
                for identifier, length, digest in inventory():
                    subprocess.run(copy + [prefix + identifier, str(path)], check=True)
                    check(path, length, digest)
                    archive.add(path, arcname=identifier, recursive=False)
                    archive.members.clear()
                    path.unlink()
    print("Verified the length and SHA-256 of every published S3 object.")


if __name__ == "__main__":
    main()
