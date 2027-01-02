"""Transport only for litmus 0.18 http, whose expect100 test requires a raw socket."""
import asyncio
import os
from pathlib import Path
import ssl
from urllib.parse import urlsplit

destination = urlsplit(os.environ["BUSYSTACK_BROWSER_URL"])
assert destination.scheme == "https" and destination.hostname == "localhost" and destination.path == "/team"
tls = ssl.create_default_context(cafile="/fixture/ca.pem")


async def pump(source, target):
    try:
        while block := await source.read(65536):
            target.write(block)
            await target.drain()
    except ConnectionError:
        pass
    finally:
        target.close()


async def tunnel(reader, writer):
    try:
        remote, connection = await asyncio.open_connection(
            "127.0.0.1", destination.port, ssl=tls, server_hostname="localhost")
        await asyncio.gather(pump(reader, connection), pump(remote, writer))
    finally:
        writer.close()


async def main():
    # Surface certificate failures without logging any HTTP traffic.
    try:
        _, probe = await asyncio.open_connection(
            "127.0.0.1", destination.port, ssl=tls, server_hostname="localhost")
        probe.close()
    except ssl.SSLCertVerificationError as error:
        print("ERROR: upstream certificate verification:", error.verify_message)
        return 1
    except OSError as error:
        print("ERROR: upstream readiness:", type(error).__name__)
        return 1
    async with await asyncio.start_server(tunnel, "127.0.0.1", 0) as listener:
        port = listener.sockets[0].getsockname()[1]
        username, password = Path("/fixture/device").read_text().splitlines()
        child = await asyncio.create_subprocess_exec(
            "./litmus", "--keep-going", f"http://127.0.0.1:{port}/team/dav/", username, password)
        return await asyncio.wait_for(child.wait(), timeout=120)


raise SystemExit(asyncio.run(main()))
