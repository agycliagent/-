"""Exercise signed calls with the official MCP SDK. No internet or real phone."""
import asyncio
import socket
import sys
import tempfile
from pathlib import Path

import httpx
import pexpect
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

from adb_integration import FAKE_ADB, SERIAL

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from controller.phone import ALLOWED, Proof, get_challenge, invoke, load_key


async def check_handshake():
    value = "a" * 48 + ".1234567890"
    root = "https://unit-test.trycloudflare.com"
    log = []
    def respond(request):
        log.append((request.method, request.url.path))
        assert "X-Controller-Proof" not in request.headers
        if request.url.path == "/session":
            return httpx.Response(403)
        assert request.method == "POST" and request.content == b"{}"
        return httpx.Response(401, headers={"WWW-Authenticate": f'PhoneSignature challenge="{value}"'})
    async with httpx.AsyncClient(transport=httpx.MockTransport(respond)) as client:
        assert await get_challenge(client, root) == value
        assert log == [("POST", "/mcp")]

    def legacy(request):
        if request.url.path == "/session":
            return httpx.Response(200, text=value)
        return httpx.Response(401, text="controller proof required\n")
    async with httpx.AsyncClient(transport=httpx.MockTransport(legacy)) as client:
        assert await get_challenge(client, root) == value

    for code, header in [(200, ""), (401, "Bearer"), (401, 'PhoneSignature challenge="invalid"'), (403, "")]:
        def refuse(request):
            assert request.url.path == "/mcp"
            return httpx.Response(code, headers={"WWW-Authenticate": header})
        async with httpx.AsyncClient(transport=httpx.MockTransport(refuse)) as client:
            try:
                await get_challenge(client, root)
            except (RuntimeError, httpx.HTTPStatusError):
                continue
            raise AssertionError("unexpected authentication response accepted")


async def check(binary, root):
    await check_handshake()
    key = load_key(root / "test.key", True)
    assert key.private_bytes_raw() == load_key(root / "test.key").private_bytes_raw()
    pub = key.public_key().public_bytes_raw().hex()
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    app = pexpect.spawn(str(binary), ["assist", "--mode", "adb", "--port", str(port),
                                     "--controller-key", pub], env={"HOME": str(root), "PATH": str(root)},
                        cwd=str(root), timeout=8, encoding="utf-8")
    try:
        app.expect("60 分钟后到期")
        assert "Bearer" not in app.before
        url = f"http://127.0.0.1:{port}"
        async with httpx.AsyncClient(trust_env=False, timeout=8) as client:
            challenge = await get_challenge(client, url)
            legacy = (await client.get(url + "/session")).text
            assert challenge.split(".")[0] == legacy.split(".")[0]
            def signed(key, body=b"{}"):
                req = client.build_request("POST", url + "/mcp", content=body)
                return next(Proof(key, challenge).auth_flow(req))
            assert (await client.post(url + "/mcp")).status_code == 401
            assert (await client.post(url + "/mcp", headers={"Authorization":"Bearer old"})).status_code == 401
            assert (await client.send(signed(Ed25519PrivateKey.generate()))).status_code == 401
            req = signed(key)
            assert (await client.post(url + "/mcp", content=b"other", headers={
                "X-Controller-Proof": req.headers["X-Controller-Proof"]})).status_code == 401
            req = signed(key)
            req.headers["Origin"] = "https://example.org"
            assert (await client.send(req)).status_code == 403
            req = signed(key)
            req.headers["Host"] = "example.org"
            assert (await client.send(req)).status_code == 403
            req = signed(key)
            assert (await client.send(req)).status_code != 401
            assert (await client.send(req)).status_code == 401
        info = await invoke(url, key)
        assert set(info["tools"]) == ALLOWED, info
        assert info["name"] == "android-phone-assist"
        for authorized in (False, True):
            task = asyncio.create_task(invoke(url, key, "phone_identity"))
            await app.expect(r'命令 "id".*请输入 ([0-9a-f]{6}) 后回车', async_=True)
            app.sendline(app.match.group(1) if authorized else "deny")
            result = await asyncio.wait_for(task, 8)
            assert bool(result["isError"]) != authorized, result
            if authorized:
                assert result["structuredContent"]["stdout"].strip() == "id"
        log = (root / "calls").read_text()
        assert log.count('"shell"') == 1, log
        app.sendcontrol("c")
        app.expect(pexpect.EOF)
        print("PASS: signed MCP, restricted tools, invalid key, tampering, replay, host, refusal, approval and exit")
    finally:
        app.close(force=True)


if __name__ == "__main__":
    if len(sys.argv) != 2 or not __debug__:
        sys.exit("Usage: python3 tests/assist_integration.py /path/to/android-shell-mcp")
    with tempfile.TemporaryDirectory(prefix="assist-test-") as path:
        root = Path(path)
        (root / "devices").write_text(f"{SERIAL}\tdevice\n")
        adb = root / "adb"
        adb.write_text(f"#!{sys.executable}\n" + FAKE_ADB)
        adb.chmod(0o700)
        asyncio.run(check(Path(sys.argv[1]).resolve(strict=True), root))
