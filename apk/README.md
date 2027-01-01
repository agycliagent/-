# 手机协助 1.2.0 · 独立 Android 版

[下载已签名的 ARM64 APK](./PhoneAssist-1.2.0-arm64.apk) · [文件校验值](./SHA256SUMS)

目标设备为 Android 13 ARM64。应用包名 `cn.local.phoneassist`，最低 Android 10。内置 MCP 服务和 Cloudflare 临时隧道组件。无需安装 Termux、连接 ADB 或打开无线调试。安装 APK 不会替换终端版。切换时先在原终端按 Ctrl+C 停止原有服务。

## 使用方法

1. 在手机上点开 APK 安装。若 Android 提示安装来源，请先核对文件与发布者，再决定是否仅允许这次使用的来源。不要关闭安全检查。
2. 打开「手机协助」。仓库中的通用版没有预设控制端，点「配对控制端」粘贴可信控制端提供的 64 位十六进制公钥。有预设公钥的个人包可以直接核对公钥指纹。可用「核对或更换公钥」更换。不要将账户密码、私钥或授权码填入这里。
3. 首次建议保留默认设置，点「开始协助」和「开始连接」。允许通知后，收到请求可以从通知栏打开应用。若拒绝通知权限，请保持页面可见。
4. 点击「复制协助地址」，把这个临时地址单独发给配对的控制端。控制端使用仓库的 [签名客户端](../controller/phone.py)。仅支持同一控制端公钥对应的私钥，不支持仅填 URL 的普通 MCP 客户端。
5. 核对操作说明，选择「允许一次」或「拒绝」。40 秒未确认即拒绝。先测试 `phone_identity`。它以本应用的普通 UID 执行固定的 `id`，无需 root。这个 UID 通常与 Termux 的 UID 不同。
6. 在应用或通知栏点击「停止协助」即可断开。会话最长 60 分钟，不写开机启动项，不自动恢复上次会话。卸载本应用不会删除 Termux 版。

## 权限范围

| 模式 | 操作 | 限制 |
|---|---|---|
| 默认 | 查看应用身份、读取屏幕尺寸、打开系统设置首页 | 不使用 Root，不读取屏幕内容 |
| 按键与手势 | 增加主页、返回、最近任务键与单次点击、滑动 | 须在开始前打开开关，通过 Magisk 授权验证。按键作用于当前焦点。点击与滑动只允许分屏中协助窗口外的坐标 |

每次开始新连接都要重新选择手势模式。打开开关时应用仅通过 `su` 调用 `/system/bin/id -u` 验证授权。每次批准的按键或手势通过固定路径的 `/system/bin/input` 执行。按键使用枚举，坐标和时长使用双重校验的整数，远程没有任意 Shell 或 Root Shell 工具。Magisk 授予的是应用级权限，建议只选择临时授权。应用停止会话不会自动清除 Magisk 的授权记录，结束后可以在 Magisk 中撤销。

点击或滑动前，请同时显示目标应用和本应用，核对当前屏幕的绝对坐标。分屏、键盘、弹窗和旋转会改变目标位置。坐标检查无法判断窗口内容，切勿用于支付、登录、密码或安全授权。遇到超时请检查实际结果。收到执行成功仅表示命令已完成，仍需在手机上核对实际画面。

## 数据与网络

- 需要联网、前台服务和通知权限。未注册无障碍服务、设备管理器、VPN 或开机广播。不要求存储访问权。连接到本机端口的其他应用仍需有效签名，不能直接调用工具。
- 主界面由持有者主动启动服务。MCP 只监听随机的回环地址，Cloudflare 在公网入口终止 TLS，能够看到转发内容。第三方临时服务没有可用性保证，网络限制、切换网络或系统后台限制可能导致中断。适用 [Cloudflare 条款](https://www.cloudflare.com/website-terms/)。
- 配对公钥保存在应用私有设置中。控制端私钥由控制端保管。MCP 服务对每条请求验证签名，使用独立会话值、时间和一次性随机数。服务与应用通过进程管道交换类型化请求和确认，断开管道时停止。APK 独立入口未链接终端版的通用 shell 和 ADB 处理器。
- 签名证书 SHA-256 为 `7692394a4efe97484663a08f7b379e599ec67b67733db8964be7433b91ccd3ab`。这是本项目的自签名发行证书。控制端公钥与应用签名证书用途不同。

## 构建与测试

Linux x86_64 开发机，JDK 21、Android SDK API 35 与 Build Tools 35.0.0、Go 1.26.12、Python 3.12 及 `controller/requirements.txt`、curl、zip、unzip、readelf。先配置好自己的发行签名密钥库，别名为 `phone-assist`，密钥和库使用相同口令。设置 `ASSIST_KEYSTORE` 与 `ASSIST_PASSWORD_FILE` 为仓库外的绝对路径。脚本只使用它们签名，切勿提交这些文件。保留密钥库以便后续覆盖安装。

在仓库根目录执行以下命令。隧道构建脚本会下载并校验指定的 Go、NDK r30 和 cloudflared 2026.12.2 源码，构建 Android 平台 DNS 适配版并生成第三方许可。请先确认开发环境符合相关使用条款。

```bash
export ANDROID_JAR="$ANDROID_HOME/platforms/android-35/android.jar"
export BUILD_TOOLS="$ANDROID_HOME/build-tools/35.0.0"
bash apk/tunnel/build.sh "$PWD/dist/android-tunnel"
bash apk/build.sh
```

默认输出 `dist/PhoneAssist-1.2.0-arm64.apk`。手动指定 `ASSIST_PUBLIC_KEY` 时仅嵌入对应的公开配对值，请将自己的配对包保存在私有位置。请勿把控制端私钥放进构建目录。每次构建会运行 [签名桥接测试](./tests/bridge.py)。[Android 交互测试](./tests/android) 使用 JUnit 4.13.2 和 Robolectric 4.16.1 SDK 33。将同版的清单、APK 资源、生成的 R.java 和应用 Java 源码提供给 Robolectric。通用版运行 PublicTest，预设公钥版运行 BehaviorTest、AppProbe、RenderTest。

本版通过 Android 13 APK 签名、ZIP 对齐和完整性检查。签名个人版通过 20 项 Robolectric 测试，通用版通过 17 项配对及交互测试。另从 APK 解出 ARM64 程序，在 QEMU 中以模拟隧道、模拟手机响应和官方 Python MCP 客户端验证了 3 个基础工具和 3 个可选工具、未签名拒绝、断线重连提示、确认、拒绝及退出清理。上述验证不包括物理手机安装、实际 Magisk 授权、触控结果或真实公网连接。
