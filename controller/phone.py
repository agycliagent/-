"""One-shot, signed MCP client. Private key bytes stay on the controller machine."""
import argparse
import asyncio
import json
import os
from pathlib import Path
import re
import secrets
import time
from urllib.parse import urlsplit

import httpx
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from mcp import ClientSession
from mcp.client.streamable_http import streamable_http_client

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
    parts = urlsplit(url)
    if (parts.username is not None or parts.password is not None or parts.query
            or parts.fragment or parts.path not in ("", "/", "/mcp")):
        raise ValueError("Expected only the HTTPS endpoint, with optional /mcp")
    remote = (parts.scheme == "https" and parts.port in (None, 443)
              and re.fullmatch(r"[a-z0-9-]+\.trycloudflare\.com", parts.hostname or ""))
    loopback = (parts.scheme == "http" and parts.hostname == "127.0.0.1" and parts.port)
    if not (remote or loopback):
        raise ValueError("Use a secure Quick Tunnel URL or an authorized local port")
    return f"{parts.scheme}://{parts.netloc}"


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
    response = await client.post(root + "/mcp", json={})
    if response.status_code != 401:
        response.raise_for_status()
        raise RuntimeError("MCP server did not require controller authentication")
    header = response.headers.get("WWW-Authenticate", "")
    match = re.fullmatch(r'PhoneSignature challenge="([0-9a-f]{48}\.[0-9]{1,12})"', header)
    if match:
        return match.group(1)
    if not header and response.text.strip() == "controller proof required":
        # Legacy 1.1.0 server. Only the public challenge can come from here.
        legacy = await client.get(root + "/session")
        legacy.raise_for_status()
        return legacy.text
    raise RuntimeError("Missing or malformed phone authentication challenge")


async def invoke(url, key, tool="list", params=None):
    if tool != "list" and tool not in ALLOWED:
        raise ValueError("Unknown assistance tool")
    root = base_url(url)
    async with httpx.AsyncClient(timeout=httpx.Timeout(85, connect=12), follow_redirects=False) as client:
        client.auth = Proof(key, await get_challenge(client, root))
        async with streamable_http_client(root + "/mcp", http_client=client,
                                          terminate_on_close=False) as (reader, writer, _):
            async with ClientSession(reader, writer) as mcp:
                hello = await mcp.initialize()
                names = sorted(t.name for t in (await mcp.list_tools()).tools)
                if (hello.serverInfo.name != "android-phone-assist" or not names
                        or not set(names) <= ALLOWED or len(names) != len(set(names))):
                    raise RuntimeError("Not a restricted phone assistance server")
                if tool == "list":
                    return {"name": hello.serverInfo.name, "version": hello.serverInfo.version, "tools": names}
                if tool not in names:
                    raise ValueError("Tool unavailable in this mode")
                result = await mcp.call_tool(tool, params or {})
                return result.model_dump(mode="json", exclude_none=True)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--key", type=Path, required=True)
    p.add_argument("--new-key", action="store_true")
    p.add_argument("--url")
    p.add_argument("tool", nargs="?", default="list", choices=sorted(ALLOWED | {"list"}))
    p.add_argument("params", nargs="?", default="{}")
    opts = p.parse_args()
    key = load_key(opts.key, opts.new_key)
    if not opts.url:
        print(key.public_key().public_bytes_raw().hex())
        return
    params = json.loads(opts.params)
    if not isinstance(params, dict):
        p.error("params must be a JSON object")
    result = asyncio.run(invoke(opts.url, key, opts.tool, params))
    print(json.dumps(result, ensure_ascii=False))
    if result.get("isError"):
        raise SystemExit(1)


if __name__ == "__main__":
    main()
