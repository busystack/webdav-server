#!/usr/bin/env python3
"""Compare the immutable Linux image configuration across Docker image stores."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import tarfile


def configuration(stream):
    # Docker save can place manifest.json before or after its config. Never unpack
    # layers. The config includes all uncompressed layer digests in rootfs.diff_ids.
    manifest = None
    entries = {}
    with tarfile.open(fileobj=stream, mode="r|*") as archive:
        for member in archive:
            if not member.isfile():
                continue
            key = member.name.removeprefix("./")
            if key == "manifest.json":
                if manifest is not None or member.size > 1048576:
                    raise ValueError("Invalid Docker manifest")
                manifest, = json.load(archive.extractfile(member))
            elif member.size <= 4194304:
                if key in entries:
                    raise ValueError("Duplicate Docker archive member")
                entries[key] = hashlib.sha256(archive.extractfile(member).read()).hexdigest()
    if not manifest or not manifest["Layers"]:
        raise ValueError("Expected one runnable image")
    return "sha256:" + entries[manifest["Config"].removeprefix("./")]


def verify(image, expected):
    if not re.fullmatch(r"sha256:[0-9a-f]{64}", expected):
        raise ValueError("Invalid expected configuration digest")
    loaded = subprocess.check_output(
        ["docker", "image", "inspect", "--format", "{{.Id}}", image], text=True).strip()
    if loaded != expected:
        # The containerd image store can report an index or manifest digest as
        # .Id. Read the exact configuration that this tag resolves to instead.
        with subprocess.Popen(["docker", "image", "save", image], stdout=subprocess.PIPE) as saved:
            with saved.stdout:
                actual = configuration(saved.stdout)
                while saved.stdout.read(65536):
                    pass
            if saved.wait() or actual != expected:
                raise SystemExit("Loaded image configuration mismatch")
    print("Verified image configuration", expected)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    action = parser.add_mutually_exclusive_group(required=True)
    action.add_argument("--archive", type=Path)
    action.add_argument("--verify", metavar="IMAGE")
    args = parser.parse_args()
    if args.archive:
        with args.archive.open("rb") as source:
            print(configuration(source))
    else:
        verify(args.verify, Path("image.id").read_text().strip())
