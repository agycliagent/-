"""Collect notices for the packages listed by go list -deps for both Android ABIs."""
import sys
from pathlib import Path

licenses = {}
checked = set()
for listing in sys.argv[3:]:
    for row in Path(listing).read_text().splitlines():
        folder, name, version, root = row.split("|")
        folder, root = Path(folder), Path(sys.argv[2] if name == "Go" else root)
        module = (name, version or "2026.12.2")
        entries = licenses.setdefault(module, {})
        while folder not in checked:
            checked.add(folder)
            folder.relative_to(root)
            for item in sorted(folder.iterdir()):
                if (item.is_file() and item.name.upper().startswith(
                        ("LICENSE", "LICENCE", "NOTICE", "COPYING", "COPYRIGHT", "PATENTS"))):
                    entries[item.relative_to(root).as_posix()] = item
            if folder == root:
                break
            folder = folder.parent
        if not entries:
            raise SystemExit(f"No notices found for {module}")

print("""Android cloudflared 2026.12.2
https://github.com/cloudflare/cloudflared/releases/tag/2026.12.2
Copyright Cloudflare, Inc. and contributors. Apache License 2.0.

The Android APK build adds a system DNS adapter for SRV/TXT records,
retries edge discovery through the platform resolver, and disables the
default tunnel crash-reporting endpoint. The adapter uses Apache 2.0.
These are local modifications to the published source archive.

Cloudflare Quick Tunnels are subject to the Cloudflare Online Services Terms.
https://www.cloudflare.com/website-terms/
https://www.cloudflare.com/privacypolicy/
""")
for module in sorted(licenses, key=lambda x: (x[0] != "github.com/cloudflare/cloudflared", x)):
    print("\n" + "=" * 78)
    print(" ".join(module))
    for path, source in sorted(licenses[module].items()):
        print("\n" + path + "\n")
        print(source.read_text(encoding="utf-8"))
print("\n" + "=" * 78)
print("Android NDK r30 runtime notices\n")
print((Path(sys.argv[1]) / "NOTICE").read_text(encoding="utf-8"))
