"""Run with python3 tests/adb_integration.py ./android-shell-mcp (mcp 1.x).

The official Python MCP client talks to the compiled server. Only adb is fake.
"""

import asyncio
import json
import sys
import tempfile
import time
from datetime import timedelta
from pathlib import Path

from mcp import ClientSession, StdioServerParameters, stdio_client


SERIAL = "127.0.0.1:39351"
FAKE_ADB = r'''
import json
import sys
import time
from pathlib import Path

root = Path(__file__).parent
args = sys.argv[1:]
with (root / "calls").open("a") as log:
    print(json.dumps(args), file=log)
rows = (root / "devices").read_text().splitlines()
if args in (["devices"], ["devices", "-l"]):
    print("List of devices attached")
    for index, row in enumerate(rows, start=1):
        suffix = f"  model:Test transport_id:{index}" if "-l" in args else ""
        print(row + suffix)
    print()
    sys.exit(0)
if len(args) >= 2 and args[0] == "-s":
    state = dict(row.split() for row in rows).get(args[1])
    if args[2:] == ["get-state"] and state:
        print(state)
        sys.exit(0)
    if state == "device" and args[2:5] == ["shell", "-n", "-T"] and len(args) == 6:
        command = args[5]
        if command == "fail":
            print("simulated failure", file=sys.stderr)
            sys.exit(42)
        if command == "slow":
            time.sleep(12)
        if command == "large":
            sys.stdout.write("A" * 100000)
            sys.stderr.write("B" * 100000)
        else:
            print(command)
            print("stderr marker", file=sys.stderr)
        sys.exit(0)
sys.exit("unexpected adb invocation: " + repr(args))
'''


async def check(client: ClientSession, root: Path) -> None:
    await client.initialize()
    tools = {tool.name: tool for tool in (await client.list_tools()).tools}
    assert {"adb_devices", "adb_shell"} <= tools.keys(), tools
    schema = tools["adb_shell"].inputSchema
    assert "command" in schema.get("required", []), schema
    assert "timeout_seconds" in schema["properties"], schema

    devices = root / "devices"
    online = f"{SERIAL}\tdevice\n"
    devices.write_text(online)
    listing = await client.call_tool("adb_devices", {})
    assert not listing.isError and SERIAL in listing.model_dump_json(), listing

    async def shell(command: str, **options):
        return await client.call_tool("adb_shell", {"command": command, **options})

    calls = root / "calls"
    calls.write_text("")
    # A local shell interpreting the string would create this marker.
    marker = root / "host-executed"
    command = f"""printf '%s' "测试 $HOME $(printf bad > '{marker}')" | cat; echo '*'"""
    result = await shell(command, timeout_seconds=60)
    assert not result.isError, result
    assert not marker.exists(), "The server evaluated the command on the host"
    args = [json.loads(line) for line in calls.read_text().splitlines()]
    assert args[0] in (["devices"], ["devices", "-l"]), args
    assert args[-1] == ["-s", SERIAL, "shell", "-n", "-T", command], args
    out = result.structuredContent
    assert out and out["stdout"].rstrip("\r\n") == command, out
    assert out["stderr"].strip() == "stderr marker", out
    assert out["exit_code"] == 0 and out["timed_out"] is False, out
    assert out["truncated"] is False, out

    for rows in ("", "different\tdevice\n", f"{SERIAL}\toffline\n", f"{SERIAL}\tunauthorized\n",
                 online + "emulator-5554\tdevice\n"):
        devices.write_text(rows)
        calls.write_text("")
        result = await shell("must not run")
        assert result.isError, (rows, result)
        args = [json.loads(line) for line in calls.read_text().splitlines()]
        assert args and not any("shell" in arg for arg in args), (rows, args)

    devices.write_text(online)
    result = await shell("fail")
    assert result.isError, result
    assert result.structuredContent["exit_code"] == 42, result
    assert "simulated failure" in result.structuredContent["stderr"], result

    result = await shell("large")
    out = result.structuredContent
    assert not result.isError and out and out["truncated"] is True
    assert out["stdout"] == "A" * 65536, len(out["stdout"])
    assert out["stderr"] == "B" * 65536, len(out["stderr"])

    started = time.monotonic()
    result = await shell("slow", timeout_seconds=1)
    elapsed = time.monotonic() - started
    assert result.isError and 0.7 <= elapsed < 6, (elapsed, result)
    assert result.structuredContent["timed_out"] is True, result
    result = await shell("recovered")
    assert not result.isError and result.structuredContent["stdout"].strip() == "recovered", result


async def run(binary: Path) -> None:
    with tempfile.TemporaryDirectory(prefix="adb-mcp-") as tmp:
        root = Path(tmp).resolve()
        adb = root / "adb"
        adb.write_text(f"#!{sys.executable}\n" + FAKE_ADB)
        adb.chmod(0o700)
        server = StdioServerParameters(
            command=str(binary.resolve(strict=True)),
            args=["stdio", "--mode", "adb"],
            env={"PATH": str(root), "HOME": str(root)},
            cwd=root,
        )
        async with stdio_client(server) as (reader, writer):
            async with ClientSession(reader, writer, read_timeout_seconds=timedelta(seconds=8)) as client:
                await check(client, root)
    print("PASS: MCP stdio, simulated adb selection, quoting, errors, limits and timeout recovery")


if __name__ == "__main__":
    if len(sys.argv) != 2 or not __debug__:
        sys.exit("Usage: python3 tests/adb_integration.py /path/to/android-shell-mcp (no -O)")
    asyncio.run(run(Path(sys.argv[1])))
