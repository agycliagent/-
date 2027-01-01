#!/bin/sh
# Exercise the real installer against a throwaway bin directory and test payload.
set -eu
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
export PREFIX=$tmp/prefix HOME=$tmp/home PATH="$tmp:$tmp/prefix/bin:/usr/bin:/bin"
mkdir -p "$PREFIX/bin" "$HOME"
printf '#!/bin/sh\necho aarch64\n' > "$tmp/uname"
printf '#!/bin/sh\necho 10001\n' > "$tmp/id"
printf '#!/bin/sh\ncase "$1" in *abilist64) echo arm64-v8a;; *) echo 33;; esac\n' > "$tmp/getprop"
printf '#!/bin/sh\n[ "$*" = "install -y android-tools" ] || exit 2\ntouch "$PREFIX/bin/adb"\nchmod 700 "$PREFIX/bin/adb"\necho called >> "$PREFIX/pkg-calls"\n' > "$tmp/pkg"
chmod +x "$tmp/uname" "$tmp/id" "$tmp/getprop" "$tmp/pkg"
build_fixture() {
  printf '#!/bin/sh\n# %s\n[ "$*" = "doctor --mode local" ] || exit 2\nexit %s\n' "$1" "$2" > "$tmp/mock"
  hash=$(sha256sum "$tmp/mock")
  sed "s/@SHA256@/${hash%% *}/" install.sh > "$tmp/offline.sh"
  gzip -c "$tmp/mock" | base64 >> "$tmp/offline.sh"
}
target="$PREFIX/bin/android-shell-mcp"
build_fixture old 0
sh "$tmp/offline.sh"
cmp "$target" "$tmp/mock"
[ ! -e "$PREFIX/pkg-calls" ]
cp "$target" "$tmp/old"
build_fixture new 0
sh "$tmp/offline.sh" --with-adb
sh "$tmp/offline.sh" --with-adb
[ "$(wc -l < "$PREFIX/pkg-calls")" = 1 ]
cmp "$target" "$tmp/mock"
cmp "$target.previous" "$tmp/old"
cp "$target" "$tmp/good"
build_fixture broken 1
if sh "$tmp/offline.sh"; then exit 1; fi
cmp "$target" "$tmp/good"
sed '/^__ANDROID_MCP_PAYLOAD__$/q' "$tmp/offline.sh" > "$tmp/bad.sh"
if sh "$tmp/bad.sh"; then exit 1; fi
cmp "$target" "$tmp/good"
mv -f "$target.previous" "$target"
cmp "$target" "$tmp/old"
echo 'PASS: install, optional adb, upgrade, reinstall, rollback, failed self-test and corrupt payload'
