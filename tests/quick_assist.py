"""Dry-run cloudflared flags and lifecycle with a local stub. No outside connection."""
import asyncio
import os
from pathlib import Path
import re
import sys
import tempfile
import pexpect

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from controller.phone import ALLOWED, invoke, load_key

STUB = r"""
import os, signal, sys
from pathlib import Path
args=sys.argv[1:]
assert args[0]=='tunnel' and '--no-autoupdate' in args
assert not os.environ.get('TUNNEL_TOKEN')
assert not os.environ.get('TUNNEL_ORIGIN_CERT')
assert Path(args[args.index('--config')+1]).read_text()=='{}\n'
origin=args[args.index('--url')+1]
host=args[args.index('--http-host-header')+1]
assert origin=='http://'+host and host.startswith('127.0.0.1:')
assert args[args.index('--metrics')+1]=='127.0.0.1:0'
Path(os.environ['HOME'],'test.pid').write_text(str(os.getpid()))
print('INF | https://local-simulation.trycloudflare.com |',file=sys.stderr)
print('INF Registered tunnel connection',file=sys.stderr)
signal.pause()
"""


async def main(binary, root):
    key=load_key(root / 'test.key', True)
    pub=key.public_key().public_bytes_raw().hex()
    stub=root/'cloudflared'
    stub.write_text(f'#!{sys.executable}\n'+STUB)
    stub.chmod(0o700)
    env={'HOME':str(root),'PATH':str(root),'TMPDIR':str(root),
         'TUNNEL_TOKEN':'ignored','TUNNEL_ORIGIN_CERT':'ignored'}
    mode='both' if '--android' in sys.argv else 'adb'
    proc=pexpect.spawn(str(binary),['assist','--mode',mode,'--quick-tunnel','--controller-key',pub],
                       env=env,encoding='utf-8',timeout=8)
    try:
        proc.expect(r'受限协助  (127\.0\.0\.1:[0-9]+)')
        target='http://'+proc.match.group(1)
        proc.expect(r'协助地址 https://local-simulation\.trycloudflare\.com/mcp')
        proc.expect('临时隧道已连通')
        info=await invoke(target,key)
        assert set(info['tools'])==ALLOWED
        proc.sendcontrol('c')
        proc.expect(pexpect.EOF)
        assert not list(root.glob('phone-quick-*.yml'))
        try:
            os.kill(int((root/'test.pid').read_text()),0)
        except ProcessLookupError:
            pass
        else:
            raise AssertionError('forwarding process still running')
        print('PASS: isolated tunnel config, URL, signed tools/list and child shutdown (stub only)')
    finally:
        proc.close(force=True)


if __name__=='__main__':
    with tempfile.TemporaryDirectory() as root:
        asyncio.run(main(Path(sys.argv[1]).resolve(strict=True),Path(root)))
