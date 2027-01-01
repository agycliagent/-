"""Linux host integration test for the APK's native bridge. No phone or tunnel."""
import asyncio
from contextlib import asynccontextmanager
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
from controller.phone import Proof, get_challenge, invoke


BASIC = {"phone_identity", "phone_display", "phone_settings"}
GESTURES = {"phone_key", "phone_tap", "phone_swipe"}
TIMEOUT = 8

# This is the only executable next to the copied bridge. It reports a synthetic
# registration and blocks until the bridge terminates it. It never opens a socket.
STUB = r"""
import os, signal, sys, time
from pathlib import Path
args = sys.argv[1:]
assert args[0] == "tunnel" and "--no-autoupdate" in args
cfg = Path(args[args.index("--config") + 1])
assert cfg.parent == Path.cwd() and cfg.read_text() == "{}\n"
host = args[args.index("--http-host-header") + 1]
assert host.startswith("127.0.0.1:") and args[args.index("--url") + 1] == "http://" + host
assert args[args.index("--metrics") + 1] == "127.0.0.1:0"
def gate(name):
    while not Path(name).exists():
        time.sleep(0.01)

mode = os.environ["STUB_SCENARIO"]
with Path("stub.info").open("a") as log:
    print(os.getpid(), host, file=log)
number = len(Path("stub.info").read_text().splitlines())
if mode == "always" or (mode == "flaky" and number == 1):
    print("ERR i/o timeout sensitive-log-marker", file=sys.stderr, flush=True)
    sys.exit(1)
if mode == "fatal":
    print("ERR x509: invalid certificate sensitive-log-marker", flush=True)
    print("ERR i/o timeout", flush=True)
    sys.exit(1)
if mode == "limited":
    print("ERR status code: 429", flush=True)
    sys.exit(1)
if mode == "oversize":
    print("x" * 100000, flush=True)
    signal.pause()
if mode == "early":
    gate("register")
print("INF https://offline-test.trycloudflare.com", file=sys.stderr, flush=True)
print("INF Registered tunnel connection", file=sys.stderr, flush=True)
if mode == "flaky":
    print("ERR i/o timeout", flush=True)
    sys.exit(1)
gate("interrupt")
print("ERR Connection terminated", file=sys.stderr, flush=True)
print("INF Retrying connection in up to 1 seconds", file=sys.stderr, flush=True)
gate("resume")
print("INF https://unrelated.trycloudflare.com", file=sys.stderr, flush=True)
print("INF Registered tunnel connection", file=sys.stderr, flush=True)
print("INF Registered tunnel connection", file=sys.stderr, flush=True)
signal.pause()
"""


async def event(proc, kind):
    line = await asyncio.wait_for(proc.stdout.readline(), TIMEOUT)
    assert line, f"bridge stopped before {kind}"
    data = json.loads(line)
    assert data["event"] == kind, f"wanted {kind}, got {data.get('event')}"
    assert "sensitive-log-marker" not in line.decode()
    return data


async def quiet(proc):
    try:
        line = await asyncio.wait_for(proc.stdout.readline(), 0.12)
    except asyncio.TimeoutError:
        return
    raise AssertionError("unexpected bridge output" if line else "unexpected bridge exit")


async def check_auth(url, key, basic):
    async with httpx.AsyncClient(trust_env=False, timeout=TIMEOUT) as client:
        challenge = await get_challenge(client, url)
        headers = {"Accept": "application/json, text/event-stream"}
        call = {"jsonrpc": "2.0", "id": 1, "method": "tools/call",
                "params": {"name": "phone_identity", "arguments": {}}}
        for auth in (None, Proof(Ed25519PrivateKey.generate(), challenge)):
            response = await client.post(url + "/mcp", json=call, headers=headers, auth=auth)
            assert response.status_code == 401, response.status_code
            response = await client.post(url + "/mcp", json=dict(call, method="tools/list", params={}),
                                         headers=headers, auth=auth)
            assert response.status_code == 401, response.status_code
        for method, params in [("ping", {}), ("initialize", {}), ("tools/list", {"cursor": 3})]:
            response = await client.post(url + "/mcp", json=dict(call, method=method, params=params),
                                         headers=headers, auth=Proof(key, challenge))
            if method == "tools/list":
                assert "error" in response.json()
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


@asynccontextmanager
async def instance(binary, root, profile, scenario):
    # Ephemeral fixture only. No controller files are read or created.
    key = Ed25519PrivateKey.generate()
    public = key.public_key().public_bytes_raw().hex()
    target = root / "libassist.so"
    shutil.copyfile(binary, target)
    target.chmod(0o700)
    stub = root / "libtunnel.so"
    stub.write_text(f"#!{sys.executable}\n" + STUB)
    stub.chmod(0o700)
    proc = await asyncio.create_subprocess_exec(
        str(target), public, profile, cwd=root,
        env={"HOME": str(root), "TMPDIR": str(root), "PATH": str(root), "STUB_SCENARIO": scenario},
        stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE)
    try:
        addr = (await event(proc, "listening"))["address"]
        assert re.fullmatch(r"127\.0\.0\.1:[0-9]+", addr), addr
        yield proc, "http://" + addr, key
        assert not await proc.stdout.read(), "unexpected bridge event"
        assert not list(root.glob("assist-*.yml")), "tunnel config left behind"
        for line in (root / "stub.info").read_text().splitlines():
            pid, host = line.split()
            assert host == addr
            try:
                os.kill(int(pid), 0)
            except ProcessLookupError:
                continue
            raise AssertionError("mock tunnel process still running")
    finally:
        if proc.returncode is None:
            proc.kill()
            await asyncio.wait_for(proc.wait(), TIMEOUT)


async def handshake(url, key, method):
    async with httpx.AsyncClient(trust_env=False, timeout=TIMEOUT) as client:
        challenge = await get_challenge(client, url)
        params = {}
        if method == "initialize":
            params = {"protocolVersion": "2025-11-25", "capabilities": {},
                      "clientInfo": {"name": "test", "version": "1"}}
        response = await client.post(url + "/mcp",
                                     json={"jsonrpc": "2.0", "id": 7, "method": method, "params": params},
                                     headers={"Accept": "application/json, text/event-stream"},
                                     auth=Proof(key, challenge))
        response.raise_for_status()
        assert "result" in response.json()
        return challenge.split(".")[0]


async def cancel_request(proc, url, key):
    async with httpx.AsyncClient(trust_env=False, timeout=TIMEOUT) as client:
        proof = Proof(key, await get_challenge(client, url))
        body = {"jsonrpc": "2.0", "id": 13, "method": "tools/call",
                "params": {"name": "phone_identity", "arguments": {}}}
        call = asyncio.create_task(client.post(url + "/mcp", json=body, auth=proof,
                                               headers={"Accept": "application/json, text/event-stream"}))
        try:
            pending = await event(proc, "request")
        finally:
            call.cancel()
            await asyncio.gather(call, return_exceptions=True)
        assert (await event(proc, "clear"))["id"] == pending["id"]


async def check(binary, root, profile):
    early = profile == "gestures"
    async with instance(binary, root, profile, "early" if early else "normal") as (proc, url, key):
        if early:
            session = await handshake(url, key, "tools/list")
            await quiet(proc)
            (root / "register").touch()
        online = await event(proc, "online")
        assert online["url"] == "https://offline-test.trycloudflare.com/mcp"
        assert re.fullmatch("[0-9a-f]{48}", online["session"])
        if not early:
            await check_auth(url, key, True)
            await quiet(proc)
            session = await handshake(url, key, "initialize")
        assert online["session"] == session
        assert await event(proc, "verified") == {"event": "verified"}
        await asyncio.gather(*(handshake(url, key, "tools/list") for _ in range(4)))
        await quiet(proc)
        await cancel_request(proc, url, key)

        # Losing a connection invalidates any approval still on screen.
        call = asyncio.create_task(invoke(url, key, "phone_display"))
        try:
            pending = await event(proc, "request")
            (root / "interrupt").touch()
            await event(proc, "offline")
            assert (await event(proc, "clear"))["id"] == pending["id"]
            assert (await asyncio.wait_for(call, TIMEOUT))["isError"]
        finally:
            if not call.done():
                call.cancel()
            await asyncio.gather(call, return_exceptions=True)
        (root / "resume").touch()
        assert await event(proc, "online") == online
        await quiet(proc)
        assert (await invoke(url, key))["version"] == "1.3.0"
        assert await event(proc, "verified") == {"event": "verified"}
        await check_calls(proc, url, key, profile == "basic")
        if profile == "basic":
            proc.stdin.close()  # Android parent disappeared.
        else:
            proc.terminate()  # Explicit stop.
        assert await asyncio.wait_for(proc.wait(), TIMEOUT) == 0
        assert len((root / "stub.info").read_text().splitlines()) == 1
    print(f"PASS {profile}: verified ordering, reconnect, local approval, refusal and cleanup")


async def check_startup(binary, root, mode):
    scenario = "always" if mode == "stop" else mode
    async with instance(binary, root, "basic", scenario) as (proc, _, _):
        attempts = 1
        if mode in ("flaky", "always", "stop"):
            assert (await event(proc, "retry"))["attempt"] == 2
            if mode == "stop":
                proc.terminate()
            elif mode == "flaky":
                attempts = 2
                await event(proc, "online")
            else:
                attempts = 3
                assert (await event(proc, "retry"))["attempt"] == 3
        if mode != "stop":
            await event(proc, "error")
        assert await asyncio.wait_for(proc.wait(), TIMEOUT) == (0 if mode == "stop" else 1)
        assert len((root / "stub.info").read_text().splitlines()) == attempts
    print(f"PASS startup {mode}: {attempts} attempt(s)")


if __name__ == "__main__":
    if len(sys.argv) != 2 or not __debug__ or os.getuid() == 0:
        sys.exit("Run as a normal user: python3 apk/tests/bridge.py /path/to/host/libassist.so")
    binary = Path(sys.argv[1]).resolve(strict=True)
    # Keep the real controller on loopback even if the runner exports proxies.
    with patch.dict(os.environ, {"NO_PROXY": "*", "no_proxy": "*"}):
        for profile in ("basic", "gestures"):
            with tempfile.TemporaryDirectory(prefix="apk-bridge-") as folder:
                asyncio.run(check(binary, Path(folder).resolve(), profile))
        for scenario in ("flaky", "stop", "always", "fatal", "limited", "oversize"):
            with tempfile.TemporaryDirectory(prefix="apk-bridge-") as folder:
                asyncio.run(check_startup(binary, Path(folder).resolve(), scenario))
