"""Use the official Python SDK and a local pseudo-terminal. Only adb is fake."""
import asyncio
import json
import socket
import sys
import tempfile
from pathlib import Path

import httpx
import pexpect
from mcp import ClientSession
from mcp.client.streamable_http import streamable_http_client

from adb_integration import FAKE_ADB, SERIAL


async def exercise(binary, root):
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    server = pexpect.spawn(
        str(binary), ["http", "--mode", "adb", "--port", str(port)],
        env={"HOME": str(root), "PATH": str(root)}, cwd=str(root),
        encoding="utf-8", timeout=6,
    )
    try:
        server.expect(r"Authorization: Bearer ([0-9a-f]{64})")
        auth = {"Authorization": "Bearer " + server.match.group(1)}
        url = f"http://127.0.0.1:{port}/mcp"
        async with httpx.AsyncClient(trust_env=False, timeout=8) as client:
            assert (await client.post(url)).status_code == 401
            assert (await client.post(url, headers={"Authorization":"Bearer wrong"})).status_code == 401
            assert (await client.post(url, headers={**auth, "Origin": "https://example.org"})).status_code == 403
            assert (await client.post(url + "?token=ignored", headers=auth)).status_code == 404
            client.headers.update(auth)
            async with streamable_http_client(url, http_client=client, terminate_on_close=False) as (r, w, _):
                async with ClientSession(r, w) as session:
                    await session.initialize()
                    assert {tool.name for tool in (await session.list_tools()).tools} == {"adb_devices","adb_shell"}
                    for action in ["deny", "changed", "accept"]:
                        task = asyncio.create_task(session.call_tool("adb_shell", {"command": "id"}))
                        await server.expect(r"请输入 ([0-9a-f]{6}) 后回车", async_=True)
                        answer = server.match.group(1)
                        if action == "changed":
                            (root / "devices").write_text(f"another\tdevice\n")
                        server.sendline("no" if action == "deny" else answer)
                        result = await asyncio.wait_for(task, 8)
                        if action=="accept":
                            assert not result.isError and result.structuredContent["stdout"] == "id\n", result
                        else:
                            assert result.isError, result
                        (root / "devices").write_text(f"{SERIAL}\tdevice\n")
                    pending = asyncio.create_task(session.call_tool("adb_shell", {"command": "pending"}))
                    await server.expect(r"请输入 ([0-9a-f]{6}) 后回车", async_=True)
                    server.sendcontrol("c")
                    stopped = await asyncio.wait_for(pending, 6)
                    assert stopped.isError
        server.expect(pexpect.EOF, timeout=6)
        log = [json.loads(x) for x in (root / "calls").read_text().splitlines()]
        assert [call[-1] for call in log if "shell" in call] == ["id"], log
        print("PASS: HTTP authentication, official MCP client, local approval, device changes and shutdown")
    finally:
        server.close(force=True)


if __name__ == "__main__":
    if len(sys.argv) != 2 or not __debug__:
        sys.exit("Usage: python3 tests/http_integration.py /path/to/android-shell-mcp")
    with tempfile.TemporaryDirectory(prefix="http-mcp-") as directory:
        root = Path(directory)
        (root / "devices").write_text(f"{SERIAL}\tdevice\n")
        adb = root / "adb"
        adb.write_text(f"#!{sys.executable}\n" + FAKE_ADB)
        adb.chmod(0o700)
        asyncio.run(exercise(Path(sys.argv[1]).resolve(strict=True), root))
