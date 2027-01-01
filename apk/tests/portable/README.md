# 在本机测试手机协助 1.4.0

`local_flow.py` 在 Linux 上运行一次 Android 13 交互测试。它读取指定 APK 的资源和清单，编译同版 Java 源码，并从 APK 中只提取 `libassist.so`。Robolectric 创建 Activity 和前台服务，服务调用 QEMU 运行该 ARM64 程序，再由仓库自带的 Python 控制端发出签名 MCP 请求。

模拟中继只向子进程的标准错误流写状态，不会启动 APK 内的隧道程序。测试 JVM 在启动前拦截 HTTPS，只接受固定的测试域名。手机回测的空 JSON 请求经本机回环发到真实桥接进程，返回的 401 用于核对当前会话。控制端也只接受测试进程给出的 `127.0.0.1` 地址。每次测试在独立的临时目录生成测试密钥，通过界面配对，退出时清理目录。请只测试可信构建产物，测试会执行其中的 ARM64 桥接代码。

## 环境

使用普通 Linux 用户、JDK 21、Python 3.12、Maven 3.9、QEMU user-mode AArch64 和仓库的 `controller/requirements.txt`。临时目录需要允许执行程序。请使用与 APK 同一提交的源码、构建时生成的 `R.java` 和控制端。

在仓库根目录执行以下准备步骤。若测试目录名称不同，调整 `FLOW`。依赖下载需要联网，完成后可离线测试。

```bash
FLOW=apk/tests/portable
CACHE="$PWD/dist/flow-deps"
mkdir -p "$CACHE/jars" "$CACHE/android"
python3 -m pip install -r controller/requirements.txt
mvn -B -f "$FLOW/pom.xml" org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies \
  -DoutputDirectory="$CACHE/jars"
for v in 13-robolectric-9030017-i7 16-robolectric-13921718-i7; do
  mvn -B -f "$FLOW/pom.xml" org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy \
    -Dartifact="org.robolectric:android-all-instrumented:$v:jar" \
    -DoutputDirectory="$CACHE/android"
done
```

Robolectric 4.16.1 使用 API 33 运行测试，另加载 API 36 的编译期资源。程序自动从 AndroidX AAR 提取所需的 classes.jar，无需安装 Gradle。

QEMU 的 `--sysroot` 目录需含 `system/bin/linker64`。纯 Go 的 ARM64 桥接程序以 `CGO_ENABLED=0` 编译。本测试可使用单独测试目录中的 ARM64 musl 加载器作为替代。以下示例只在测试目录中解包 Debian 的 `musl:arm64`，不修改主机系统。请把变量设为已核验的本地包路径。

```bash
ROOT="$CACHE/sysroot"
mkdir -p "$ROOT/system/bin"
dpkg-deb -x "$MUSL_ARM64_DEB" "$ROOT"
cp -L "$ROOT/usr/lib/aarch64-linux-musl/libc.so" "$ROOT/system/bin/linker64"
```

若发行版包内目录不同，请按实际位置调整。该加载器用于模拟环境，不会打包进 APK。

## 运行

`R_JAVA` 指向构建 APK 时保留的 `gen/cn/local/phoneassist/R.java`。找不到系统 QEMU 时可传 `--qemu`，也可用 `--work-dir` 指定允许执行程序的临时目录。

```bash
python3 "$FLOW/local_flow.py" --repo "$PWD" \
  --apk dist/PhoneAssist-1.4.0-arm64.apk --r-java "$R_JAVA" \
  --jars "$CACHE/jars" --android-jars "$CACHE/android" --sysroot "$ROOT"
```

成功时退出码为 0，JUnit 显示 `OK (1 test)`。测试在同一界面依次创建两次会话，两次都检查启动重试、自动复制、剪贴板敏感标记、地址回测、签名验证和停止时的子进程回收。

1. 点「确定」授权本次协助，连续发送多条签名请求，全程不点「允许一次」。在前台和已开通知的后台读取屏幕尺寸，验证锁屏时拒绝读取。确认后台不能打开设置，回到前台后可以打开。模拟断线重连，检查重新验证签名。未配对的测试控制端在重连前后都应收到 HTTP 401。
2. 停止后检查旧启动请求无法重启服务。重新点「开始协助」，先取消授权并检查服务未启动。再次开始时选择「逐次确认」，检查服务已更换会话标识且上次授权未沿用，依次测试页面允许、页面拒绝、通知拒绝、断线取消待处理请求和重连后重新确认。

测试不运行实际 DEX，不安装到手机，不调用 Magisk，不测试公网可达性。返回的尺寸来自模拟的 Android 13 界面。设置操作只检查模拟系统收到的 Intent。
