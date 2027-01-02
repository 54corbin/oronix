[← README](../../README_zh.md) | [English](../building.md) | 简体中文

# 从源码构建与测试

Oronix 通过单个 [`Makefile`](../../Makefile) 实现**免 Gradle** 构建，可打包出 `arm64-v8a` 正式版 APK 并运行全部宿主机与原生测试套件。

---

## 前置依赖

所需工具链取决于你要编译或测试的目标范围：

| 目标范围 | 所需工具 |
| :--- | :--- |
| **宿主机 `janux` 与 C 桥接测试**（`make -C janux test`、`make test-janux`、`make test-jni`） | `x86_64` 或 `aarch64` glibc Linux 宿主机上的 `gcc`（支持 `-static-pie`）、`readelf`（`binutils`）与 `make`——无需 JDK 或 Android SDK |
| **多语言编译与完整测试套件**（`make i18n`、`make test-java`、`make test`） | 除上述宿主机 C 工具链外，还需 **JDK 11+**（`javac` / `java`） |
| **Android APK**（`make android-bins`、`make apk`） | **JDK 21**（或 JDK 11+，以 `--release 11` 目标编译）、**Android SDK**（`build-tools`：`aapt2`、`d8`/`R8`（内置于 `d8.jar`）、`dexdump`、`zipalign`、`apksigner`；`platforms/android-*/android.jar`）、**Android NDK Clang**（`aarch64-linux-android29-clang` + `llvm-strip`）以及 `python3` |

Android APK 与宿主机 Wayland 测试共用固定版本的 libwayland-server 和 wlroots。首次构建需要 Python 3、curl、tar、xz、patch、sha256sum 和宿主机 C 工具链。提供支持 `enum-header` 的 wayland-scanner，或安装 Expat 开发头文件以自动编译扫描器。设置 `WAYLAND_DEPS_SRC` 可共享源码缓存或预置 [sources.sh](../../tools/wayland-deps/sources.sh) 列出的归档。

> [!NOTE]
> 默认运行 `make test` 需要 **JDK 11+**。没有 JDK 时，可在仓库根目录运行 `make test-janux` 和 `make test-jni` 进行 C 测试。测试独立版 Janux 请运行 `make -C janux test`。

---

## 构建 Android APK（免 Gradle）

[`Makefile`](../../Makefile) 会优先自动探测 `/nix/store` 下的 Android SDK 与 JDK 路径；在其他 Linux 发行版上通过环境变量显式指定即可：

```bash
# 1. 校验并编译多语言翻译表（仅需 JDK 11+）
make i18n

# 2. 编译宿主机 janux 并运行回归测试、C 桥接测试与 Java 单元测试（需 C 工具链 + JDK 11+）
make test

# 3. 编译 arm64-v8a Android 原生二进制（build/jni/arm64-v8a/*.so）
make android-bins

# 4. 打包并签名 APK（产物：build/oronix.apk；默认 BUILD_TYPE=release，传 BUILD_TYPE=debug 保留未剥离符号）
make apk \
  ANDROID_SDK_ROOT=/path/to/android-sdk \
  JAVA_HOME=/path/to/jdk-21 \
  NDK_BIN=/path/to/android-ndk/toolchains/llvm/prebuilt/linux-x86_64/bin

# 5. 安装到设备
adb install -r build/oronix.apk

# 6. 清理构建产物
make clean
```

> [!TIP]
> **构建可选伴生插件**：`Oronix KeyBridge`（`today.honkai.oronix.keybridge`，[`Era-Nova/oronix-keyboard`](https://github.com/Era-Nova/oronix-keyboard)）与 `Oronix UsbBridge`（`today.honkai.oronix.usbbridge`，[`Era-Nova/oronix-usbbridge`](https://github.com/Era-Nova/oronix-usbbridge)）均维护在独立的免 Gradle / 免 NDK 仓库中。自行构建时请使用与 Oronix **同一套签名密钥**（`KEYSTORE_PROPERTIES=/path/to/keystore.properties make apk`），并运行 `make check-sync WMDROID_DIR=/path/to/oronix` 与 `make verify-apk ORONIX_MAIN_APK=/path/to/oronix/build/oronix.apk` 校验共享契约逐字节一致与同签名匹配。

### 自签名版本配套构建 UsbBridge

官方 UsbBridge 无法与自签名主程序互信。要与官方版并存，请用同一把密钥构建本地主程序和插件：

```bash
git clone --branch v1.1.0 https://github.com/Era-Nova/oronix-usbbridge.git ../oronix-usbbridge
make apk-local
```

已有插件仓库可用 `USBBRIDGE_DIR` 指定路径。插件需要 `diff` 和 arm64 musl 编译器或 Zig，也可将 `PREBUILT_USB_TOOLS_ASSET` 指向可信且版本匹配的静态 `oronix-usb-tools` 文件。覆盖安装时请沿用原密钥。构建在临时副本中进行，并校验共享契约、APK 及双方签名。

安装 `build/oronix-local.apk`（`today.honkai.oronix.local`），进入 **设置 → 组件与扩展 → Oronix UsbBridge → 安装内置版**，或单独安装 `build/oronix-usbbridge-local.apk`。插件可离线安装，后续通过重新配套构建更新，不使用官方插件更新源。

若已使用原包名的自签名版本，运行 `make apk-with-usb` 生成 `build/oronix-with-usb.apk` 和 `build/oronix-usbbridge.apk`。它们不能覆盖签名不同的应用。普通 `make apk` 仍只构建主程序。

### 可选构建与签名覆写变量

| 变量 | 默认值 / 行为 |
| :--- | :--- |
| `BUILD_TYPE` | `release`（剥离符号的 `.so`、压缩原生库、`R8 --release` 裁剪混淆并输出 `build/mapping.txt`、Zopfli）或 `debug`（保留未剥离符号、不压缩 `.so`、`d8 --debug`） |
| `USE_R8` | `BUILD_TYPE=release` 默认 `1`、`BUILD_TYPE=debug` 默认 `0`；传 `USE_R8=0` 可退回 `d8 --release` 对比或排障 |
| `BUILD_TOOLS` | 自动探测最新版本的 `$(ANDROID_SDK_ROOT)/build-tools/*` |
| `ANDROID_JAR` | 自动探测最新版本的 `$(ANDROID_SDK_ROOT)/platforms/android-*/android.jar` |
| `KEYSTORE_PROPERTIES` | 指向 `keystore.properties` 文件的路径（含 `storeFile`、`keyAlias`、`storePassword`、`keyPassword`） |
| `KEYSTORE` / `KEY_ALIAS` / `KEYSTORE_PASS` / `KEY_PASS` | 显式签名凭据（可替代 `KEYSTORE_PROPERTIES`） |

若未指定签名变量，`tools/sign-apk.sh` 会优先读取仓库根目录下的 `./keystore.properties`；若不存在，则自动生成并使用 `~/.android/debug.keystore`。

> [!NOTE]
> **CI 与 GitHub Releases（`.github/workflows/ci.yml`、`.github/workflows/release.yml`）**：两条工作流均会自动构建并验签 **Oronix 主包**的正式版与调试版 APK；推送 `v*` 标签（含正式版 `vX.Y.Z` 与 RC 预发布 `vX.Y.Z-rcN`）时自动发布 `oronix-<tag>.apk`、`oronix-<tag>-debug.apk` 及对应 `.sha256` 校验文件。可选的 **Oronix KeyBridge** 与 **Oronix UsbBridge** 伴生插件由独立仓库 [`Era-Nova/oronix-keyboard`](https://github.com/Era-Nova/oronix-keyboard) 与 [`Era-Nova/oronix-usbbridge`](https://github.com/Era-Nova/oronix-usbbridge) 使用同一正式签名密钥独立构建与发版。

---

## 独立构建 `janux` 与 Linux CLI 用法

`janux` 可在常规 `x86_64` 或 `aarch64` Linux 宿主机上零 Android SDK / JDK 依赖直接编译、测试与运行（编译期特性开关与详情见 [`janux/README.md`](../../janux/README.md)）：

```bash
make -C janux && make -C janux test
./janux/janux [--fake-root] [--try-cwd <guest_dir>] [--state-dir <host_dir>] [--ro-root] [-w <guest_path>]... [-b host[:guest[:ro|:rw]]]... [--binfmt <arch>=<interp>]... [--] <rootfs_dir> <guest_cmd> [args...]
```

Janux 默认使用调用者的真实 UID 和 GID，传入 `--fake-root` 可模拟 Root。`--try-cwd` 接收客体绝对路径，`--state-dir` 接收除 `/` 以外的宿主绝对路径。省略 `--state-dir` 时，共享状态保存在 `<rootfs>/dev/shm/.sysv`，缺少 `dev/shm` 目录时回退到 `<rootfs>/tmp/.janux-sysv`。遇到未知选项时，Janux 以状态码 2 退出。

可按查找顺序为 `x86_64` 或 `i386` 重复传入 `--binfmt`。例如，`--binfmt x86_64=box64 --binfmt x86_64=/usr/bin/box64` 先在客体当前 `PATH` 的绝对路径目录中查找，再尝试固定的客体路径。Oronix 的 `JanuxArgvBuilder` 默认只为 `x86_64` ELF 配置 Box64 候选解释器。Linux `i386` ELF 没有默认映射，执行时返回 `ENOEXEC`。原有的 `ORONIX_BINFMT_*` 环境变量覆盖机制已移除。

以下示例启动模拟 Root 的 Shell，挂载两个目录并显式指定状态目录。

```bash
./janux/janux --fake-root --state-dir "$HOME/.janux-state" \
  -b "$HOME/nix:/nix" -b "$HOME/work:/mnt/work" -- ./work/nix-rootfs /bin/bash -l
```

---

## 运行测试与架构边界检查

独立版 `janux/janux` 使用空钩子。在仓库根目录构建时，Makefile 仍将 `oronix_exec_policy.c` 编译进 `build/janux`，用于处理 Chromium/Electron 参数和恢复 Zink 预加载。两种构建都会校验重定位项为零且没有 `PT_INTERP`。

直接运行 `./janux/test/run.sh` 时，若未指定 `JANUX_BIN`，脚本会优先使用已有且可执行的 `build/janux`。`--suite <name>` 和 `--bench`（可加 `--markdown` 或 `--json`）都遵循这个顺序。脚本只运行通用套件或微基准测试，根目录的 `make test-janux` 还会运行执行策略测试。

| 命令 | 所需工具链 | 验证内容 |
| :--- | :--- | :--- |
| `make test` | C 工具链 + JDK 11+ | 依次运行 `test-janux`、`test-jni`、`test-java` 和 `test-ptybridge-jni` |
| `make test-terminal` | Node.js 18+ 与 `make`，无 npm 依赖 | 可选的前端传输、配置、失败降级及 vendor 完整性 mock 回归，不加入默认 `make test`；不验证实际渲染像素 |
| `make test-terminal-browser` | Node.js 22+ 与 Brave/Chromium | 通过独立测试 profile 验证真实 SIXEL/IIP 图片像素与终端回复；可用 `TERMINAL_BROWSER` 指定浏览器程序。这不等同于 Android WebView 真机验收 |
| `make -C janux test` | `gcc`、`readelf`、`make` | 在独立版 Janux 上运行全部通用回归测试。加上 `SUITE=<name>` 可单独运行 `fs`、`proc`、`sig`、`sysv`、`execmod`、`android`、`vinput`、`vusb`、`vtty`、`mount` 或 `robind` |
| `make test-janux` | `gcc`、`readelf`、`make` | 先在 `build/janux` 上运行通用套件，再由 [`app/test/run_exec_policy_test.sh`](../../app/test/run_exec_policy_test.sh) 验证 Oronix 版、纯 Janux 版及关闭异构 ELF 跳转的 Oronix 版（`JANUX_ENABLE_BINFMT=0`） |
| `make -C janux bench` | `gcc`、`readelf`、`make` | 对独立版 Janux 运行微基准测试，可用 `BENCH_ARGS=--markdown` 或 `BENCH_ARGS=--json` 选择输出格式 |
| `make bench-janux` | `gcc`、`readelf`、`make` | 对 Oronix 版运行相同的[微基准测试](./benchmarks.md) |
| `make test-jni` | GCC, binutils, Make, Python 3, curl, patch, tar, xz | 运行真实 Wayland 客户端、窗口与服务生命周期、桌面与 WM IPC、GPU 和其他原生桥接测试。 |
| `make test-ptybridge-jni` | Linux、C 工具链、Bash、带 JNI 头文件的 JDK 11+ | 在宿主 Janux 上启用 `-Xcheck:jni`，运行生产版 PTY 桥、终端和 GUI 启动器、Xwayland 与虚拟串口管理器 |
| `make test-java` | JDK 11+ | 运行架构检查、脚本检查及 Python 测试，编译多语言资源表，并以 `--release 11 -Xlint:deprecation` 编译 Java 测试。纯 JVM 生产类仅在 [`tools/pure-jvm-classes.txt`](../../tools/pure-jvm-classes.txt) 中登记。[`PureJvmTestRunner`](../../app/test/today/honkai/oronix/PureJvmTestRunner.java) 自动发现 `*Test` 套件，在同一 JVM 中为每个套件创建独立的类加载器。包括 `platform/TerminalTabsLogicTest` 的标签恢复、切换、容量与主标签保护测试。 |
| `./tools/check-arch.sh` | `bash`、`awk`、`python3` | 校验 6 项约束，涵盖包目录、根包锚点、纯 JVM 边界、AndroidX 与旧版控件禁用规则、Manifest 与无障碍声明、Agent 文档（[`tools/check-agents.py`](../../tools/check-agents.py)） |
| `make test-wl-client` | 与 `make test-jni` 相同 | 运行三组真实 Wayland 客户端测试，模拟 Android 宿主和 GPU，验证窗口与缓冲区、输入设备、跨客户端剪贴板与拖放。 |
| `make test-wlcs` | 宿主 C 工具链、pkg-config、启用断言的 WLCS 1.8.1、libwayland-dev、Python 3 | 使用系统 libwayland-client 运行 Canonical WLCS。结果和原始日志保存在 `build/wlcs-report.json` 和 `build/wlcs-raw.log`。 |
| `make test-janux-ltp` | `gcc`、`make`、`xz`、`python3` | 可选精选上游 LTP 同机差分合规套件（覆盖 `nofakeroot`/`fakeroot`/`overlay`/`robind`/`ro-root`，支持 `CASE=` 与 `MODE=` 秒级单点复现，双架构运行于 `.github/workflows/janux-conformance.yml`） |
| `python3 -m unittest tools/test_check_agents.py tools/test_gen_release_manifest.py tools/test_run_wlcs.py tools/test_ltp_diff.py -v` | `python3` | 校验 Agent 文档检查、`release-meta` 清单生成、WLCS 逐用例回归检查与 LTP 差分裁决逻辑 |
| `make sync-assets` | Nix 与 `CHANNEL_PACKAGES_FLAKE`（默认 `../oronix-channel-packages`） | 对软件包频道的 `mirrors.json` 求值，写入 `app/assets/mirrors/mirrors.json` |

### 进程生命周期测试

`make test-java` 检查实例清理是否等待启动回滚和桌面关闭。WebSocket 测试让客户端停止读取，观察到写线程等待套接字可写后，再分别结束输出、关闭服务或替换客户端。

`make test-ptybridge-jni` 中的 [TerminalSessionTest](../../app/test/jni/today/honkai/oronix/platform/TerminalSessionTest.java) 通过 `TerminalSessionManager` 和 `AppProcessRunner` 启动 Bash 脚本，验证取消、真实退出码和末尾输出。后台进程在启动器退出回调送达后才写入日志，并在实例停止期间保持管道打开。宿主测试同步执行启动监听器的回调，服务、应用目录和窗口登记使用替身。

### Wayland 剪贴板测试

运行 `make build/wl_data_test && ./build/wl_data_test` 可单独执行 `make test` 中的[剪贴板与拖放测试](../../app/test/wl_client/data_test.c)。测试在两个客户端之间切换焦点，验证延迟复制只生效一次、新获得焦点的客户端能读到内容、旧请求无法覆盖更新后的剪贴板。

### WLCS 回归检查

`make test` 已包含 Oronix 的真实客户端测试。独立的 [WLCS 工作流](../../.github/workflows/wayland-conformance.yml) 校验源码包摘要，编译未经修改的 Canonical WLCS 1.8.1。SHM 截断测试在 `assert` 中调用 `ftruncate`，因此构建时保留断言。要在 Ubuntu 24.04 复现，先安装宿主测试依赖，再执行以下命令。

```bash
sudo apt-get install g++ cmake pkg-config libboost-dev libgtest-dev libgmock-dev libwayland-bin libwayland-dev libexpat1-dev libffi-dev
bash tools/wayland-deps/build-wlcs.sh
PKG_CONFIG_PATH="$PWD/build/wlcs/lib/pkgconfig" WLCS_BIN="$PWD/build/wlcs/libexec/wlcs/wlcs" make test-wlcs
```

[测试脚本](../../tools/run-wlcs.py) 按 GTest 用例名称和结果与[已审计基线](../../app/test/wlcs/expectations.txt)逐项比较。绿灯表示没有新增回归。初始基线为 242 项通过、272 项失败、223 项跳过。其中 259 项在客户端确认首次配置前触发 `xdg_surface` 错误 3，部分用例因此未执行到目标行为。交互移动与缩放由测试 WM 处理，Rootless 窗口仍由 Android 管理。

新增失败、失败信息变化、新增跳过、用例缺失、未经审计的新用例和运行异常都会使检查失败。恢复通过的用例记为改善。CI 每次都保留原始日志与 GTest JSON。更新基线前需核对这些结果，手动修改对应条目。修改版客户端及其诊断结果单独记录。

---

提交 Pull Request 前，请阅读 [`CONTRIBUTING.md`](../../CONTRIBUTING.md) 了解贡献流程与双授权条款、[`AGENTS.md`](../../AGENTS.md)（及其按需阅读的 `.agents/maps/` 模块地图）了解工程架构不变量，以及 [`app/i18n/README.md`](../../app/i18n/README.md) 了解多语言翻译校验规范。
