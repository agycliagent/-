#!/bin/sh
# Build the offline installer from the repository root, using Linux and Go >=1.25.
set -eu
cd "$(dirname "$0")/.."
out=dist
mkdir -p "$out"
go mod verify
CGO_ENABLED=0 GOOS=android GOARCH=arm64 go build -mod=readonly -trimpath -buildvcs=false -ldflags='-s -w -buildid=' -o "$out/android-shell-mcp-arm64" .
sha=$(sha256sum "$out/android-shell-mcp-arm64")
sed "s/@SHA256@/${sha%% *}/" install.sh > "$out/android-shell-mcp.sh"
gzip -n -9 -c "$out/android-shell-mcp-arm64" > "$out/payload.gz"
base64 "$out/payload.gz" >> "$out/android-shell-mcp.sh"
(cd "$out" && sha256sum android-shell-mcp-arm64 android-shell-mcp.sh > SHA256SUMS && sha256sum -c SHA256SUMS)
