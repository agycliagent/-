"""Linux host integration test for the APK's native bridge. No phone or tunnel."""
import asyncio
import json
import os
from pathlib import Path
import re
import shutil
import sys
import tempfile
from unittest.mock import patch

import httpx
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from controller.phone import Proof, get_challenge, invoke, load_key


BASIC = {"phone_identity", "phone_display", "phone_settings"}
GESTURES = {"phone_key", "phone_tap", "phone_swipe"}
TIMEOUT = 8

# This is the only executable next to the copied bridge. It reports a synthetic
# registration and blocks until the bridge terminates it. It never opens a socket.
STUB = r"""
import os, signal, sys
from pathlib import Path
args = sys.argv[1:]
assert args[0] == "tunnel" and "--no-autoupdate" in args
cfg = Path(args[args.index("--config") + 1])
assert cfg.parent == Path.cwd() and cfg.read_text() == "{}\n"
host = args[args.index("--http-host-header") + 1]
assert host.startswith("127.0.0.1:") and args[args.index("--url") + 1] == "http://" + host
assert args[args.index("--metrics") + 1] == "127.0.0.1:0"
Path("stub.info").write_text(f"{os.getpid()} {host}")
print("INF https://offline-test.trycloudflare.com", file=sys.stderr, flush=True)
print("INF Registered tunnel connection", file=sys.stderr, flush=True)
print("ERR Connection terminated", file=sys.stderr, flush=True)
print("INF Registered tunnel connection", file=sys.stderr, flush=True)
signal.pause()
"""


async def event(proc, kind):
    line = await asyncio.wait_for(proc.stdout.readline(), TIMEOUT)
    assert line, f"bridge stopped before {kind}"
    data = json.loads(line)
    assert data["event"] == kind, data
    return data


async def check_auth(url, key, basic):
    async with httpx.AsyncClient(trust_env=False, timeout=TIMEOUT) as client:
        challenge = await get_challenge(client, url)
        headers = {"Accept": "application/json, text/event-stream"}
        call = {"jsonrpc": "2.0", "id": 1, "method": "tools/call",
                "params": {"name": "phone_identity", "arguments": {}}}
        for auth in (None, Proof(Ed25519PrivateKey.generate(), challenge)):
            response = await client.post(url + "/mcp", json=call, headers=headers, auth=auth)
            assert response.status_code == 401, response.status_code
        if basic:
            # Bypass the controller's local tool-list check to test the server itself.
            call["params"] = {"name": "phone_key", "arguments": {"key": "home"}}
            response = await client.post(url + "/mcp", json=call, headers=headers,
                                         auth=Proof(key, challenge))
            assert response.json()["error"]["code"] == -32602, response.text


async def check_calls(proc, url, key, basic):
    # invoke() initializes and calls tools using the official Python MCP client.
    async def call(tool="list", args=None):
        return await asyncio.wait_for(invoke(url, key, tool, args), TIMEOUT)

    info = await call()
    assert set(info["tools"]) == (BASIC if basic else BASIC | GESTURES), info
    await check_auth(url, key, basic)
    swipe = dict(x1=0, y1=0, x2=900, y2=600, duration_ms=300)
    actions = [("phone_identity", {}), ("phone_display", {}), ("phone_settings", {})]
    if not basic:
        for tool, args in [
            ("phone_key", {"key": "power"}),
            ("phone_tap", {"x": -1, "y": 0}),
            ("phone_tap", {"x": 0, "y": 16384}),
            ("phone_swipe", dict(swipe, duration_ms=49)),
            ("phone_swipe", dict(swipe, duration_ms=3001)),
        ]:
            result = await call(tool, args)
            assert result["isError"] and "invalid arguments" in result["content"][0]["text"], result
        actions.extend([("phone_key", {"key": "back"}),
                        ("phone_tap", {"x": 230, "y": 450}), ("phone_swipe", swipe)])

    seen = set()
    for tool, args in actions:
        for approve in (False, True):
            task = asyncio.create_task(call(tool, args))
            try:
                request = await event(proc, "request")
                rid = request["id"]
                assert request["tool"] == tool and request["args"] == args, request
                assert re.fullmatch("[a-f0-9]{32}", rid) and rid not in seen, request
                if len(seen) == 1:
                    # Stale replies must not release this request, and a second
                    # caller must not replace the phone's open approval prompt.
                    old = {"id": next(iter(seen)), "ok": True, "value": "stale"}
                    proc.stdin.write(json.dumps(old).encode() + b"\n")
                    await proc.stdin.drain()
                    busy = await call("phone_settings")
                    assert busy["isError"] and "awaiting local approval" in busy["content"][0]["text"], busy
                seen.add(rid)
                assert not task.done(), "result arrived before approval"
                value = "模拟结果 " + tool if approve else "declined"
                reply = {"id": rid, "ok": approve, "value": value}
                proc.stdin.write(json.dumps(reply).encode() + b"\n")
                await proc.stdin.drain()
                assert (await event(proc, "clear"))["id"] == rid
                result = await task
                assert result["isError"] is not approve, result
                if approve:
                    assert result["structuredContent"] == {"stdout": value, "exit_code": 0}, result
                else:
                    assert "declined" in result["content"][0]["text"], result
            finally:
                if not task.done():
                    task.cancel()
                await asyncio.gather(task, return_exceptions=True)


async def check(binary, root, profile):
    key = load_key(root / "test.key", create=True)
    public = key.public_key().public_bytes_raw().hex()
    target = root / "libassist.so"
    shutil.copyfile(binary, target)
    target.chmod(0o700)
    stub = root / "libtunnel.so"
    stub.write_text(f"#!{sys.executable}\n" + STUB)
    stub.chmod(0o700)
    proc = await asyncio.create_subprocess_exec(
        str(target), public, profile, cwd=root,
        env={"HOME": str(root), "TMPDIR": str(root), "PATH": str(root)},
        stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE)
    try:
        addr = (await event(proc, "listening"))["address"]
        assert re.fullmatch(r"127\.0\.0\.1:[0-9]+", addr), addr
        online = await event(proc, "online")
        assert online["url"] == "https://offline-test.trycloudflare.com/mcp", online
        await event(proc, "offline")
        assert (await event(proc, "online")) == online
        pid, host = (root / "stub.info").read_text().split()
        assert host == addr
        await check_calls(proc, "http://" + addr, key, profile == "basic")
        if profile == "basic":
            proc.stdin.close()  # The Android parent disappeared.
        else:
            proc.terminate()  # Explicit stop.
        assert await asyncio.wait_for(proc.wait(), TIMEOUT) == 0
        assert not await proc.stdout.read(), "unexpected bridge event"
        assert not list(root.glob("assist-*.yml")), "tunnel config left behind"
        try:
            os.kill(int(pid), 0)
        except ProcessLookupError:
            pass
        else:
            raise AssertionError("mock tunnel process still running")
    finally:
        if proc.returncode is None:
            proc.kill()
            await asyncio.wait_for(proc.wait(), TIMEOUT)
    print(f"PASS {profile}: signed local MCP, per-call approval, refusal and child cleanup")


if __name__ == "__main__":
    if len(sys.argv) != 2 or not __debug__ or os.getuid() == 0:
        sys.exit("Run as a normal user: python3 apk/tests/bridge.py /path/to/host/libassist.so")
    binary = Path(sys.argv[1]).resolve(strict=True)
    # Keep the real controller on loopback even if the runner exports proxies.
    with patch.dict(os.environ, {"NO_PROXY": "*", "no_proxy": "*"}):
        for profile in ("basic", "gestures"):
            with tempfile.TemporaryDirectory(prefix="apk-bridge-") as folder:
                asyncio.run(check(binary, Path(folder).resolve(), profile))
