"""API 33 Activity -> ARM64 MCP process -> controller, with a local-only relay fixture."""
import argparse
import asyncio
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
from zipfile import ZipFile

from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

HERE = Path(__file__).resolve().parent
TEST = "cn.local.phoneassist.RealFlowTest"
# This helper cannot create a real tunnel. It emits protocol fixtures on stderr.
RELAY = """
import os, re, sys, time
from pathlib import Path
td = Path(__file__).resolve().parent
host = sys.argv[sys.argv.index("--http-host-header") + 1]
assert re.fullmatch(r"127[.]0[.]0[.]1:[0-9]+", host)
assert sys.argv[sys.argv.index("--url") + 1] == "http://" + host
if not (td / "startup-attempt").exists():
    (td / "startup-attempt").touch()
    print("ERR simulated temporary network failure", file=sys.stderr, flush=True)
    sys.exit(1)
(td / "local-addr").write_text(host)
(td / "stub-pid").write_text(str(os.getpid()))
print("INF https://test-only.trycloudflare.com", file=sys.stderr, flush=True)
print("INF Registered tunnel connection", file=sys.stderr, flush=True)
for _ in range(6000):
    time.sleep(.02)
    for msg, line in (("simulate-offline", "ERR Connection terminated"),
                      ("simulate-online", "INF Registered tunnel connection")):
        if (td / msg).exists():
            (td / msg).unlink()
            print(line, file=sys.stderr, flush=True)
"""


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def launcher(path, command, marker=None):
    lines = ["#!" + shutil.which("sh"), "set -eu"]
    if marker:
        lines.append("echo $$ > " + shlex.quote(str(marker)))
    lines.append("exec " + shlex.join([str(s) for s in command]) + ' "$@"')
    path.write_text("\n".join(lines) + "\n")
    path.chmod(0o700)


def fixture(td, args):
    key = Ed25519PrivateKey.generate()
    (td / "temp-public").write_text(key.public_key().public_bytes_raw().hex())
    (td / "temp-private").write_bytes(key.private_bytes_raw())
    # Select only the MCP bridge. Never extract or run the bundled tunnel binary.
    with ZipFile(args.apk) as apk:
        bridge = apk.read("lib/arm64-v8a/libassist.so")
    require(bridge[:6] == b"\x7fELF\x02\x01" and bridge[18:20] == b"\xb7\x00",
            "Expected a little-endian ARM64 ELF bridge")
    (td / "apkbridge").write_bytes(bridge)
    (td / "apkbridge").chmod(0o700)
    launcher(td / "libassist.so", [args.qemu, "-L", args.sysroot, td / "apkbridge"],
             td / "bridge-pid")
    (td / "relay.py").write_text(RELAY)
    launcher(td / "libtunnel.so", [sys.executable, "-I", "-B", td / "relay.py"])


async def controller(action):
    # No production key path or real endpoint is accepted as input.
    td = Path(os.environ["FLOW_DIR"])
    sys.path.insert(0, os.environ["FLOW_REPO"])
    from controller.phone import ControllerError, invoke
    key = Ed25519PrivateKey.from_private_bytes((td / "temp-private").read_bytes())
    host = (td / "local-addr").read_text().strip()
    require(re.fullmatch(r"127[.]0[.]0[.]1:[0-9]+", host), "Expected loopback listener")
    url = "http://" + host
    if action == "unpaired":
        try:
            await asyncio.wait_for(invoke(url, Ed25519PrivateKey.generate(), "phone_display"), 15)
        except ControllerError as exc:
            require("401" in str(exc), "Expected failed signature verification")
            print("Unpaired controller denied, HTTP 401")
            return
        raise RuntimeError("Unexpected response to unpaired controller")
    tool = "phone_settings" if action in ("settings", "background-settings") else "phone_display"
    result = await asyncio.wait_for(invoke(url, key, tool), 20)
    if action == "settings":
        require(not result["isError"] and result["structuredContent"]["exit_code"] == 0,
                "Could not open Settings in the simulated foreground activity")
        return
    if action in ("approve", "display"):
        require(not result["isError"], "Approval failed")
        size = result["structuredContent"]["stdout"]
        require(re.fullmatch(r"[0-9]+x[0-9]+", size), "Expected dimensions")
        print("MCP returned simulated screen dimensions", size)
        return
    expected = {"background-settings": ("前台",), "locked": ("解锁",),
                "reject": ("已在手机拒绝",), "notify": ("已在通知栏拒绝",),
                "offline": ("网络中断", "phone connection interrupted")}
    require(result["isError"] and any(v in result["content"][0]["text"] for v in expected[action]),
            "Unexpected response for " + action)
    print("MCP refusal confirmed:", action)


def classpath(td, folder):
    jars = sorted(f for f in folder.glob("*.jar") if "-instrumented-" not in f.name)
    for aar in sorted(folder.glob("*.aar")):
        jar = td / (aar.stem + ".jar")
        with ZipFile(aar) as lib:
            jar.write_bytes(lib.read("classes.jar"))
        jars.append(jar)
    require(jars, "No JVM dependencies found")
    return os.pathsep.join(map(str, jars))


def run(args):
    require(sys.platform.startswith("linux") and os.getuid() != 0, "Use Linux as a normal user")
    require(args.qemu and args.java and shutil.which("sh"), "Missing QEMU, JDK or sh")
    require((args.sysroot / "system/bin/linker64").is_file(), "Missing test linker in QEMU sysroot")
    manifest = args.repo / "apk/AndroidManifest.xml"
    sources = sorted((args.repo / "apk/src/cn/local/phoneassist").glob("*.java"))
    require(manifest.is_file() and sources and (args.repo / "controller/phone.py").is_file(),
            "Expected the phone-assist repository root")
    os.umask(0o077)
    with tempfile.TemporaryDirectory(dir=args.work_dir, prefix="phone-flow-") as tmp:
        td = Path(tmp).resolve()
        env = dict(PATH=os.environ["PATH"], LANG="C.UTF-8", HOME=str(td), TMPDIR=str(td),
                   FLOW_DIR=str(td), FLOW_CTL=str(Path(__file__).resolve()),
                   FLOW_PYTHON=sys.executable, FLOW_REPO=str(args.repo),
                   NO_PROXY="127.0.0.1", no_proxy="127.0.0.1")
        fixture(td, args)
        cp = classpath(td, args.jars)
        out = td / "classes"
        cfg = out / "com/android/tools/test_config.properties"
        cfg.parent.mkdir(parents=True)
        cfg.write_text("android_custom_package=cn.local.phoneassist\n"
                       f"android_merged_manifest={manifest.as_uri()}\n"
                       f"android_resource_apk={args.apk.as_uri()}\n")
        jvm = [args.java, "-XX:-UsePerfData", f"-Duser.home={td}", f"-Djava.io.tmpdir={td}"]
        subprocess.run(jvm + ["-m", "jdk.compiler/com.sun.tools.javac.Main", "-proc:none",
                              "-encoding", "UTF-8", "-source", "8", "-target", "8", "-Xlint:-options",
                              "-cp", cp, "-d", out, *sources, args.r_java,
                              HERE / "LoopbackRunner.java", HERE / "RealFlowTest.java"],
                       env=env, cwd=td, check=True, timeout=90)
        result = subprocess.run(jvm + ["-Djava.awt.headless=true", "-Drobolectric.offline=true",
                                        f"-Drobolectric.dependency.dir={args.android_jars}",
                                        "-cp", str(out) + os.pathsep + cp, "LoopbackRunner", TEST],
                                env=env, cwd=td, timeout=120)
        return result.returncode


def main():
    if len(sys.argv) == 3 and sys.argv[1] == "--fixture-client":
        asyncio.run(controller(sys.argv[2]))
        return 0
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--repo", type=Path, default=Path.cwd(), help="repository root, defaults to cwd")
    p.add_argument("--work-dir", type=Path, help="writable executable scratch directory")
    for name in ("apk", "r-java", "jars", "android-jars", "sysroot"):
        p.add_argument("--" + name, type=Path, required=True)
    p.add_argument("--java", default=shutil.which("java"))
    p.add_argument("--qemu", default=shutil.which("qemu-aarch64") or shutil.which("qemu-aarch64-static"))
    args = p.parse_args()
    for name, value in vars(args).items():
        if isinstance(value, Path):
            setattr(args, name, value.resolve(strict=True))
    for name in ("qemu", "java"):
        if getattr(args, name):
            exe = shutil.which(getattr(args, name))
            setattr(args, name, os.path.abspath(exe) if exe else None)
    return run(args)


if __name__ == "__main__":
    raise SystemExit(main())
