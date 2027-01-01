#!/usr/bin/env bash
# Build the ARM64 APK. A private, user-controlled release key is required.
set -euo pipefail
umask 077
cd "$(dirname "$0")/.."
: "${ANDROID_JAR:?Path to Android API 35 android.jar}"
: "${BUILD_TOOLS:?Path to Android build-tools 35.0.0}"
: "${ASSIST_KEYSTORE:?Path to private release keystore}"
: "${ASSIST_PASSWORD_FILE:?Path to file holding keystore password}"
tunnel=${TUNNEL_DIR:-"$PWD/dist/android-tunnel"}
out=${APK_OUTPUT:-"$PWD/dist/PhoneAssist-1.3.0-arm64.apk"}
export PATH="$BUILD_TOOLS:$PATH"
mkdir -p dist
sumfile="$PWD/apk/tunnel/SHA256SUMS"
(cd "$tunnel"; sha256sum -c "$sumfile")
work=$(mktemp -d "$PWD/dist/_makeapk-XXXXXXXX")
mkdir -p "$work"/{gen,classes,dex,assets,lib/arm64-v8a,bridge}
cp assist_auth.go apk/native.go "$work/bridge/"
go mod verify
go build -mod=readonly -trimpath -buildvcs=false -o "$work/hostbridge" "$work/bridge/"*.go
python3 -B apk/tests/bridge.py "$work/hostbridge"
CGO_ENABLED=0 GOOS=android GOARCH=arm64 go build -mod=readonly -trimpath -buildvcs=false \
    -ldflags='-s -w -buildid=' -o "$work/lib/arm64-v8a/libassist.so" "$work/bridge/"*.go
cp "$tunnel/arm64-v8a/libcloudflared.so" "$work/lib/arm64-v8a/libtunnel.so"
cp "$tunnel/CLOUDFLARED_NOTICES.txt" THIRD_PARTY_NOTICES.txt "$work/assets/"
if [[ -n "${ASSIST_PUBLIC_KEY:-}" ]]; then
    [[ "$ASSIST_PUBLIC_KEY" =~ ^[0-9a-f]{64}$ && ! "$ASSIST_PUBLIC_KEY" =~ ^0+$ ]]
    printf '%s\n' "$ASSIST_PUBLIC_KEY" > "$work/assets/controller.pub"
fi
aapt2 compile --dir apk/res -o "$work/res.zip"
aapt2 link -o "$work/base.apk" -I "$ANDROID_JAR" --manifest apk/AndroidManifest.xml \
    --java "$work/gen" "$work/res.zip"
javac -encoding UTF-8 -Xlint:-options -source 8 -target 8 -cp "$ANDROID_JAR" \
    -d "$work/classes" apk/src/cn/local/phoneassist/*.java "$work/gen/cn/local/phoneassist/R.java"
jar cf "$work/classes.jar" -C "$work/classes" .
d8 --release --min-api 29 --lib "$ANDROID_JAR" --output "$work/dex" "$work/classes.jar"
(cd "$work"; cp dex/classes.dex .; zip -q -X base.apk classes.dex lib/arm64-v8a/*.so assets/*)
zipalign -p -f 4 "$work/base.apk" "$work/aligned.apk"
apksigner sign --ks "$ASSIST_KEYSTORE" --ks-key-alias phone-assist --ks-pass "file:$ASSIST_PASSWORD_FILE" \
    --v1-signing-enabled false --v2-signing-enabled true --v3-signing-enabled true \
    --v4-signing-enabled false --out "$work/release.apk" "$work/aligned.apk"
apksigner verify --verbose --print-certs "$work/release.apk"
zipalign -c -p 4 "$work/release.apk"
unzip -tq "$work/release.apk"
cp "$work/release.apk" "$out"
sha256sum "$out"
echo "Build files: $work"
