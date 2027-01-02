"""Stop one disposable packaged storage operation at a time. No production hooks."""
import hashlib
import http.client
import http.server
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
import threading
import time
import urllib.parse
import uuid
import zipfile

if not __debug__:
    raise RuntimeError("Assertions required")
jar = Path(sys.argv[1]).resolve(strict=True)
source = Path(__file__).resolve().with_name("StorageOperation.java")
backend = urllib.parse.urlsplit(os.environ["GARAGE_ENDPOINT"])
assert backend.scheme == "http" and backend.hostname == "127.0.0.1" and backend.port
assert os.environ["GARAGE_DEFAULT_BUCKET"] == "objects"
options = ["-XX:ActiveProcessorCount=1", "-XX:TieredStopAtLevel=1"]
driver = ["java", *options, "-XX:-UsePerfData", "-Xmx128m", "-cp", ".:BOOT-INF/classes:BOOT-INF/lib/*",
          "org.busystack.webdav.StorageOperation"]
payload = Path("sample")
chunks = [bytes(range(256)) * 512, b"end"]
expected = b"".join(chunks)


def filesystem():
    root = Path("store")
    root.mkdir()
    marker = root / str(uuid.uuid4())
    marker.write_bytes(b"previous-revision")
    trace = Path("syscalls")
    for call, index, action, temporary, final in (
            ("fsync", 1, "write", True, False),
            ("link", 1, "write", True, False),
            ("unlink", 1, "write", True, True),
            ("fsync", 2, "write", False, True),
            ("unlink", 1, "remove", True, True),
            ("unlink", 2, "remove", False, True),
            ("fsync", 1, "remove", False, False)):
        for injection in ("signal=SIGKILL", "error=EIO"):
            key = str(uuid.uuid4())
            part, target = root / (key + ".part"), root / key
            if action == "remove":
                part.write_bytes(expected)
                target.hardlink_to(part)
            command = ["strace", "-f", "-o", str(trace), "-e", "trace=fsync,link,unlink",
                       "-e", f"inject={call}:{injection}:when={index}",
                       *driver, "local", key, str(payload), action, str(root)]
            result = subprocess.run(command, capture_output=True, timeout=90)
            assert b"acknowledged" not in result.stdout
            if injection.startswith("signal"):
                assert result.returncode == -signal.SIGKILL, (result.returncode, result.stderr)
            else:
                assert result.returncode != 0 and "EIO" in trace.read_text()
                assert b"Exception" in result.stderr, result.stderr
            assert part.exists() == temporary and target.exists() == final
            for entry in (part, target):
                if entry.exists():
                    assert entry.read_bytes() == expected
            if temporary and final:
                assert part.samefile(target)
            recover("local", key, str(root))
            assert list(root.iterdir()) == [marker] and marker.read_bytes() == b"previous-revision"
            print("passed", action, call, index, injection, "temporary", temporary, "immutable", final)
    key = str(uuid.uuid4())
    result = subprocess.run([*driver, "local", key, str(payload), "exit", str(root)],
                            capture_output=True, timeout=90)
    assert result.returncode == 59 and b"acknowledged" not in result.stdout
    assert (root / key).read_bytes() == expected
    recover("local", key, str(root))
    assert list(root.iterdir()) == [marker] and marker.read_bytes() == b"previous-revision"
    print("passed process exit after directory force before acknowledgement")


def recover(mode, key, destination):
    retry = subprocess.run([*driver, mode, key, str(payload), "remove", destination],
                           check=True, capture_output=True, timeout=90)
    assert b"acknowledged" in retry.stdout


def aws(command, *args):
    output = subprocess.check_output(["aws", "--endpoint-url", backend.geturl(), "s3api", command,
                                     "--bucket", "objects", *args, "--output", "json"], timeout=60)
    return json.loads(output or b'{}')


def classify(method, path):
    query = urllib.parse.parse_qs(urllib.parse.urlsplit(path).query, keep_blank_values=True)
    if method == "POST":
        return "create" if "uploads" in query else "complete"
    if method == "PUT":
        return "part-" + query["partNumber"][0] if "partNumber" in query else "empty"
    if method == "DELETE":
        return "abort" if "uploadId" in query else "delete"
    return "list" if "uploads" in query else "verification"


class Boundary(http.server.BaseHTTPRequestHandler):
    """Relay only the isolated signed requests to the single fixture bucket."""
    protocol_version = "HTTP/1.1"

    def log_message(self, *unused):
        pass

    def relay(self):
        assert self.path.startswith("/objects")
        assert self.headers.get("Transfer-Encoding") is None
        data = self.rfile.read(int(self.headers.get("Content-Length", "0")))
        operation = classify(self.command, self.path)
        if self.stop(operation, "before"):
            return
        upstream = http.client.HTTPConnection(backend.hostname, backend.port, timeout=60)
        try:
            upstream.request(self.command, self.path, data, headers=dict(self.headers))
            with upstream.getresponse() as reply:
                value = reply.read()
                assert 200 <= reply.status < 300, (operation, reply.status)
                if self.stop(operation, "after"):
                    return
                self.send_response_only(reply.status)
                for name, header in reply.getheaders():
                    if name.lower() not in ("content-length", "transfer-encoding", "connection"):
                        self.send_header(name, header)
                self.send_header("Content-Length", str(len(value)))
                self.end_headers()
                self.wfile.write(value)
        finally:
            upstream.close()

    def stop(self, operation, side):
        if (operation, side) != self.server.checkpoint:
            return False
        self.server.paused.set()
        assert self.server.release.wait(120)
        self.close_connection = True
        return True

    do_GET = do_PUT = do_POST = do_DELETE = relay


def interrupt(operation, side, action, key):
    with http.server.ThreadingHTTPServer(("127.0.0.1", 0), Boundary) as server:
        server.checkpoint = operation, side
        server.paused = threading.Event()
        server.release = threading.Event()
        worker = threading.Thread(target=server.serve_forever, daemon=True)
        worker.start()
        try:
            endpoint = f"http://127.0.0.1:{server.server_port}"
            with subprocess.Popen([*driver, "s3", key, str(payload), action, endpoint],
                                  stdout=subprocess.PIPE) as process:
                try:
                    deadline = time.monotonic() + 100
                    while not server.paused.wait(0.1):
                        assert process.poll() is None, (operation, side)
                        assert time.monotonic() < deadline, (operation, side)
                finally:
                    if process.poll() is None:
                        process.kill()
                output, _ = process.communicate(timeout=20)
                assert process.returncode == -signal.SIGKILL and b"acknowledged" not in output
        finally:
            server.release.set()
            server.shutdown()
            worker.join()


def state(path):
    results = aws("list-objects-v2", "--prefix", path).get("Contents", [])
    uploads = aws("list-multipart-uploads", "--prefix", path).get("Uploads", [])
    assert all(row["Key"] == path for row in results + uploads)
    assert len(results) <= 1 and len(uploads) <= 1
    parts = None
    if uploads:
        parts = [p["Size"] for p in aws("list-parts", "--key", path,
                 "--upload-id", uploads[0]["UploadId"]).get("Parts", [])]
    content = None
    if results:
        aws("get-object", "--key", path, "actual")
        content = Path("actual").read_bytes()
    return content, parts


def garage():
    neighbor = "objects/" + str(uuid.uuid4())
    active = "objects/" + str(uuid.uuid4())
    aws("put-object", "--key", neighbor, "--body", str(payload))
    token = aws("create-multipart-upload", "--key", active)["UploadId"]
    block = 8 * 1024 * 1024
    two = expected * 64 + b"!"
    sizes = [block, len(two) - block]
    assert sizes[1] > 0
    for operation, action, before, after in (
            ("empty", "empty", (None, None), (b"", None)),
            ("create", "write", (None, None), (None, [])),
            ("part-1", "write", (None, []), (None, [block])),
            ("part-2", "write", (None, [block]), (None, sizes)),
            ("complete", "write", (None, sizes), (two, None)),
            ("verification", "write", (two, None), (two, None)),
            ("abort", "short", (None, sizes), (None, None)),
            ("delete", "remove", (two, None), (None, None))):
        for side, wanted in (("before", before), ("after", after)):
            payload.write_bytes(two)
            key = str(uuid.uuid4())
            path = "objects/" + key
            if action == "remove":
                aws("put-object", "--key", path, "--body", str(payload))
            interrupt(operation, side, action, key)
            observed = state(path)
            assert observed == wanted, (operation, side, observed[1], wanted[1])
            recover("s3", key, backend.geturl())
            assert state(path) == (None, None)
            print("passed", side, operation, "bytes", None if observed[0] is None else len(observed[0]),
                  "parts", observed[1], "and idempotent cleanup")
    assert state(neighbor) == (expected, None)
    assert state(active) == (None, [])
    aws("abort-multipart-upload", "--key", active, "--upload-id", token)
    aws("delete-object", "--key", neighbor)
    assert not aws("list-objects-v2").get("Contents")
    assert not aws("list-multipart-uploads").get("Uploads")
    print("passed independent object and outstanding upload isolation, final inventory empty")


with tempfile.TemporaryDirectory() as temporary:
    os.chdir(temporary)
    print("packaged JAR SHA-256", hashlib.sha256(jar.read_bytes()).hexdigest())
    with zipfile.ZipFile(jar) as archive:
        archive.extractall(members=[n for n in archive.namelist()
                            if n.startswith(("BOOT-INF/classes/", "BOOT-INF/lib/"))])
    subprocess.run(["javac", *["-J" + option for option in options], "-cp",
                    "BOOT-INF/classes:BOOT-INF/lib/*", "-d", ".", str(source)], check=True)
    payload.write_bytes(expected)
    filesystem()
    garage()
