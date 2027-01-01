# Android Shell MCP

在自己的 Android 13 手机上运行 MCP，通过系统自带的 `/system/bin/sh`、已经配对的 ADB 或手动开启的 Magisk 执行命令。预编译安装包适用于 **64 位 ARM 安卓和 Termux**。原生模式不用开启开发者选项、无线调试或 root。手机端运行时无需 Node.js、Python 或 Go。

## Android 独立应用

[手机协助 APK 1.4.0 下载与使用说明](./apk/README.md)。适用于 ARM64 安卓手机，无需 Termux 或无线调试。点「开始协助并复制地址」→「确定」即可授权本次会话，停止后失效。也可选「逐次确认」。按键及分屏手势需要另行开启并在手机上授权 Magisk。仓库通用版需先配对控制端公钥。下文介绍的是独立维护的终端版。

## Termux 一条命令安装并启动

在普通 Termux 终端粘贴下方整行。无需提前下载、共享存储权限或 su。当前版本为 **1.1.1**。如果以前看到临时路径被当作“未知子命令”，请使用本页的新命令直接重装。

```sh
(v=56b82cc5b98186fe24d78ca3d051b1f1fe2fb504; f=$(mktemp) && trap 'rm -f "$f"' EXIT && (curl -fL --connect-timeout 8 "https://raw.githubusercontent.com/agycliagent/-/$v/android-shell-mcp.sh" -o "$f" || curl -fL --retry 2 "https://cdn.jsdelivr.net/gh/agycliagent/-@$v/android-shell-mcp.sh" -o "$f") && echo "28393462c30c3481adfc941ed78e716945ce33ddf36edab73e3d675b2ab4fc64  $f" | sha256sum -c - && sh "$f" --with-adb) && android-shell-mcp http --mode both
```

安装命令先从 GitHub 下载固定版本，连接失败时改从 jsDelivr 下载。只有完整脚本的 SHA-256 匹配才会运行。安装器自检通过后按需安装 android-tools 并启动本机服务。看到 `http://127.0.0.1:8765/mcp` 后保持终端开启，令牌只填到可信客户端。首次使用无线 ADB 仍需在手机设置里配对。按 Ctrl+C 停止，之后用 `android-shell-mcp http --mode both` 重新启动。

## 临时远程协助（可选）

使用专用的签名 MCP 客户端和受限的 `assist` 服务。不要把本机通用 shell 服务、ADB 端口或本机令牌转发到公网。手机和控制端需能访问 [Cloudflare Quick Tunnels](https://developers.cloudflare.com/cloudflare-one/connections/connect-networks/do-more-with-tunnels/trycloudflare/)。这是临时的第三方中转，客户端到 Cloudflare 使用 HTTPS，Cloudflare 到手机使用加密隧道。Cloudflare 终止 TLS，能看到转发的内容。手机上的 cloudflared 只向随机回环端口转发 HTTP。请勿处理密码、验证码、支付或其他敏感内容。

**控制端准备。** 在可信控制端的 Python 虚拟环境中，从仓库根目录运行以下命令。首次创建密钥时加 `--new-key`，以后省略。命令只输出公钥。妥善保管控制端私钥文件，切勿发给手机或提交到仓库。

```sh
python3 -m pip install -r controller/requirements.txt
python3 controller/phone.py --new-key --key "$HOME/.phone-client/controller.key"
```

**手机启动。** 安装本版后按 Ctrl+C 关闭原有服务，将以下命令中的 `PUBLIC_KEY` 替换为已核对的 64 位十六进制公钥。只接受你信任的控制端提供的公钥。首次使用按需安装 Termux 的 cloudflared 软件包。

```sh
(command -v cloudflared >/dev/null || pkg install -y cloudflared) && android-shell-mcp assist --mode both --quick-tunnel --controller-key PUBLIC_KEY
```

**验证。** 等待“临时隧道已连通”，将本次协助地址单独交给控制端。控制端把下面的示例地址换成实际地址，首先检查已注册的工具，再验证终端身份。服务只接受控制端签名的 MCP 请求，签名绑定本次会话和请求正文。1.1.1 客户端先向同一个 `/mcp` 地址发一条不包含工具调用的无签名请求，从 401 响应的 `WWW-Authenticate` 头读取公开随机值和时间，再对后续 MCP 请求签名。这个公开值不授予调用权限。旧版客户端还可以使用 `/session`。

```sh
url='https://example.trycloudflare.com/mcp'
python3 controller/phone.py --key "$HOME/.phone-client/controller.key" --url "$url"
python3 controller/phone.py --key "$HOME/.phone-client/controller.key" --url "$url" phone_identity
```

手机上核对命令 `id`，愿意执行才在 Termux 输入本次显示的六位确认码并回车，其他输入或超过 40 秒即拒绝。确认码无需告诉控制端。控制端收到退出码 0 和手机安装自检一致的 UID 才表示远程验证完成。每次调用工具都需重新确认。

| 远程工具 | 作用 | 前提 |
|---|---|---|
| `phone_identity` | 执行固定命令 `id` | `both` 和 `local` 使用 Termux 身份，`adb` 模式使用已连接的 ADB |
| `phone_display` | 读取屏幕分辨率 | 以下五项要求 `both` 或 `adb` 模式和已连接的本机 ADB |
| `phone_settings` | 打开系统设置首页 | 同上 |
| `phone_key` | 按一次主页、返回或最近任务键 | 同上 |
| `phone_tap` | 在指定坐标点击一次 | 同上 |
| `phone_swipe` | 在指定坐标间滑动一次 | 同上 |

远程协助不提供自由 shell、su、截屏或自动授权。首次使用无线 ADB 请按下文配对，并确认唯一在线设备就是本机。触屏操作以批准时的实际画面为准，建议分屏显示 Termux 和目标应用，留意软键盘和弹窗。无法确认目标时请拒绝。请求超时后先检查实际状态，避免重复操作。

按 Ctrl+C 或等待服务启动满 60 分钟，协助进程和该隧道会停止，已安装的软件和 ADB 配对保留。新会话会生成新地址并作废上次的签名。第三方服务、网络限制或系统结束 Termux 均可能导致中断。请勿公开分享协助地址。

### 对手机上其他应用的影响

服务在 Termux 内运行，只监听本机回环地址，不注册无障碍服务、悬浮窗或系统 VPN。启动协助不会自动打开无线调试、配对设备、调用 su 或操作其他应用。仅验证 `phone_identity` 时无需打开无线调试。

[Android 的安全指南](https://developer.android.com/privacy-and-security/security-tips)说明其他应用可能连接同一设备的本机端口。因此回环地址只限制网络访问范围，仍需要签名和手机确认。启用 ADB 后，点击和滑动会直接影响当前屏幕。已有 root、引导加载程序状态和系统完整性等条件，也可能影响使用 [Google Play Integrity](https://developer.android.com/google/play/integrity/verdicts) 的应用。具体应用是否限制服务取决于该应用的策略。

如需排查兼容性，保持网络、系统设置和应用版本不变，比较关闭协助、启动后空闲、再次关闭的表现。只进行非敏感的正常操作，不提交交易。出现风险提示时停止，记录原文和出现阶段。停止协助不撤销已有 root 或调试设置。

## 手动安装或离线安装

1. 把发行文件 `android-shell-mcp.sh` 保存到手机的 Download 目录，保持文件名不变。请使用可信渠道的安装包。源码中的 `install.sh` 是构建模板。
2. 使用普通用户打开 [Termux](https://github.com/termux/termux-app#installation)。若无法访问下载目录，先执行 `termux-setup-storage`，确认 Android 存储权限。不要先执行 `su`。
3. 在 Termux 运行这一行，安装后启动前台服务。

```sh
sh /sdcard/Download/android-shell-mcp.sh --with-adb && android-shell-mcp http --mode both
```

只用原生 shell 时可完全离线安装并启动。

```sh
sh /sdcard/Download/android-shell-mcp.sh && android-shell-mcp http
```

安装器先检查架构、解压校验，再实际运行 `id` 和 `getprop ro.build.version.release`。看到终端 UID、版本号和安装完成提示，表示本机自检通过。若未安装 adb，`--with-adb` 会调用 Termux 的 `pkg install -y android-tools`，需要联网。此步骤可能重启 Termux 的 ADB 服务。已有 adb 时跳过。安装器不会改系统设置、启动后台常驻服务或写开机脚本。

标准安装位置是 `$PREFIX/bin/android-shell-mcp`。其他终端仅在有普通用户可执行的私有目录、支持调用系统命令且有对应工具时才可用。没有可写的 `$PREFIX/bin` 时尝试 `$HOME/.local/bin`，使用安装完成时打印的绝对路径。如果系统拒绝执行，请改用 Termux。不要关闭 SELinux。

## 连接客户端

### 同一台手机上的 HTTP 客户端

保持手机前台终端开启，选择支持 **Streamable HTTP** 和自定义请求头的可信客户端。

| 配置项 | 值 |
|---|---|
| 地址 | `http://127.0.0.1:8765/mcp` |
| 请求头 | `Authorization` |
| 请求头的值 | `Bearer ` 后接终端显示的临时令牌 |
| 若客户端已有专门的 Bearer token 输入框 | 只填令牌本身 |

调用 `android_shell`，参数填 `{"command":"id && getprop ro.build.version.release"}`。核对终端里显示的工具名和完整命令，输入当次的六位十六进制确认码并回车。其他输入或等待 40 秒会拒绝执行。看到客户端返回 `exit_code: 0`、UID 及 Android 版本才算调用成功。命令内容会在终端以带引号的转义形式显示，避免控制字符改写提示。

按 Ctrl+C 停止服务，重启后令牌更新。如果端口被占用，用 `android-shell-mcp http --mode both --port 8766` 并同步修改客户端端口。HTTP 仅监听手机回环地址，拒绝浏览器 Origin 和 URL 令牌。不会自动创建公网地址。云端 ChatGPT 或云端 Codex 不能直接连接手机的 127.0.0.1。

### 电脑上的 Codex 或其他 MCP 客户端

用 USB 数据线连接并在手机上确认这台电脑的 USB 调试授权。手机保持上面的 HTTP 服务运行。电脑上安装 [Google Platform-Tools](https://developer.android.com/tools/releases/platform-tools)，运行下列命令。只有一台已授权设备时可直接用 `adb forward`，多台设备时使用 `adb -s 实际序列号 forward`。

```sh
adb devices -l
adb forward --no-rebind tcp:8765 tcp:8765
```

在电脑的 MCP 客户端填写上面的地址和临时令牌。电脑上使用 Codex CLI 时，可在 Bash 中输入以下命令。首次使用才需要执行 `codex mcp add`，服务重启后需重新读取令牌并启动客户端。

```bash
read -rsp '手机终端中的令牌（只输入令牌） ' PHONE_MCP_TOKEN && echo
export PHONE_MCP_TOKEN
codex mcp add phone --url http://127.0.0.1:8765/mcp --bearer-token-env-var PHONE_MCP_TOKEN
codex
```

断开时运行 `adb forward --remove tcp:8765` 和 `unset PHONE_MCP_TOKEN`。移除配置用 `codex mcp remove phone`。USB 转发只负责传送 MCP 请求。若要使用手机服务中的 `adb_shell`，仍需让**手机上的** adb 完成下文的配对。只使用 `android_shell` 或显式开启的 `root_shell` 时无需无线配对。

### 在 Termux 中运行的可信 stdio 客户端

直接由本机客户端启动进程，不需要另外启动 HTTP。若已安装本地 Codex CLI，可执行 `codex mcp add phone -- "$PREFIX/bin/android-shell-mcp" stdio --mode local`。其他客户端可参考此配置，路径以安装时打印为准。

```json
{
  "mcpServers": {
    "phone": {
      "command": "/data/data/com.termux/files/usr/bin/android-shell-mcp",
      "args": ["stdio", "--mode", "local"]
    }
  }
}
```

stdio 把命令授权交给客户端，默认没有额外的手机确认。请开启客户端逐条审批，避免自动批准。不同 Android 应用通常无法直接执行 Termux 私有目录的文件，可用上面的 HTTP 方式。

## 首次连接本机无线 ADB

1. 手机连接 Wi-Fi，在开发者选项中打开无线调试。用分屏让设置和 Termux 同时可见，在设置中点“使用配对码配对设备”。
2. 在另一个 Termux 会话执行 `adb pair 地址:配对端口`，把地址和端口替换成配对弹窗中的值。按提示输入六位配对码，仅在自己手机上输入。
3. 执行 `adb devices -l`。如果还没有状态为 `device` 的本机，执行 `adb connect 地址:连接端口`，这次使用**无线调试主页**的 IP 和端口。两种端口通常不同。某些 ROM 会限制本机自连，可以使用原生模式。
4. 运行 `android-shell-mcp doctor --mode adb`。应看到 `adb_shell [exit=0]`、对应 UID 和版本号。已启用 `both` 的服务现在可以调用 `adb_devices` 与 `adb_shell`。例如传入 `{"command":"id","timeout_seconds":10}`，不要再加 `adb shell` 前缀。

存在多个目标时先查看 `adb devices -l`，重启服务并加 `--serial 实际序列号`。未指定序列号时首次调用只接受唯一在线目标，之后会固定该序列号。有多个列表项、离线、未授权或目标变更都会报错。无线端口可能在重启或切换网络后变化，需要重连并重启 MCP。序列号不是硬件身份凭证，请自己核对目标。不要对公网开放 ADB。

## 本机模式工具与权限

| 工具 | 开启条件 | 实际权限 |
|---|---|---|
| `android_shell` | 安卓默认的 `--mode local` 或 `--mode both` | 从 `/` 启动系统 sh，继承终端应用 UID，使用系统 PATH |
| `adb_devices` | `--mode adb` 或 `--mode both` | 列出本机 adb 看到的目标、状态和已固定的序列号 |
| `adb_shell` | 同上，需要连接成功 | ADB 调试身份，通常为 UID 2000 |
| `root_shell` | `local` 或 `both` 另加 `--su` | Magisk 授权后的 root 身份，通常为 UID 0 |

确实需要 root 时用普通终端执行 `android-shell-mcp http --mode local --su`，先只让 `root_shell` 执行 `id`，核对手机显示的请求并决定是否允许 Magisk 授权。程序不会自动把普通命令改用 su 执行。**关闭独立 root 工具不构成沙箱**。任意 shell 都可能主动调用该身份可用的程序，包括已获授权的 su。请只连接完全信任的客户端，不要给不可信指令、网页或模型自动批准权限。工具输出可能会发给客户端使用的模型。

每条命令独立运行，不保存前一次的目录或变量。默认超时 15 秒，可设为 1 到 60 秒。只支持非交互的文本命令，标准输出与错误各保留前 64 KiB，超出返回 `truncated`。非零退出或超时会返回工具错误。超时会终止本地执行进程组，远端或已交由 Magisk 派生的进程仍可能运行。遇到中断先检查实际状态，避免重复操作。

## 停止、回退与卸载

- 按 Ctrl+C 停止前台服务。按需关闭系统无线调试并撤销配对。Termux 的 adb server 可能仍在运行，确认没有别的调试任务后可在 Termux 执行 `adb kill-server`。
- 不同版本升级时保留一份旧二进制并校验副本。停止服务后执行 `mv -f "$PREFIX/bin/android-shell-mcp.previous" "$PREFIX/bin/android-shell-mcp"` 回退。重装同一版本不会覆盖备份。
- 卸载前停服务，再运行 `rm -f "$PREFIX/bin/android-shell-mcp" "$PREFIX/bin/android-shell-mcp.previous"`。这只移除本项目的文件，保留共享的 android-tools 和已有配对。

## 从源码构建

在 Linux 使用 Go 1.25 或更新版本。执行 `sh scripts/release.sh` 输出独立安装包 `dist/android-shell-mcp.sh`、二进制和 SHA256SUMS。下载的完整安装包可运行 `sha256sum android-shell-mcp.sh` 与可信渠道提供的摘要比对，内部校验用于发现负载损坏。依赖许可可通过 `android-shell-mcp licenses` 查看。

```sh
go mod verify
go vet ./...
go test -race ./...
sh tests/installer.sh
go build -o android-shell-mcp .
python3 tests/adb_integration.py ./android-shell-mcp
python3 tests/http_integration.py ./android-shell-mcp
python3 tests/assist_integration.py ./android-shell-mcp
python3 tests/quick_assist.py ./android-shell-mcp
sh scripts/release.sh
```

Python 集成测试在开发机使用 `mcp==1.29.0`、`httpx`、`cryptography>=41` 和 `pexpect`。有 Google Platform-Tools 的开发机还可运行 `python3 tests/adb_peer.py ./android-shell-mcp`，使用独立的本地 adb server 与模拟设备通信。模拟设备只用于测试。交付前的检测范围和真机验收步骤见 [验证记录](VERIFICATION.md)。

## 选型依据

对照了 [DeepADB 的本机桥接代码](https://github.com/fullread/DeepADB/blob/main/src/bridge/local-bridge.ts)、[ADB Manager MCP](https://github.com/LexGridnev/adb-manager-mcp) 与 [Termux-MCP](https://github.com/termuxgpt/termux-mcp)。DeepADB 已有双模式和大量设备工具，本机桥接会为部分操作自动尝试提权。本项目使用 [MCP 官方 Go SDK](https://github.com/modelcontextprotocol/go-sdk)，把原生和 ADB 工具分开注册，按需同时启用。

相关资料包括 [Android 无线调试](https://developer.android.com/tools/adb#wireless-android11-command-line)、[AOSP 无线配对与连接协议](https://android.googlesource.com/platform/packages/modules/adb/+/refs/heads/main/docs/dev/adb_wifi.md)、[Termux 命令环境](https://github.com/termux/termux-packages/wiki/Termux-execution-environment) 和 [Magisk su 参数](https://topjohnwu.github.io/Magisk/tools.html#su)。
