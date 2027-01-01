#!/system/bin/sh
# Run with sh. The release builder appends a checksum and compressed executable.
set -eu
umask 077
fail() { printf '%s\n' "$*" >&2; exit 1; }
[ "$(id -u)" != 0 ] || fail '请退出 su，在普通 Termux 窗口运行安装。'
[ "$(uname -m)" = aarch64 ] || fail '此安装包需要 64 位 ARM 安卓系统（aarch64）。'
android_property() (
  unset LD_LIBRARY_PATH LD_PRELOAD
  if [ -x /system/bin/getprop ]; then /system/bin/getprop "$1"; else getprop "$1"; fi
)
[ -n "$(android_property ro.build.version.sdk 2>/dev/null)" ] || fail '无法识别 Android，请在手机终端中安装。'
case "$(android_property ro.product.cpu.abilist64)" in
  *arm64-v8a*) ;;
  *) fail '当前 Android 用户空间不支持 arm64-v8a。' ;;
esac
case "${1:-}" in
  --with-adb) with_adb=yes ;;
  '') with_adb=no ;;
  *) fail '用法：sh android-shell-mcp.sh [--with-adb]' ;;
esac
[ "$#" -le 1 ] || fail '安装参数过多。'
for util in mkdir mktemp sed base64 gzip sha256sum chmod cp mv rm; do
  command -v "$util" >/dev/null 2>&1 || fail "终端缺少 $util。建议使用最新版 Termux。"
done
if [ -n "${PREFIX:-}" ] && [ -d "$PREFIX/bin" ] && [ -w "$PREFIX/bin" ]; then
  bindir=$PREFIX/bin
else
  bindir=${HOME:?请用普通终端启动}/.local/bin
fi
case "$bindir" in
  /sdcard/*|/storage/*|/mnt/*) fail '不能安装到共享存储，请用 Termux 应用私有目录。' ;;
  /*) ;;
  *) fail '安装目录必须是绝对路径。' ;;
esac
mkdir -p "$bindir"
target=$bindir/android-shell-mcp
[ ! -L "$target" ] && [ ! -d "$target" ] || fail "目标位置为目录或符号链接，已停止：$target"
stage=$(mktemp -d "$bindir/.android-shell-mcp.XXXXXX") || fail '无法创建安装临时目录。'
cleanup() {
  rm -f "$stage/new" "$stage/backup"
  rmdir "$stage" 2>/dev/null || :
}
trap cleanup EXIT
trap 'exit 1' HUP INT TERM
expected='@SHA256@'
[ "${#expected}" -eq 64 ] || fail '这是源码模板，请运行 scripts/release.sh 构建，或下载发行包 android-shell-mcp.sh。'
sed '1,/^__ANDROID_MCP_PAYLOAD__$/d' "$0" | base64 -d | gzip -dc > "$stage/new" || fail '安装包不完整，解压失败。'
digest=$(sha256sum "$stage/new")
[ "${digest%% *}" = "$expected" ] || fail 'SHA-256 校验失败，未替换原版本。'
chmod 700 "$stage/new"
"$stage/new" doctor --mode local || fail '本机自检失败，未替换原版本。若系统禁止执行，请使用官方 Termux。'
if [ "$with_adb" = yes ] && ! command -v adb >/dev/null 2>&1; then
  command -v pkg >/dev/null 2>&1 || fail '当前终端没有 pkg，请使用 Termux 或省略 --with-adb。'
  pkg install -y android-tools
  command -v adb >/dev/null 2>&1 || fail 'android-tools 没有提供可用的 adb。'
fi
if [ -f "$target" ]; then
  old=$(sha256sum "$target")
  if [ "${old%% *}" != "$expected" ]; then
    [ ! -L "$target.previous" ] && [ ! -d "$target.previous" ] || fail '备份位置异常，已停止。'
    cp -p "$target" "$stage/backup"
    copy=$(sha256sum "$stage/backup")
    [ "${old%% *}" = "${copy%% *}" ] || fail '旧版本备份未通过校验。'
    mv -f "$stage/backup" "$target.previous"
    printf '上个版本已备份，回退命令：mv -f "%s.previous" "%s"\n' "$target" "$target"
  fi
fi
mv -f "$stage/new" "$target"
printf '安装完成：%s\n前台启动：%s http\n' "$target" "$target"
if [ "$with_adb" = yes ]; then
  printf 'ADB 首次使用还需要配对。配对连接后执行：%s doctor --mode both\n' "$target"
fi
exit 0
__ANDROID_MCP_PAYLOAD__
