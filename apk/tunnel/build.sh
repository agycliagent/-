#!/usr/bin/env bash
# Linux x86-64. Builds Android executables only. Does not start cloudflared.
set -euo pipefail
umask 022
here=$(cd "$(dirname "$0")" && pwd)
out=${1:-"$here"}
cache=${CLOUDFLARED_BUILD_CACHE:-"${XDG_CACHE_HOME:-$HOME/.cache}/cloudflared-android-2026.12.2"}
mkdir -p "$out" "$cache"
out=$(cd "$out" && pwd)
cache=$(cd "$cache" && pwd)
cd "$cache"
mkdir -p home tmp
export TMPDIR="$cache/tmp" HOME="$cache/home" GOENV=off GOTOOLCHAIN=local
export GOPATH="$cache/gopath" GOCACHE="$cache/gocache" GOMAXPROCS=4 GOFLAGS=-mod=readonly GOWORK=off
fetch() {
    local url=$1 artifact=$2 digest=$3
    if [[ ! -f "$artifact" ]]; then
        curl --proto '=https' --proto-redir '=https' --retry 3 -fLsS "$url" -o "$artifact.part"
        printf '%s  %s\n' "$digest" "$artifact.part" | sha256sum -c -
        mv "$artifact.part" "$artifact"
    fi
    printf '%s  %s\n' "$digest" "$artifact" | sha256sum -c -
}

# Digests match Go's download catalog, the official Android NDK r30 archive,
# and Termux packages/cloudflared/build.sh for the Cloudflare release.
fetch https://dl.google.com/go/go1.27.5.linux-amd64.tar.gz go.tar.gz \
    174b28eaedab04ef98bf14ee72d24122d14f66fcde618c76028b61d9f88fff91
fetch https://dl.google.com/android/repository/android-ndk-r30-linux.zip ndk.zip \
    753611f410d002cfcd3f3dc2ef49aad532089d3180b436c060a90bf0fcb64df2
fetch https://codeload.github.com/cloudflare/cloudflared/tar.gz/refs/tags/2026.12.2 cloudflared-2026.12.2.tar.gz \
    e3d378cd68010c3f911b9ca33b3b3ea434de21ad5b0863ed5ceecaa311247a4a

ndk="$cache/android-ndk-r30"
ndk_bin="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
if [[ ! -x go/bin/go ]]; then tar -xzf go.tar.gz; fi
if [[ ! -f "$ndk/source.properties" || ! -x "$ndk_bin/clang" ]]; then
    unzip -qo ndk.zip 'android-ndk-r30/toolchains/llvm/prebuilt/linux-x86_64/*' \
        'android-ndk-r30/NOTICE*' 'android-ndk-r30/source.properties'
fi
export GOROOT="$cache/go" PATH="$cache/go/bin:$PATH"
go version
work=$(mktemp -d "$cache/source.XXXXXX")
tar -xzf cloudflared-2026.12.2.tar.gz -C "$work"
cd "$work/cloudflared-2026.12.2"

cp "$here/resolver_android.go" cmd/cloudflared/
# Android-specific changes. Preserve device DNS policy and avoid sending
# the app's Quick Tunnel crash data to a third-party reporting service.
sed -i 's/^var fallbackLookupSRV = lookupSRVWithDOT$/\/\/ Android APK change: retry only through the system resolver.\nvar fallbackLookupSRV = netLookupSRV/' edgediscovery/allregions/discovery.go
sed -i 's/^\([[:space:]]*\)Dsn: *sentryDSN,$/\1Dsn:     "", \/\/ Android APK change: no third-party crash reporter./' cmd/cloudflared/tunnel/cmd.go
grep -Fq 'var fallbackLookupSRV = netLookupSRV' edgediscovery/allregions/discovery.go
grep -Fq 'Android APK change' cmd/cloudflared/tunnel/cmd.go
go mod download
go mod verify
export GOOS=android CGO_ENABLED=1
for cfg in arm64:aarch64:arm64-v8a amd64:x86_64:x86_64; do
    export GOARCH=${cfg%%:*}
    target=${cfg#*:}
    abi=${cfg##*:}
    export CC="$ndk_bin/${target%%:*}-linux-android29-clang"
    mkdir -p "$out/$abi"
    binary="$out/$abi/libcloudflared.so"
    # Build metadata uses the upstream release date for repeatability.
    go build -mod=readonly -trimpath -buildvcs=false -buildmode=pie \
        -ldflags='-s -w -buildid= -X main.Version=2026.12.2 -X main.BuildType=android-app -X main.BuildTime=2026-12-17 -extldflags=-Wl,-z,max-page-size=16384' \
        -o "$binary" ./cmd/cloudflared
    go list -mod=readonly -buildvcs=false -deps \
        -f '{{.Dir}}|{{with .Module}}{{.Path}}|{{.Version}}|{{.Dir}}{{else}}Go|go1.27.5|{{.Root}}{{end}}' \
        ./cmd/cloudflared > "$work/packages-$GOARCH"
    readelf -lW "$binary" > "$work/$abi.elf"
    grep -Fq 'Requesting program interpreter: /system/bin/linker64' "$work/$abi.elf"
    readelf -d "$binary" | grep NEEDED
    if grep -aFq -e '/data/data/com.termux' -e '1.1.1.1:853' "$binary"; then
        echo "Unexpected resolver or app path" >&2
        exit 1
    fi
done
python3 "$here/collect_notices.py" "$ndk" "$GOROOT" "$work/packages-arm64" "$work/packages-amd64" > "$out/CLOUDFLARED_NOTICES.txt"
cd "$out"
sha256sum arm64-v8a/libcloudflared.so x86_64/libcloudflared.so CLOUDFLARED_NOTICES.txt > SHA256SUMS
sha256sum -c SHA256SUMS
