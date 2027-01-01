"""Smoke-test the real adb client against an isolated loopback-only fixture.

The peer accepts only the doctor's exact read-only probe. It never runs commands.
Usage: python3 tests/adb_peer.py ./android-shell-mcp
"""
import os
import socket
import socketserver
import struct
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

PROBE = b":id && getprop ro.build.version.release\x00"


class Peer(socketserver.StreamRequestHandler):
    def send(self, kind, x, y, body=b""):
        typ = int.from_bytes(kind, "little")
        header = struct.pack("<6I", typ, x, y, len(body), sum(body) & 0xffffffff, typ ^ 0xffffffff)
        self.wfile.write(header + body)
        self.wfile.flush()

    def handle(self):
        while True:
            packet = self.rfile.read(24)
            if not packet:
                return
            kind, x, y, n, _, _ = struct.unpack("<4s5I", packet)
            if n > 1 << 20:
                return
            body = self.rfile.read(n)
            if kind == b"CNXN":
                self.send(b"CNXN", 0x01000001, 4096,
                          b"device::ro.product.name=fixture;ro.product.model=fixture;"
                          b"ro.product.device=test;features=shell_v2;\x00")
            elif kind == b"OPEN":
                if body.startswith(b"shell,v2,") and body.endswith(PROBE):
                    self.send(b"OKAY", 1, x)
                    answer = b"uid=2000(shell) [mock Android peer]\n13\n"
                    data = struct.pack("<BI", 1, len(answer)) + answer + struct.pack("<BIB", 3, 1, 0)
                    self.send(b"WRTE", 1, x, data)
                else:
                    self.send(b"CLSE", 0, x)
            elif kind == b"OKAY":
                self.send(b"CLSE", 1, x)
            elif kind == b"WRTE":
                self.send(b"OKAY", 1, x)


def smoke(binary, home):
    with socket.socket() as allocator:
        allocator.bind(("127.0.0.1", 0))
        port = allocator.getsockname()[1]
    env = {"PATH": os.environ["PATH"], "HOME": home, "ANDROID_USER_HOME": home,
           "ADB_SERVER_SOCKET": f"tcp:{port}", "ADB_MDNS_AUTO_CONNECT": "0"}

    def run(*args):
        return subprocess.run(args, env=env, timeout=15, check=True, stdout=subprocess.PIPE, text=True)

    with socketserver.ThreadingTCPServer(("127.0.0.1", 0), Peer) as server:
        server.daemon_threads = True
        threading.Thread(target=server.serve_forever, daemon=True).start()
        target = "127.0.0.1:" + str(server.server_address[1])
        # Own this exact process. Never kill a pre-existing server.
        daemon = subprocess.Popen(["adb", "-L", f"tcp:{port}", "server", "nodaemon"],
                                  env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            for _ in range(100):
                if daemon.poll() is not None:
                    raise RuntimeError("test adb server exited")
                try:
                    with socket.create_connection(("127.0.0.1", port), timeout=0.2):
                        break
                except OSError:
                    time.sleep(0.05)
            else:
                raise RuntimeError("test adb server unavailable")
            run("adb", "connect", target)
            run("adb", "-s", target, "wait-for-device")
            result = run(binary, "doctor", "--mode", "adb", "--serial", target)
            if "[mock Android peer]" not in result.stdout:
                raise AssertionError("Missing fixture output")
            print(result.stdout)
            print("PASS: real adb, loopback fixture, shell v2 output and exit status")
        finally:
            daemon.terminate()
            try:
                daemon.wait(3)
            except subprocess.TimeoutExpired:
                daemon.kill()
                daemon.wait()
            server.shutdown()


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="adb-loopback-") as home:
        smoke(str(Path(sys.argv[1]).resolve(strict=True)), home)
