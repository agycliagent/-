"""Run python3 tests/controller_offline.py. Real MCP SDK, in-memory HTTP only."""
import asyncio
from contextlib import redirect_stderr, redirect_stdout
import io
import json
import logging
from pathlib import Path
import runpy
import ssl
import sys
import tempfile
import unittest
from unittest.mock import patch

import httpx
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from controller import phone

URL = "http://127.0.0.1:4321/mcp"
SECRET = "do-not-print-test-marker"
CHALLENGE = 'PhoneSignature challenge="' + "f" * 48 + '.1700000000"'


class Endpoint:
    """Inject faults by protocol method, without bypassing the SDK or signing."""
    def __init__(self):
        self.called = []
        self.faults = {}
        self.key_proofs = []
        self.result = {"content": [{"type": "text", "text": "ok"}], "isError": False}

    async def handle(self, request):
        message = json.loads(request.content)
        method = message.get("method", "challenge")
        self.called.append(method)
        self.key_proofs.append(request.headers.get("X-Controller-Proof"))
        if self.faults.get(method):
            fault = self.faults[method].pop(0)
            if isinstance(fault, Exception):
                raise fault
            if isinstance(fault, int):
                return httpx.Response(fault, headers={"Location": "/unexpected"}, text=SECRET)
            if callable(fault):
                return await fault()
            return fault
        if method == "challenge":
            return httpx.Response(401, headers={"WWW-Authenticate": CHALLENGE})
        if method == "notifications/initialized":
            return httpx.Response(202)
        responses = {
            "initialize": {"protocolVersion": "2025-06-18", "capabilities": {"tools": {}},
                           "serverInfo": {"name": "android-phone-assist", "version": "test"}},
            "tools/list": {"tools": [{"name": "phone_identity", "inputSchema": {"type": "object"}}]},
            "tools/call": self.result,
        }
        return httpx.Response(200, json={"jsonrpc": "2.0", "id": message["id"],
                                         "result": responses[method]})


class ConnectionTests(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.endpoint = Endpoint()
        self.key = Ed25519PrivateKey.generate()
        original = phone._Client

        def client(**options):
            return original(transport=httpx.MockTransport(self.endpoint.handle), **options)

        for item in (patch.object(phone, "_Client", client), patch.object(phone, "RETRY_DELAYS", (0, 0))):
            item.start()
            self.addCleanup(item.stop)

    async def call(self):
        return await asyncio.wait_for(phone.invoke(URL, self.key, "phone_identity"), 2)

    async def failure(self, diagnostic):
        with self.assertRaisesRegex(phone.ControllerError, diagnostic) as error:
            await self.call()
        self.assertNotIn(SECRET, str(error.exception))

    async def test_safe_handshake_retries(self):
        self.endpoint.faults = {"challenge": [502], "initialize": [503]}
        self.assertFalse((await self.call())["isError"])
        self.assertEqual(self.endpoint.called, [
            "challenge", "challenge", "initialize", "challenge", "initialize",
            "notifications/initialized", "tools/list", "tools/call"])
        proofs = [p for p in self.endpoint.key_proofs if p is not None]
        self.assertEqual(len(set(proofs)), 5)
        self.assertEqual(self.endpoint.key_proofs.count(None), 3)

    async def test_bounded_temporary_failures(self):
        self.endpoint.faults = {"tools/list": [httpx.ReadTimeout(SECRET),
                                               httpx.RemoteProtocolError(SECRET), 504]}
        await self.failure("504")
        self.assertEqual(self.endpoint.called.count("tools/list"), 3)
        self.assertNotIn("tools/call", self.endpoint.called)

    async def test_no_retry_or_redirect(self):
        tls = httpx.ConnectError(SECRET)
        tls.__cause__ = ssl.SSLCertVerificationError(SECRET)
        for stage, fault, diagnostic in [
            ("challenge", 403, "403"), ("challenge", 307, "重定向"),
            ("challenge", 530, "过期"), ("challenge", tls, "TLS"),
            ("challenge", 401, "无效"), ("initialize", 401, "公钥"),
            ("initialize", 403, "403"), ("tools/list", 302, "重定向"),
            ("tools/list", 404, "过期"), ("tools/list", 202, "格式"),
            ("tools/list", httpx.Response(200, json={"jsonrpc": "2.0", "id": 99,
                                                     "result": {}}), "不匹配"),
            ("initialize", httpx.Response(200, content=SECRET,
                                          headers={"Content-Type": "application/json"}), "无效"),
        ]:
            with self.subTest(stage=stage, diagnostic=diagnostic):
                self.endpoint = Endpoint()
                self.endpoint.faults = {stage: [fault]}
                await self.failure(diagnostic)
                self.assertEqual(self.endpoint.called.count("challenge"), 1)
                self.assertEqual(self.endpoint.called[-1], stage)

    async def test_broken_forbidden_page_and_private_sdk_logs(self):
        class BrokenPage(httpx.AsyncByteStream):
            async def __aiter__(self):
                yield b"partial"
                raise httpx.ReadError(SECRET)

        self.endpoint.faults = {"challenge": [httpx.Response(403, stream=BrokenPage())]}
        await self.failure("403")
        self.assertEqual(self.endpoint.called, ["challenge"])

        waiting, release = asyncio.Event(), asyncio.Event()

        async def reject():
            waiting.set()
            await release.wait()
            return httpx.Response(403, text=SECRET)

        self.endpoint.faults = {"notifications/initialized": [reject]}
        logger = logging.getLogger("mcp.client.streamable_http")
        before = logger.filters.copy()
        with self.assertLogs(logger, level="DEBUG") as log:
            task = asyncio.create_task(self.failure("403"))
            await asyncio.wait_for(waiting.wait(), 1)
            logger.info("unrelated client still logging")
            release.set()
            await task
        self.assertEqual([record.getMessage() for record in log.records], ["unrelated client still logging"])
        self.assertEqual(before, logger.filters)

    async def test_never_resend_tool(self):
        for fault in [502, 503, 504, httpx.ConnectError(SECRET), httpx.ReadTimeout(SECRET),
                      httpx.RemoteProtocolError(SECRET), 307, 401]:
            with self.subTest(fault=type(fault).__name__):
                self.endpoint = Endpoint()
                self.endpoint.faults = {"tools/call": [fault]}
                await self.failure("未重发")
                self.assertEqual(self.endpoint.called.count("tools/call"), 1)
                self.assertEqual(self.endpoint.called.count("challenge"), 1)

    async def test_deadlines_and_external_cancellation(self):
        started, stopped = asyncio.Event(), asyncio.Event()

        async def stall():
            started.set()
            try:
                await asyncio.Event().wait()
            finally:
                stopped.set()

        self.endpoint.faults = {"tools/list": [stall] * 3}
        with patch.object(phone, "HANDSHAKE_SECONDS", 0.15):
            await self.failure("超时")
        self.assertEqual(self.endpoint.called.count("tools/list"), 3)
        self.assertNotIn("tools/call", self.endpoint.called)

        self.endpoint.faults = {"tools/call": [stall, stall]}
        stopped.clear()
        with patch.object(phone, "CALL_SECONDS", 0.15):
            await self.failure("未重发")
        self.assertTrue(stopped.is_set())
        self.assertEqual(self.endpoint.called.count("tools/call"), 1)

        started.clear()
        stopped.clear()
        task = asyncio.create_task(self.call())
        await asyncio.wait_for(started.wait(), 1)
        task.cancel()
        with self.assertRaises(asyncio.CancelledError):
            await task
        self.assertTrue(stopped.is_set())
        self.assertEqual(self.endpoint.called.count("tools/call"), 2)


class InputTests(unittest.TestCase):
    def test_session_diagnostics_hide_untrusted_text(self):
        for reason, expected in [
            ("请先点亮并解锁手机", "已锁定"),
            ("请将手机协助切回前台", "前台"),
            ("需要先将目标应用与手机协助分屏", "分屏"),
            ("请让协助窗口完整显示操作预告", "窗口大小"),
            ("已在手机取消", "取消"),
            ("已在通知栏拒绝", "拒绝"),
            ("协助窗口已离开前台，本次操作已取消", "取消"),
            ("操作预告已失效", "失效"),
        ]:
            with self.subTest(reason=reason):
                message = phone._tool_error({"content": [{"text": "not completed on phone: " + reason + SECRET}]})
                self.assertIn(expected, message)
                self.assertNotIn(SECRET, message)

    def test_original_url(self):
        remote = "https://sample-1.trycloudflare.com"
        for root in [remote, remote + ":443", "http://127.0.0.1:1", "http://127.0.0.1:65535"]:
            for path in ("", "/", "/mcp"):
                self.assertEqual(phone.base_url(root + path), root)
        for address in [remote + suffix for suffix in ("?", "#", ":", ":444", "/mcp?", "/mcp/",
                                                       "//mcp", ".example", "/%6dcp", "\n")] + [
            " " + remote, remote.replace("sample", "sam\tple"), "https://a@sample.trycloudflare.com",
            "https://-name.trycloudflare.com", "https://bad-.trycloudflare.com",
            "https://" + "x" * 64 + ".trycloudflare.com", "https://a.b.trycloudflare.com",
            "http://sample.trycloudflare.com", "http://localhost:8080", "http://127.0.0.1:0",
            "http://127.0.0.1:080", "http://127.0.0.1:65536", "http://127.0.0.1:1#",
        ]:
            with self.subTest(address=address), self.assertRaises(ValueError):
                phone.base_url(address)

    def test_safe_cli_output(self):
        endpoint = Endpoint()

        async def offline(transport, request):
            return await endpoint.handle(request)

        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / SECRET
            phone.load_key(path, create=True)
            args = [phone.__file__, "--key", str(path), "--url", URL, "phone_identity"]
            for stage, diagnostic in [("challenge", "403"), ("initialize", "公钥"),
                                      ("notifications/initialized", "403"), ("tools/call", "拒绝")]:
                with self.subTest(stage=stage):
                    endpoint = Endpoint()
                    if stage == "tools/call":
                        endpoint.result = {"content": [{"type": "text", "text": "已在手机拒绝" + SECRET}],
                                           "isError": True}
                    else:
                        endpoint.faults = {stage: [401 if stage == "initialize" else 403]}
                    out = io.StringIO()
                    before = logging.root.manager.disable
                    try:
                        with patch.object(httpx.AsyncHTTPTransport, "handle_async_request", offline), \
                                patch.object(sys, "argv", args), redirect_stderr(out), redirect_stdout(out), \
                                self.assertRaises(SystemExit) as exit_info:
                            runpy.run_path(phone.__file__, run_name="__main__")
                    finally:
                        logging.disable(before)
                    message = str(exit_info.exception) + out.getvalue()
                    self.assertIn(diagnostic, message)
                    self.assertNotIn(SECRET, message)
                    self.assertNotIn("Traceback", message)
                    self.assertEqual(endpoint.called.count("challenge"), 1)


if __name__ == "__main__":
    unittest.main()
