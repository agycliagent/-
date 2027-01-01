# 1.0.1 验证记录

开发环境为 Linux x86_64、Go 1.26.12、官方 MCP Go SDK v1.9.1 和 Python MCP SDK 1.29.0。手机交付目标为 Android ARM64。所有自动化测试均使用隔离数据，没有连接用户的手机。

| 检查 | 实际结果 | 验证边界 |
|---|---|---|
| `go mod verify`、`go vet ./...`、`go test -race ./...` | 通过 | 参数、工具可见性、进程组超时、环境清理、并发拒绝、授权提示、连接变化、取消。系统解释器由 Linux sh 代替，su 使用模拟程序 |
| `sh tests/installer.sh` | 通过 | 临时目录中验证首次安装、按需安装 adb、重复安装、升级、回退、损坏和自检失败。使用模拟安卓属性、包管理器及测试负载 |
| `sh scripts/release.sh` | 通过 | 生成使用 /system/bin/linker64 的 AArch64 PIE，核对 SHA-256，解压后的二进制与构建文件逐字节一致 |
| ARM64 文件启动 | 通过 | 从安装包解出的程序在 QEMU user 10.0.13 与 ARM64 musl 加载器上返回 1.0.1。只模拟 CPU 和用户空间，未运行 Android 系统镜像 |
| `tests/adb_integration.py` 与 `tests/http_integration.py` | Linux 和 ARM64 交付文件都通过 | 使用官方 Python MCP 客户端、模拟 adb、真实管道和本地 HTTP 端口。覆盖中文及引号、返回码、截断、超时恢复、多设备、断线、令牌、终端允许和拒绝、等待期间换机及 Ctrl+C |
| `tests/adb_peer.py` | 通过 | ARM64 交付程序调用 Linux 版 Google adb 37.0.3 和隔离的 adb server。回环测试端只对固定自检命令返回模拟 UID 和版本号。未验证 USB 或 Wi-Fi 配对 |
| Codex CLI 注册 | 通过 | 临时 CODEX_HOME 中分别添加并读取 stdio 和 HTTP 配置。没有改动用户实际客户端 |

## 1.0.1 的 Termux 兼容性回归

在部分 Termux 中，系统链接器启动程序时会在原始程序名后添加可执行文件的绝对路径。1.0.0 在安装自检时将该路径识别为未知子命令。1.0.1 识别这一个额外参数，同时保留普通启动、未知子命令报错和原有权限检查。启动 Termux 自带的 ADB 时也更新其程序路径标记，避免 ADB 使用 MCP 的路径启动自己的服务。

在 QEMU 中传入重复的安装临时路径，旧版复现了未知子命令。新版从同样的参数中解析出 `doctor --mode local`，在隔离的模拟系统目录中运行自检，取得退出码 0。再用命令名加绝对路径的参数组合启动 `http --mode both`，实际调用 `tools/list` 看到了 `android_shell`、`adb_devices` 和 `adb_shell`。Android 的系统 shell 和属性由测试程序模拟，尚未在真机上运行 1.0.1。

实现依据为 [Termux 的参数处理](https://github.com/termux-play-store/termux-exec/blob/main/src/termux-exec.c#L403-L424)、[Go 运行时的适配](https://github.com/termux-play-store/termux-packages/blob/main/packages/golang/src-runtime-runtime1.go.patch) 和 [Termux 的 ADB 启动路径处理](https://github.com/termux/termux-packages/blob/master/packages/android-tools/termux-exec.patch)。

## 手机上还需要验证

1. 在普通 Termux 执行安装命令。安装器会在替换文件前运行 `doctor --mode local`，确认本机 UID 和 Android 版本。Termux 应用 UID 通常不同于 adb shell 的 UID。
2. 使用本机或 USB 转发后的 MCP 客户端发起 `android_shell` 的 `id` 请求。先拒绝一次，再发起新请求并确认，检查客户端收到的执行结果。
3. 使用无线 ADB 时在手机上配对连接，确认 `android-shell-mcp doctor --mode adb` 成功，再让客户端调用 `adb_shell` 执行 `id`。未经配对的首次连接不能自动完成。
4. 只有需要 root 时才启用 `--su`。在手机上核对 Magisk 授权并仅用 `id` 验证。授权由手机的 Magisk 管理，服务不替用户授权。

手机厂商的后台限制、存储访问、SELinux、Magisk 配置和 Android 系统命令行为尚未在用户设备上验证。请勿把模拟返回的 UID 或版本当作手机验收结果。
