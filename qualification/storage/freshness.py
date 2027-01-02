"""Exercise final publication with disposable local and Keycloak accounts."""
import concurrent.futures
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time
import uuid

if (not __debug__ or not re.fullmatch(r"webdavbrowser[0-9]+", os.environ["COMPOSE_PROJECT_NAME"])
        or os.environ["COMPOSE_FILE"] != "compose.yaml:tls.yaml:oidc.override.json"):
    raise RuntimeError("Requires the disposable Keycloak browser project")
base = "https://localhost:18442/team"
assert os.environ["BUSYSTACK_PUBLIC_BASE_URL"] == base
credentials = json.load(sys.stdin)
assert credentials["owner"][0] == "local-admin" and credentials["basic"][0] == "federated-browser"
psql = ["docker", "compose", "exec", "-T", "database", "psql", "-X", "-qAt",
        "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "busystack"]


def sql(statement):
    return subprocess.check_output(psql + ["-c", statement], text=True, timeout=15).strip()


def wait_for(statement, pending=None):
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        if sql(statement) == "t":
            return
        if pending is not None and pending.done():
            raise AssertionError("Request completed before the publication gate")
        time.sleep(0.1)
    raise TimeoutError("Publication gate")


def call(expected, account, method, path, data="", headers=(), slow=False):
    # Credentials go through stdin only. No redirects or response logging.
    args = ["curl", "-q", "--silent", "--show-error", "--http1.1", "--max-time", "45",
            "--cacert", "fixture/ca.pem", "--config", "-", "-X", method,
            "-w", "\n%{http_code}", base + path]
    if account == "bearer":
        config = "header = " + json.dumps("Authorization: Bearer " + credentials[account])
    else:
        config = "user = " + json.dumps(":".join(credentials[account]))
        args += ["--digest" if account == "digest" else "--basic"]
    for header in headers:
        args += ["-H", header]
    if (data or slow) and not any(h.lower().startswith("content-type:") for h in headers):
        args += ["-H", "Content-Type: application/octet-stream"]
    if slow:
        args += ["--limit-rate", "64k", "--data-binary", "@fixture/stream"]
    elif data:
        args += ["--data-binary", data]
    result = subprocess.run(args, input=config + "\n", stdout=subprocess.PIPE, text=True, check=True)
    body, status = result.stdout.rsplit("\n", 1)
    if int(status) != expected:
        raise AssertionError(f"{account} {method} expected {expected}, got {status}")
    return body


owner = uuid.UUID(sql("SELECT id FROM public.accounts WHERE username='local-admin'"))
writer = uuid.UUID(sql("SELECT id FROM public.accounts WHERE username='federated-browser'"))
assert owner != writer
verified = sql(f"SELECT last_verified_at FROM public.external_identities WHERE account_id='{writer}'")
assert re.fullmatch(r"[0-9.+: -]+", verified)
quota = f"public.file_quota WHERE owner_id='{owner}'"
folder = "/dav/publication/"
call(201, "owner", "MKCOL", folder)
call(201, "owner", "PUT", folder + "item", "original")
call(200, "owner", "ACL", folder, '<acl xmlns="DAV:"><ace><principal><href>'
     + base + "/api/v1/principals/" + str(writer) + "/</href></principal><grant>"
     + "<privilege><read/></privilege><privilege><write/></privilege></grant></ace></acl>",
     ["Content-Type: application/xml"])
anchor = uuid.UUID(sql(f"SELECT id FROM public.file_nodes WHERE owner_id='{owner}' AND name='publication'"))
mount = "/api/v1/shares/" + str(anchor) + "/item"
state = f"""SELECT a.revision,n.current_version,q.used,q.reserved
    FROM public.file_nodes a JOIN public.file_nodes n ON n.parent_id=a.id
    JOIN public.file_quota q ON q.owner_id=a.owner_id WHERE a.id='{anchor}' AND n.name='item'"""
Path("fixture/stream").write_bytes(b"word" * 131072)


def expire():
    sql(f"UPDATE public.external_identities SET last_verified_at=now()-interval '6 minutes' "
        f"WHERE account_id='{writer}'")


def reset():
    sql(f"UPDATE public.external_identities SET last_verified_at='{verified}' WHERE account_id='{writer}'")


with concurrent.futures.ThreadPoolExecutor(max_workers=1) as executor:
    for mechanism in ("basic", "digest", "bearer"):
        call(204, mechanism, "PUT", mount, mechanism)
        before = sql(state)
        assert before.endswith("|0")
        transfer = executor.submit(call, 403, mechanism, "PUT", mount, slow=True)
        wait_for("SELECT reserved=524288 FROM " + quota, transfer)
        expire()
        transfer.result()
        assert sql(state) == before
        assert call(200, "owner", "GET", folder + "item") == mechanism
        reset()

        # tus is confined to the authenticated user's personal namespace.
        target = "/dav/assembled-" + mechanism
        headers = ["Tus-Resumable: 1.0.0", "Upload-Length: 3"]
        call(403, mechanism, "POST", "/api/v1/uploads", headers=headers + ["Destination: " + base + mount])
        call(201, mechanism, "POST", "/api/v1/uploads", headers=headers + ["Destination: " + base + target])
        key = uuid.UUID(sql(f"SELECT id FROM public.file_uploads WHERE owner_id='{writer}'"))
        location = "/api/v1/uploads/" + str(key)
        call(204, mechanism, "PATCH", location, "abc",
             ["Tus-Resumable: 1.0.0", "Upload-Offset: 0", "Content-Type: application/offset+octet-stream"])
        # Pause segment assembly after the writer lease commits, before publication.
        with subprocess.Popen(psql, stdin=subprocess.PIPE, text=True) as control:
            control.stdin.write("BEGIN; LOCK TABLE public.file_segments IN ACCESS EXCLUSIVE MODE;\n")
            control.stdin.flush()
            try:
                gate = "SELECT EXISTS(SELECT FROM pg_locks WHERE relation='public.file_segments'::regclass AND "
                wait_for(gate + "granted AND mode='AccessExclusiveLock')")
                publish = executor.submit(call, 403, mechanism, "POST", location + "/publish")
                wait_for(gate + "NOT granted AND mode='AccessShareLock')", publish)
                expire()
            finally:
                control.communicate("ROLLBACK;\n", timeout=15)
                assert control.returncode == 0
        publish.result()
        reset()
        call(404, mechanism, "GET", target)
        assert sql(f"SELECT received=3 AND lease IS NULL FROM public.file_uploads WHERE id='{key}'") == "t"
        assert sql(f"SELECT reserved=3 FROM public.file_quota WHERE owner_id='{writer}'") == "t"
        call(201, mechanism, "POST", location + "/publish")
        assert call(200, mechanism, "GET", target) == "abc"
        assert sql(f"SELECT reserved=0 FROM public.file_quota WHERE owner_id='{writer}'") == "t"
        print(f"Passed {mechanism} writer freshness on shared PUT and personal tus publication", flush=True)
