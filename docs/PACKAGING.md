[English](PACKAGING-EN.md) | 简体中文

# 打包说明（运行时底座 + 出 APK）

> ## ⚠️ 部分过时（2026-10-01 标注，2026-10-05 复核）
>
> **已作废的部分**：文末〔在 arm64 上出完整 APK（qemu 转发 NDK 工具链）〕整节 ——
> 那是 **arm64 Linux** 才需要的 qemu 包装手法。在 **Windows x64** 上开发时，
> SDK 自带的 cmake/ninja/clang 原生执行，**不需要 qemu**。
>
> **关于 `:proot-engine`**：`design/proot-engine-integration.md` 曾计划改用它，
> 但**最终没有采用** —— 项目继续走"自研 proot 层 + 预打包 rootfs"（阶段 A~E-1 已落地，
> 0.1.1 已出 APK）。因此下文"运行时底座"章节**仍然适用**，只是要按下面「Windows 打包」一节操作。
>
> ---

> 本文分两部分：
> 1. **运行时底座**：APK 里要打包的两类平台大文件（proot 二进制、rootfs 压缩包）怎么准备、放在哪、
>    以及首启之后会发生什么。
> 2. **出 APK**：怎么产出完整可用的 arm64 APK（含 native 库）。见〔Windows 打包〕与文末〔在 arm64 上出完整 APK〕。
>
> 对应代码：`FCL/src/main/assets/dsh/`（解压底座）+ `com.dsh.core.DshBootstrap`（首启解压与自检）。
> 该 assets 目录内另有一份最小提示 `FCL/src/main/assets/dsh/README.md`，指向本文。

```powershell
# 前置：工具链按 ENVIRONMENT.md 装好；rootfs 按 ROOTFS.md 备好：

#       <仓库根>/FCL/src/main/assets/dsh/rootfs/rootfs.tar.xz   ← 142MB，不入 Git

cd <仓库根>
.\gradlew.bat --no-daemon -Darch=arm64 :FCL:assembleRelease
```

产物：`FCL/build/outputs/apk/release/dsh-fcl-android-launcher-<ver>-arm64.apk`。

> **T-D1（2026-10-19 起）**：出货走 **release 变体**（正式包名、非 debuggable、`release-key/dsh-release.jks`
> 新私钥签名；密码在 `local.properties` 的 `dsh.pwd`，该文件与 `release-key/` 两仓均排除）。
> `fordebug` 变体保留为**内部调试通道**（debuggable + `run-as` 抓日志，见 `tools/ondevice.md`），
> 调用 `:FCL:assembleFordebug` 可单独出调试包。`build-apk.sh` 已切到 release 并带出货三查
> （包名无 `.debug` / 非 debuggable / versionName 一致）。

**打包注意**：
- `build.gradle.kts` 已声明 `noCompress += listOf("xz")`，rootfs 在包内是 **STORED**（未压缩）——
  这既避免 aapt 二次压缩拖慢打包，也让我们能**直接从 APK 里无损取出 rootfs**（见 `ROOTFS.md`）
- rootfs 未就位时也能打包成功，但装到手机上**跑不起来**（底座是 PLACEHOLDER）

## 产物落点（交付 / 版本记录 / 构建产物）

三个位置各司其职，**不要互相混用**：

| 位置 | 用途 | 是否入 Git |
|---|---|---|
| `<仓库根>/output/` | **本机交付 / 取件**目录；累积保留历史包，**永不删**（见 REPOS.md） | 否（.gitignore 忽略） |
| `<仓库根>/apk-archive/<version>/` | **版本记录**：只有 `SHA256SUMS`（指纹） | **是** |
| `<仓库根>/FCL/build/outputs/apk/` | Gradle 原始产物；打包脚本会把它 **move** 到 `output/` | 否 |

> 面向用户的 **APK 分发走 GitHub Release 附件**（不进 Git 历史），见
> <https://github.com/sqkl520/dsh-fcl-android-launcher/releases>。


命名规则：`dsh-fcl-android-launcher-<version>-arm64.apk`（如
`dsh-fcl-android-launcher-0.1.6-SNAPSHOT-arm64.apk`；带 `-fixN` 后缀的是同一版本下的修复包，
如 `…-0.1.6-SNAPSHOT-fix1-arm64.apk`）。

`SHA256SUMS` 里只写**文件名**（两处同名），因此 `output/` 与 `apk-archive/<version>/`
都能直接 `sha256sum -c` 校验。

> ⚠️ **不要用 `/tool_outputs`**：它不是挂载点，只是沙箱内的临时目录，设备端不存在。
> 早期打包曾把 APK 放那里，后来统一改到 `output/`。

第二轮加固（2026-09-22）后，assets 里的 `version` 与 `scripts/version` 已提到 **2**
（子项版本变化会触发增量重解压）。**之后脚本又迭代多次，当前 `scripts/version` = 27**；
rootfs 的 `version` 已改为版本串形式（`debian-…-slim1`，见 `ROOTFS.md`），不再是整数。

> **fix22（code 128）** 新增了 `scripts/launcher-assets.mjs`，`scripts/version` 11 → 12 ——
> 所以从 fix21 及更早的包升级上来，**会**触发一次 `scripts` 重解压（约 45 KB，秒级，不动 rootfs）。
> `scripts` 目录现在是：`probe.sh` / `setup-node-dsh.sh` / `start-dsh.sh` / `launcher-assets.mjs` / `inode-shim.cjs` / `version`。
>
> **fix23（code 156）** 新增 `scripts/inode-shim.cjs`（会话锁 inode 投影，经 `NODE_OPTIONS=--require` 预载），`scripts/version` 13 → 27：
> `start-dsh.sh` 的 token 脱敏分流、pnpm corepack PATH、日志清理、沙箱探测缓存等都在这一版。从 fix22 升级会触发一次 `scripts` 重解压（约 93 KB，秒级，不动 rootfs）。

## `--patch` overlay（启动器自己那一层配置）

启动前启动器会往**实例目录**写 `launcher.patch.yml`（内容是 JSON —— JSON 是合法 YAML），
`start-dsh.sh` 检测到该文件就用 `dsh web --patch <该文件> --no-open ...` 传进去：

- 由 `com.dsh.core.DshInstances.writeLauncherPatchOverlay()` 生成，含两条：挂上 `launcher-assets`
  插件（`/assets` 缓存头），把 `client-hmr.pollIntervalMs` 从 500 调到 5000（省电，不影响功能）；
- **不写** `$DSH_HOME/cordis.patch.yml` —— 那是 dsh 的用户层，会对用户所有 profile 生效；
- 原子写（`.tmp` + rename）：半截文件会让 dsh 直接启动失败；
- 写失败 / 文件不存在都**不影响启动**（脚本就不传 `--patch`）；带 `--patch` 却在就绪前退出时，
  脚本会去掉它自动重试一次；`--patch` 必须放在 `web` 之后、`--no-open` 之前。

## 布局（`FCL/src/main/assets/dsh/` 目录内）

```
dsh/
  version              底座总版本（说明用；实际按各子项 version 增量解压）
  proot/
    version            proot 子项版本
    PLACEHOLDER.txt    [占位] proot 实际走 jniLibs 下发（见下文方案 A），assets 里不放二进制
  rootfs/
    version            rootfs 子项版本（版本串形式，如 `debian-…-slim1`）
    rootfs.tar.xz      [已就位·不入 Git] Debian 12 bookworm arm64 + Node 22 + 预装 dsh（瘦身后 142MB，见 ROOTFS.md）
  scripts/
    version            （当前 13）
    setup-node-dsh.sh  已放入（打印 STAGE=... 进度；装完硬校验）
    start-dsh.sh       已放入（打印 READY url=/FAILED reason=...；信号转发；支持 PORT=0；
                       有 launcher.patch.yml 时用 `--patch` 传给 dsh，带 --patch 起不来则去掉重试一次）
    probe.sh           已放入（自检探针，DshBootstrap.verify 调用）
    launcher-assets.mjs 已放入（**dsh 插件**，非 shell：给 /assets 补 cache-control: immutable）
```

## 两类平台大文件

代码链路（解压、加执行位、增量更新、原子替换、rootfs 布局自愈、自检、proot 命令拼装）已全部就绪
并通过编译验证。**两类文件现在都已在仓库里**：proot 三件套在 `FCL/src/main/jniLibs/arm64-v8a/`
（已入 Git），rootfs 压缩包在 `FCL/src/main/assets/dsh/rootfs/`（142 MB，不入 Git，需要自己备）。
下面写的是**换机器 / 换版本时怎么重新准备**。

### 1) proot 二进制（**现状：已在 jniLibs，方案 A**）

**方案 A（现行）：作为 jniLibs 打包**
- `libproot.so`、`libproot-loader.so`、`libbusybox.so` 都在 `FCL/src/main/jniLibs/arm64-v8a/`，已入 Git。
- 命名用**连字符** `proot-loader`（assets 旧写法的下划线 `_loader` 已废弃；代码的回退路径
  也统一为连字符）。
- 系统安装时会自动解压到 `nativeLibraryDir` 并**自带执行位**，最稳。
- `DshPaths.resolveProotBin/Loader` 会优先用这里的；`ProotCommand.preflight` 也会因此通过。
- `dsh/proot/` 下只有一个 `PLACEHOLDER.txt` 与 `version`，**不放二进制**。

**方案 B（不推荐，仅作历史说明）：作为 assets 打包**
- 把二进制放到 assets 目录 `FCL/src/main/assets/dsh/proot/libproot.so`、`.../libproot-loader.so`。
- `DshBootstrap` 解压后会 `setExecutable(true)`。但注意：**targetSdk ≥ 29 起，App 私有数据目录里的
  可执行文件普遍受 W^X/SELinux 限制，多数新机型上会 exec 失败**。
- 这种情况下启动器**不再静默失败**：预检会直接提示"proot 二进制没有执行权限，请改用 jniLibs 打包"，
  自检（`DshBootstrap.verify` / 设置页"运行时自检"）也会给出具体退出码与输出。

proot 二进制来源：proot-distro 项目的预编译产物、termux 的 proot 包，或自行交叉编译。

### 2) rootfs.tar.xz

> **现状**：已经做好了 —— **Debian 12 bookworm arm64 + 官方 Node v22.23.3 + 预装 `@deepseek-ai/dsh`**，
> 就在 `FCL/src/main/assets/dsh/rootfs/`（瘦身后 **142MB**，不入 Git；sha256 `216cd9ef…`）。
> 丢了怎么补见 `ROOTFS.md`。下面是从零重建时的选型说明。

- arm64 的 **Debian** rootfs（glibc；dsh 的原生模块只发 glibc/musl，Android 的 bionic 跑不了 —— 见 `PLAN.md §1`）。
- **强烈建议在打包前把 Node 22/24 预装进 rootfs**，省去首启联网装 Node。
- 打成 `.tar.xz`（`DshBootstrap` 用 `RuntimeUtils.uncompressTarXZ` 解压，会正确处理符号链接）。
- 放到 `dsh/rootfs/rootfs.tar.xz`。
- **包内必须是"根"的形态**（顶层就是 `bin/`、`usr/`、`etc/`…）。若不小心多套了一层目录
  （例如顶层是 `ubuntu/`），`DshBootstrap` 会在解压后**自动上提**并记录一行日志；
  仍不可用则给出明确报错，而不是让 proot 抛晦涩错误。

> 注：rootfs 压缩包这类大文件（几十~几百 MB）未纳入本仓库。放入后把对应子目录的 `version`
> 改成新值即可触发重新解压（**改 `scripts/` 或 `rootfs/` 的 version 只会重解该项**；
> `scripts/version` 是递增整数，`rootfs/version` 是版本串、按字符串比较）。

## 首启之后会发生什么（排查用）

1. `DshBootstrap.install()`：需要解压 rootfs 时先检查磁盘空间（首装约需 **1.5 GB** 可用 /
   仅升级 rootfs 约需 **960 MB**，不够直接提示）—— 门槛取自 `DshBootstrap.requiredFreeBytes`，
   不是固定常数，别在这里写死成别的数
   → 逐项处理：**scripts** 按 version 比对、落后才解压；**proot/loader 不再从 assets 解压**
   （直接取 `nativeLibraryDir` 里的三个 jniLibs，缺哪个就明确报哪个）；**rootfs** 解到
   `rootfs.tmp`、校验后原子替换。
2. **自检**：在 proot 里执行 `scripts/probe.sh`，必须打印 `dsh-probe-ok`；
   否则报"自检未通过：<原因>"（这一步会在装 dsh 之前暴露 proot 缺失/权限/loader/rootfs 布局问题）。
3. 安装 dsh：`setup-node-dsh.sh` 输出 `[setup] STAGE=...` 供界面显示进度；
   npm 缓存共享在 `<filesDir>/dsh/npm-cache`。
4. 启动：启动前会往实例目录写 `launcher.patch.yml`（见上），`start-dsh.sh` 探测就绪后打印
   `[start-dsh] READY url=http://127.0.0.1:<port>/?token=...`。

## 密钥与令牌（安全约定）

- **出货签名私钥不入库（T-D1，2026-10-19 起）**：`release-key/dsh-release.jks`（密码在
  `local.properties` 的 `dsh.pwd`）——`release-key/`、`*.jks`、`*.keystore`、`dsh.pwd`
  都写进了**受版本控制的 `.gitignore`**（2026-11-23 修正，见下）；本机另有
  `D:\Backup\dsh-release-key-2026-10-19\` 离线备份（换机/灾备时从备份恢复，不要只依赖一处）。
  旧包签名用的 `.config/debug-key.jks`（与 FCL 上游同 blob、密码公开）**只再用于 fordebug 调试通道**。

  > **2026-11-23 修正（R49 BUILD 审查 🔴）**：这段原先写的是「两仓的排除清单都加了
  > `/release-key/`」，**与事实不符**——当时它只在 `.git/info/exclude` 里，而那是
  > `.git` 内部的、不受版本控制的文件，新机器 clone 下来是空的。
  > 实测：fresh clone 后把 `release-key/` 放回工作区，`git add -A --dry-run` 第一行
  > 就是 `add 'release-key/dsh-release.jks'`，即**私钥会被提交到公开仓**。
  > 现在已补进 `.gitignore`（每个 clone 都带），fresh clone 复测确认私钥不再被暂存。
  > 教训：**"排除清单"有两套，只有 `.gitignore` 跟着仓库走；`info/exclude` 是本地约定，
  > 不能作为唯一防线。**
- **API key 不再落盘、不再经启动器**：0.1.5 起 Key 完全由 dsh 自己管
  （启动器**不再保存、不再注入、不再在启动前检查**，旧版的 `credentials.env` / `credentials.enc`
  会在启动时自动删除，见 `RELEASES.md` 0.1.5 升级须知）。
  历史上"通过子进程环境变量传 key"的写法已随 0.1.5 移除 —— 环境变量只传非敏感项。
- **启动 token 不进日志**：所有进入日志总线（含落盘的 `logs/runtime.log`）的行都会被脱敏为 `token=***`。
- `dsh.pid` 只记录 `pid` 与 `port`，不记录 URL/token。

---

## 在 arm64 上出完整 APK（qemu 转发 NDK 工具链）

**问题**：FCL 有 native CMake 构建（46 个 C/C++ 源，产出 `libfcl.so`、`libpojavexec.so` 等 12 个库）。
但 Android SDK/NDK 的构建工具链（`cmake`、`ninja`、`clang`、`ld.lld`）**只有 x86_64 版**，
而编译机是 aarch64、且 proot 下注册不了 `binfmt_misc`。直接跑 AGP 的 `externalNativeBuild`
会崩在 `configureCMakeDebug[arm64-v8a]`（CMake 被 x86_64 直接 exec → SIGILL，退出码 132）。

**解法**（已验证）：用 `qemu-x86_64-static` **透明转发整个 NDK 工具链**，并改用
**原生 arm64 的 cmake/ninja** 做配置与驱动，绕开 AGP 自己调 SDK 里 x86_64 cmake 的那一步。

### 关键点

1. **包装 NDK 工具链**：把 `${NDK}/toolchains/llvm/prebuilt/linux-x86_64/bin/` 下的
   x86_64 ELF 换成包装脚本（真二进制改名 `*.real`）：
   ```sh
   #!/bin/sh
   exec /usr/bin/qemu-x86_64-static -0 "$0" <绝对路径>/<名字>.real "$@"
   ```
   - **必须 `-0 "$0"`**：`lld` 靠 `argv[0]` 判断驱动类型（`ld.lld`/`lld-link`…）、
     `clang` 靠 `clang++` 这个名字进 C++ 模式。不给 `-0` 会报
     `lld is a generic driver` / 或全部按 C 编译。
   - **跳过符号链接**：`clang` → `clang-18`、`ld.lld` → `lld` 都是符号链接；
     只包装真文件，否则会"双重包装"导致 `clang.real` 指向脚本而 qemu 报错。
   - 用 `-0 "$0"` 还保留了完整调用路径，clang 据此解析 `InstalledDir` 找到同目录的链接器。

2. **原生 cmake/ninja**：`apt install cmake ninja-build`（这才是 aarch64 原生，不会被 qemu 拖慢）。
   配置时传 `-DCMAKE_MAKE_PROGRAM=/usr/bin/ninja`。

3. **prefab 依赖**：`CMakeLists.txt` 里 `find_package(bytehook REQUIRED CONFIG)` 来自 AGP 的 prefab。
   先把仓库跑一次到 AGP 生成 `FCL/.cxx/<variant>/<hash>/prefab/<abi>/prefab`，
   配置时加 `-DCMAKE_FIND_ROOT_PATH=<该 prefab 目录>`。
   （缺失时也可从 gradle 缓存里的 `bytehook-*` 目录手工合成 `bytehookConfig.cmake`。）

4. **补齐 `libc++_shared.so`**：`libandroidnsbypass.so` 依赖它，从
   `$NDK/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so`
   取，和编出的库一起放进 jniLibs 暂存目录。

5. **交给 AGP 打包**：临时注释 `build.gradle.kts` 里两处 `externalNativeBuild`，
   并加一句 `sourceSets.getByName("main") { jniLibs.srcDir("/tmp/fcl-jnilibs") }`，
   然后 `./gradlew --no-daemon -Darch=arm64 :FCL:assembleFordebug`。**打完记得还原 `build.gradle.kts`**。
   （当时出货通道还是 `fordebug`；现在出货走 `assembleRelease`，见本文开头与〔Windows 打包〕。）

### 实测结果（2026-09-29）

- 工具链包装：NDK bin 下 38 个真二进制被包装（符号链接保留）。
- native 配置：Clang 18.0.1 ABI 检测通过，14 秒。
- native 编译：**58 个构建步骤 43 秒完成**，产出 12 个 arm64 `.so`。
- 打包：`assembleFordebug` BUILD SUCCESSFUL，产出
  `FCL-fordebug-1.3.3.3-arm64-v8a.apk`（约 189MB，已签名）。
- 内容核验：APK 内 arm64 库 **35 个**（含此前缺失的 `libfcl.so`/`libpojavexec.so`/
  `libpojavexec_awt.so`/`libc++_shared.so`），dsh 类 **30 个**进 dex，dsh assets 全部在包内。

> 一键复现：`sh build-apk.sh`（含幂等包装、配置、编译、暂存、打包、还原）。
> 磁盘要求：构建期间约需 3~4GB 余量。
