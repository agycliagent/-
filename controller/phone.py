"""One-shot, signed MCP client. Private key bytes stay on the controller machine."""
import argparse
import asyncio
from contextlib import asynccontextmanager
from contextvars import ContextVar
import json
import logging
import os
from pathlib import Path
import re
import secrets
import socket
import ssl
import sys
import time

import httpx
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from mcp import ClientSession, types
from mcp.client.streamable_http import streamable_http_client
from mcp.shared.exceptions import McpError

HANDSHAKE_SECONDS = 12
CALL_SECONDS = 80  # Covers the phone's 55 s approval deadline and the response.
RETRY_DELAYS = (0.4, 1.2)


class ControllerError(RuntimeError):
    """A fixed diagnostic safe to display, with no server data or key paths."""


ALLOWED = {"phone_identity", "phone_display", "phone_key", "phone_settings",
           "phone_tap", "phone_swipe"}


def load_key(path, create=False):
    if create:
        path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "wb") as out:
            out.write(Ed25519PrivateKey.generate().private_bytes_raw())
    if path.is_symlink() or not path.is_file() or path.stat().st_mode & 0o077:
        raise ValueError("Private controller key must be a regular file with mode 0600")
    return Ed25519PrivateKey.from_private_bytes(path.read_bytes())


def base_url(url):
    # Check the original ASCII spelling before any URL parser can strip
    # whitespace, normalize escapes or discard an empty query/fragment.
    match = re.fullmatch(
        r"(https://[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.trycloudflare\.com(?::443)?"
        r"|http://127\.0\.0\.1:([1-9][0-9]{0,4}))(?:/mcp|/)?", url)
    if not match or (match[2] and int(match[2]) > 65535):
        raise ValueError("请使用手机最新的 HTTPS 协助地址或本机 127.0.0.1 测试端口。")
    return match[1]


class Proof(httpx.Auth):
    requires_request_body = True

    def __init__(self, key, challenge):
        session, stamp = challenge.split(".")
        if not re.fullmatch(r"[0-9a-f]{48}", session) or not re.fullmatch(r"[0-9]{1,12}", stamp):
            raise ValueError("Invalid assistance challenge")
        self.key = key
        self.session = session
        self.offset = int(stamp) - time.monotonic()

    def auth_flow(self, request):
        if request.method == "POST" and request.url.raw_path == b"/mcp":
            stamp = int(time.monotonic() + self.offset)
            nonce = secrets.token_hex(16)
            header = f"android-assist-v1\nPOST\n/mcp\n{self.session}\n{stamp}\n{nonce}\n"
            signed = self.key.sign(header.encode("ascii") + request.content)
            request.headers["X-Controller-Proof"] = f"{stamp}.{nonce}.{signed.hex()}"
        yield request


async def get_challenge(client, root):
    # An empty, unsigned request can never invoke a tool. Only accept the
    # expected 401 challenge, and never automatically replay a tool call.
    root = base_url(root)
    request = client.build_request("POST", root + "/mcp", json={})
    response = await client.send(request, stream=True, auth=None, follow_redirects=False)
    try:
        # Check the status before reading the body. A dropped error page must
        # not turn a definitive 403 or redirect into a retryable read error.
        if response.status_code != 401:
            response.raise_for_status()
            raise RuntimeError("MCP server did not require controller authentication")
        header = response.headers.get("WWW-Authenticate", "")
        match = re.fullmatch(r'PhoneSignature challenge="([0-9a-f]{48}\.[0-9]{1,12})"', header)
        if match:
            # Drain the small reply to reuse the TLS connection.
            await response.aread()
            return match.group(1)
        if header or (await response.aread()).strip() != b"controller proof required":
            raise RuntimeError("Missing or malformed phone authentication challenge")
    finally:
        await response.aclose()
    # Legacy 1.1.0 server. Only the public challenge can come from here.
    request = client.build_request("GET", root + "/session")
    legacy = await client.send(request, stream=True, auth=None, follow_redirects=False)
    try:
        legacy.raise_for_status()
        await legacy.aread()
        return legacy.text
    finally:
        await legacy.aclose()


class _Client(httpx.AsyncClient):
    # The SDK uses stream() for signed RPCs and can consume transport errors in
    # its background writer. Keep the original cause for status/timeout handling.
    failure = None
    tool_sent = False

    @asynccontextmanager
    async def stream(self, method, url, **kwargs):
        rpc = kwargs.get("json", {})
        if method != "POST" or rpc.get("method") not in {
                "initialize", "notifications/initialized", "tools/list", "tools/call"}:
            raise ControllerError("手机返回了不支持的 MCP 会话。")
        if rpc["method"] == "tools/call":
            if self.tool_sent:
                raise ControllerError("已阻止重复发送工具调用。")
            self.tool_sent = True
        try:
            async with super().stream(method, url, **kwargs) as response:
                response.raise_for_status()
                # This server is stateless JSON only. An unexpected 202, HTML
                # page or mismatched id otherwise leaves the SDK waiting for a reply.
                if "mcp-session-id" in response.headers:
                    raise ControllerError("请确认地址指向手机协助服务。")
                if "id" in rpc:
                    mime = response.headers.get("content-type", "").split(";")[0].strip().lower()
                    if response.status_code != 200 or mime != "application/json":
                        raise ControllerError("手机返回的响应格式无效，请核对最新协助地址。")
                    msg = types.JSONRPCMessage.model_validate_json(await response.aread()).root
                    if not isinstance(msg, (types.JSONRPCResponse, types.JSONRPCError)) or msg.id != rpc["id"]:
                        raise ControllerError("手机响应与请求不匹配。")
                yield response
        except Exception as exc:
            self.failure = exc
            raise


@asynccontextmanager
async def _connection(root):
    # SDK 1.29 logs raw transport exceptions, including signed URLs, when
    # notifications fail. Do not silence unrelated clients in other tasks.
    active = ContextVar("phone_connection", default=False)
    token = active.set(True)

    def outside_call(record):
        return not active.get()

    logs = [logging.getLogger(name) for name in ("mcp.client.streamable_http", "httpx")]
    for log in logs:
        log.addFilter(outside_call)
    try:
        async with _Client(timeout=httpx.Timeout(CALL_SECONDS, connect=8), follow_redirects=False,
                           trust_env=root.startswith("https://")) as client:
            yield client
    finally:
        for log in logs:
            log.removeFilter(outside_call)
        active.reset(token)


def _tls_error(error):
    cause = error
    while cause is not None:
        if isinstance(cause, ssl.SSLError):
            return True
        cause = cause.__cause__
    # Backends can wrap SSL exceptions without retaining their original type.
    return isinstance(error, httpx.ConnectError) and any(
        word in str(error).lower() for word in ("ssl", "certificate", "tls"))


def _diagnose(error):
    """Return only a fixed message and whether a new handshake is safe."""
    if isinstance(error, ControllerError):
        return str(error), False
    if isinstance(error, httpx.HTTPStatusError):
        status = error.response.status_code
        if status == 401:
            return "签名验证失败（401），请核对手机配对的控制端公钥及本次协助地址。", False
        if status == 403:
            return "访问被拒绝（403），请核对最新协助地址和网络访问权限。", False
        if status in (404, 410, 530):
            return "协助地址可能已过期，请从手机复制最新地址。", False
        if 300 <= status < 400:
            return "协助地址发生重定向，已停止连接。", False
        if status in (502, 503, 504):
            return f"临时通道不可用（{status}），请检查手机是否仍在线。", True
        return f"连接失败（HTTP {status}），请检查手机上的协助状态。", False
    if _tls_error(error):
        return "TLS 验证失败，请检查证书、设备时间和网络。", False
    if isinstance(error, (TimeoutError, asyncio.TimeoutError, httpx.TimeoutException)):
        return "等待手机响应超时，请核对协助状态和网络。", True
    if isinstance(error, httpx.ConnectError) and getattr(error.__cause__, "errno", None) == socket.EAI_NONAME:
        return "无法解析协助地址，地址可能已过期，请从手机重新复制。", False
    if isinstance(error, (httpx.NetworkError, httpx.RemoteProtocolError)):
        return "无法连接手机，请检查网络和最新协助地址。", True
    if isinstance(error, McpError) and error.error.code == -32602:
        return "工具或参数无效，请核对手机模式和参数。", False
    return "手机协助响应无效，请核对地址及客户端版本。", False


async def _discover(session):
    hello = await session.initialize()
    names = sorted(t.name for t in (await session.list_tools()).tools)
    if (hello.serverInfo.name != "android-phone-assist" or not names
            or not set(names) <= ALLOWED or len(names) != len(set(names))):
        raise ControllerError("对端不是受限的手机协助服务，已停止连接。")
    return {"name": hello.serverInfo.name, "version": hello.serverInfo.version, "tools": names}


async def invoke(url, key, tool="list", params=None):
    if tool != "list" and tool not in ALLOWED:
        raise ValueError("不支持此协助工具。")
    root = base_url(url)
    for delay in (0, *RETRY_DELAYS):
        if delay:
            await asyncio.sleep(delay)
        async with _connection(root) as client:
            calling = False
            try:
                deadline = time.monotonic() + HANDSHAKE_SECONDS
                challenge = await asyncio.wait_for(get_challenge(client, root), HANDSHAKE_SECONDS)
                client.auth = Proof(key, challenge)
                async with streamable_http_client(root + "/mcp", http_client=client,
                                                  terminate_on_close=False) as (reader, writer, _):
                    async with ClientSession(reader, writer) as session:
                        info = await asyncio.wait_for(_discover(session), deadline - time.monotonic())
                        if tool == "list":
                            return info
                        if tool not in info["tools"]:
                            raise ControllerError("当前手机模式未提供此工具。")
                        calling = True  # No retries beyond this point, even on SDK-internal errors.
                        result = await asyncio.wait_for(session.call_tool(tool, params or {}), CALL_SECONDS)
                        return result.model_dump(mode="json", exclude_none=True)
            except Exception as exc:
                # AnyIO can wrap session failures in nested exception groups.
                error = client.failure or exc
                while getattr(error, "exceptions", None):
                    error = error.exceptions[0]
                message, temporary = _diagnose(error)
                if calling:
                    message += " 本次请求未重发，请先在手机核实执行结果。"
                if calling or not temporary:
                    break
    raise ControllerError(message) from None


def _tool_error(result):
    text = " ".join(item.get("text", "") for item in result.get("content", []))
    # Never print the remote text. Distinguish a guarded refusal from
    # an uncertain result without asking for another session grant.
    for reason, explanation in [
        ("请先点亮并解锁手机", "手机已锁定或熄屏，本次请求已拒绝，解锁后不会自动补做。"),
        ("请将手机协助切回前台", "请把「手机协助」切到前台，本次请求已拒绝。"),
        ("需要先将目标应用与手机协助分屏", "请把目标应用和「手机协助」分屏，并点回协助窗口。"),
        ("请让协助窗口完整显示操作预告", "预告显示不全，请调整协助窗口大小。"),
        ("已在手机取消", "手机持有者取消了操作。"),
        ("已在通知栏拒绝", "手机持有者拒绝了操作。"),
        ("本次操作已取消", "操作预告已中断，手机取消了本次请求。"),
        ("操作预告已失效", "操作预告已失效，本次请求已取消。"),
    ]:
        if reason in text:
            return explanation
    if "timed out" in text or "超时" in text:
        return "手机确认超时，请检查手机上的协助状态。"
    if any(word in text for word in ("declined", "denied on the local terminal", "已拒绝", "已在手机拒绝")):
        return "手机已拒绝本次操作。"
    if "awaiting local approval" in text:
        return "手机正等待确认另一项操作。"
    if "invalid" in text:
        return "操作参数无效，请核对输入。"
    return "手机未能完成操作，请在手机上查看原因。"


class _Parser(argparse.ArgumentParser):
    def error(self, message):
        # argparse normally echoes invalid argument values, including URLs.
        self.exit(2, "参数错误，请运行 --help 查看用法。\n")


def main():
    p = _Parser(description=__doc__)
    p.add_argument("--key", type=Path, required=True)
    p.add_argument("--new-key", action="store_true")
    p.add_argument("--url")
    p.add_argument("tool", nargs="?", default="list", choices=sorted(ALLOWED | {"list"}))
    p.add_argument("params", nargs="?", default="{}")
    opts = p.parse_args()
    try:
        key = load_key(opts.key, opts.new_key)
    except (OSError, ValueError):
        raise ControllerError("密钥文件不可用，请检查文件、0600 权限及是否重复使用 --new-key。") from None
    if opts.url is None:
        print(key.public_key().public_bytes_raw().hex())
        return
    try:
        base_url(opts.url)
        params = json.loads(opts.params)
        if not isinstance(params, dict):
            raise ValueError()
    except ValueError:
        raise ControllerError("请检查协助地址及 JSON 对象格式的工具参数。") from None
    result = asyncio.run(invoke(opts.url, key, opts.tool, params))
    if result.get("isError"):
        print(json.dumps({"isError": True, "content": [{"type": "text", "text": _tool_error(result)}]},
                         ensure_ascii=False))
        raise SystemExit(1)
    print(json.dumps(result, ensure_ascii=False))


if __name__ == "__main__":
    # SDK exception logs can include untrusted responses and request headers.
    logging.disable(logging.CRITICAL)
    try:
        main()
    except ControllerError as error:
        sys.exit(str(error))
    except KeyboardInterrupt:
        sys.exit("已取消，请在手机核实未完成的操作。")
    except Exception:
        sys.exit("连接失败，请检查控制端环境及手机协助状态。")
