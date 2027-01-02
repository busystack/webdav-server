#!/usr/bin/env python3
"""Disposable two-process HTTPS qualification, run only from verify-browser.sh."""
import base64
import concurrent.futures
import contextlib
import http.client
import json
import os
from pathlib import Path
import re
import ssl
import subprocess
import sys
import time
from urllib.parse import urlsplit
import uuid

if not __debug__ or not re.fullmatch(r"webdavbrowser[0-9]+", os.environ["COMPOSE_PROJECT_NAME"]):
    raise RuntimeError("Requires a new disposable browser project with assertions enabled")
if os.environ["COMPOSE_FILE"] != "compose.yaml:tls.yaml":
    raise RuntimeError("Run only with the disposable TLS override")
primary = 18442
assert os.environ["BUSYSTACK_PUBLIC_BASE_URL"] == f"https://localhost:{primary}/team"
tls = ssl.create_default_context(cafile="fixture/ca.pem")
user, secret = sys.stdin.buffer.read().splitlines()
assert user == b"local-admin" and secret
auth = "Basic " + base64.b64encode(user + b":" + secret).decode("ascii")
worker = None
psql = ["docker", "compose", "exec", "-T", "database", "psql", "-X", "-qAt",
        "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "busystack"]


def run(*args):
    return subprocess.check_output(args, timeout=90, text=True).strip()


def sql(statement):
    return run(*psql, "-c", statement)


def wait_for(predicate, name, seconds=50):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if predicate():
            return
        time.sleep(0.35)
    raise TimeoutError(name)


def call(port, method, path, data=b"", **headers):
    conn = http.client.HTTPSConnection("127.0.0.1", port, timeout=65, context=tls)
    try:
        # Preserve a single public origin while routing each request to a chosen process.
        headers["Host"] = f"localhost:{primary}"
        if path.startswith("/team/api/"):
            headers["Tus-Resumable"] = "1.0.0"
        if method == "PATCH":
            headers["Content-Type"] = "application/offset+octet-stream"
        if method != "GET" or path.startswith("/team/dav/"):
            headers["Authorization"] = auth
        conn.request(method, path, data, headers)
        response = conn.getresponse()
        return response.status, response.read(), response.headers
    finally:
        conn.close()


def check(code, *args, **headers):
    status, data, meta = call(*args, **headers)
    if code != status:
        raise AssertionError(f"{args[1]} expected {code}, received {status}")
    return data, meta


def mount(container):
    mounts = json.loads(run("docker", "inspect", "-f", "{{json .Mounts}}", container))
    disk, = [item["Name"] for item in mounts if item["Destination"] == "/var/lib/busystack"
             and item["Type"] == "volume" and item["RW"]]
    return disk


volume = mount(run("docker", "compose", "ps", "-q", "application"))


def start_worker():
    global worker
    assert worker is None
    worker = run("docker", "compose", "run", "-d", "--rm", "--no-deps",
                 "-e", "BUSYSTACK_DAV_DIGEST_ENABLED=false",
                 "-p", "127.0.0.1::8080", "application")
    assert re.fullmatch(r"[0-9a-f]{64}", worker)
    assert mount(worker) == volume
    port = int(run("docker", "port", worker, "8080/tcp").split(":")[-1])

    def ready():
        try:
            return call(port, "GET", "/team/actuator/health/readiness")[0] == 200
        except (OSError, http.client.HTTPException):
            return False
    wait_for(ready, "second process readiness", 150)
    return port


def stop_worker():
    global worker
    if worker is not None and re.fullmatch(r"[0-9a-f]{64}", worker):
        run("docker", "kill", worker)
        worker = None


@contextlib.contextmanager
def gate(table):
    # SHARE allows reads. The first INSERT into this table must wait.
    assert table in ("file_versions", "file_segments")
    with subprocess.Popen(psql, stdin=subprocess.PIPE, text=True) as control:
        control.stdin.write(f"BEGIN; LOCK TABLE public.{table} IN SHARE MODE;\n")
        control.stdin.flush()
        try:
            wait_for(lambda: sql(f"SELECT EXISTS(SELECT FROM pg_locks WHERE granted AND "
                                 f"mode='ShareLock' AND relation='public.{table}'::regclass)") == "t",
                     "control transaction")
            yield
        finally:
            control.communicate("ROLLBACK;\n", timeout=15)
            assert control.returncode == 0


def interrupt_write(pool, table, *args, **headers):
    with gate(table):
        request = pool.submit(call, *args, **headers)

        def blocked():
            if request.done():
                raise AssertionError(f"Request ended before reaching {table}, status {request.result()[0]}")
            return sql(f"SELECT EXISTS(SELECT FROM pg_locks WHERE NOT granted AND "
                       f"mode='RowExclusiveLock' AND relation='public.{table}'::regclass)") == "t"
        wait_for(blocked, f"publication gate {table}")
        stop_worker()
        try:
            request.result(timeout=20)
        except (ConnectionResetError, http.client.RemoteDisconnected, ssl.SSLEOFError):
            pass
        else:
            raise AssertionError("Interrupted request received an HTTP response")


def exercise(pool):
    directory = "/team/dav/replicas/"
    item = directory + "item"
    check(201, primary, "MKCOL", directory)
    tag = check(201, primary, "PUT", item, b"first")[1]["ETag"]
    peer = start_worker()
    # Basic must see the same file profile on the Digest-disabled replica.
    for port in primary, peer:
        for path in directory, item:
            meta = check(200, port, "OPTIONS", path)[1]
            classes = ["1", "2", "3", "access-control", "extended-mkcol"]
            if path == directory:
                classes.append("sync-collection")
            assert sorted(token.strip() for token in meta["DAV"].split(",")) == sorted(classes)
            assert meta["DASL"] == "<DAV:basicsearch>"
            assert ("GET" in meta["Allow"]) == (path == item)
    assert check(200, peer, "GET", item)[0] == b"first"
    contenders = [pool.submit(call, port, "PUT", item, value, **{"If-Match": tag})
                  for port, value in [(primary, b"second"), (peer, b"third")]]
    results = [future.result() for future in contenders]
    assert sorted(reply[0] for reply in results) == [204, 412]
    current = b"second" if results[0][0] == 204 else b"third"
    for port in primary, peer:
        assert check(200, port, "GET", item)[0] == current

    # One account has room for exactly one five-byte revision.
    owner = "(SELECT id FROM public.accounts WHERE username='local-admin')"
    quota = f"public.file_quota WHERE owner_id={owner}"
    assert sql(f"SELECT reserved FROM {quota}") == "0"
    capacity = int(sql(f"SELECT quota FROM {quota}"))
    sql(f"UPDATE public.file_quota SET quota=used+5 WHERE owner_id={owner}")
    try:
        contenders = [pool.submit(call, port, "PUT", directory + str(port), b"12345")
                      for port in (primary, peer)]
        assert sorted(future.result()[0] for future in contenders) == [201, 507]
        assert sql(f"SELECT quota=used AND reserved=0 FROM {quota}") == "t"
    finally:
        sql(f"UPDATE public.file_quota SET quota={capacity} WHERE owner_id={owner}")
    print("Passed two-process conditional write and quota races on one shared volume", flush=True)

    lock = (b'<lockinfo xmlns="DAV:"><lockscope><exclusive/></lockscope>'
            b'<locktype><write/></locktype></lockinfo>')
    token = check(200, peer, "LOCK", item, lock, **{"Content-Type": "application/xml"})[1]["Lock-Token"]
    check(423, primary, "PUT", item, b"locked")
    headers = {"If": f"({token})"}
    versions = sql(f"SELECT count(*) FROM public.file_versions WHERE owner_id={owner}")
    revision = sql(f"SELECT revision FROM public.file_nodes WHERE owner_id={owner} AND name='replicas'")
    interrupt_write(pool, "file_versions", peer, "PUT", item, b"abandoned", **headers)
    assert check(200, primary, "GET", item)[0] == current
    assert sql(f"SELECT count(*) FROM public.file_versions WHERE owner_id={owner}") == versions
    assert sql(f"SELECT revision FROM public.file_nodes WHERE owner_id={owner} AND name='replicas'") == revision
    assert sql(f"SELECT reserved FROM {quota}") == "9"
    # Advance the deadline of just this abandoned upload. Let normal scheduling reclaim it.
    abandoned = str(uuid.UUID(sql(f"SELECT id FROM public.file_objects WHERE state='STAGING' "
                                 f"AND owner_id={owner} AND bytes=9")))
    sql(f"UPDATE public.file_objects SET deadline=now() WHERE id='{abandoned}'")
    peer = start_worker()
    check(423, peer, "PUT", item, b"still locked")
    check(200, peer, "LOCK", item, b"", **headers)
    check(204, primary, "UNLOCK", item, b"", **{"Lock-Token": token})
    wait_for(lambda: sql(f"SELECT reserved FROM {quota}") == "0" and
             sql(f"SELECT count(*) FROM public.file_objects WHERE id='{abandoned}'") == "0",
             "abandoned object cleanup", 100)
    run("docker", "compose", "exec", "-T", "application", "test", "!", "-e",
        "/var/lib/busystack/" + abandoned)
    print("Passed interruption before revision commit, lock restart and abandoned quota recovery", flush=True)

    target = directory + "joined"
    metadata = "target " + base64.b64encode(target.encode()).decode()
    location = check(201, primary, "POST", "/team/api/v1/uploads", b"",
                     **{"Upload-Length": "6", "Upload-Metadata": metadata})[1]["Location"]
    path = urlsplit(location).path
    key = str(uuid.UUID(path.split("/")[-1]))
    check(204, primary, "PATCH", path, b"abc", **{"Upload-Offset": "0"})
    interrupt_write(pool, "file_segments", peer, "PATCH", path, b"bad", **{"Upload-Offset": "3"})
    assert check(200, primary, "HEAD", path)[1]["Upload-Offset"] == "3"
    check(409, primary, "PATCH", path, b"def", **{"Upload-Offset": "3"})
    assert sql(f"SELECT count(*) FROM public.file_segments WHERE upload_id='{key}'") == "1"
    sql(f"UPDATE public.file_uploads SET lease_until=now()-interval '1 second' WHERE id='{key}'")
    peer = start_worker()
    assert check(200, peer, "HEAD", path)[1]["Upload-Offset"] == "3"
    assert check(204, peer, "PATCH", path, b"def", **{"Upload-Offset": "3"})[1]["Upload-Offset"] == "6"
    check(404, primary, "GET", target)
    check(201, primary, "POST", path + "/publish")
    assert check(200, peer, "GET", target)[0] == b"abcdef"
    assert sql(f"SELECT reserved FROM {quota}") == "0"
    print("Passed durable append interruption, lease expiry, retry and cross-process publication", flush=True)


with concurrent.futures.ThreadPoolExecutor(max_workers=2) as executor:
    try:
        exercise(executor)
    finally:
        stop_worker()
