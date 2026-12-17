<div align="center">

# HFX-Revived

**Next-Generation Multi-Rail File Transfer Engine (HybridFileXfer v4 / v4.5 Overhaul)**

通过并行聚合 **USB 内核态虚拟网卡（NCM / RNDIS）**、**现代异步多流 ADB** 与 **6 GHz / 5 GHz Wi-Fi** 等多条异构 I/O 轨道，并围绕高吞吐稳态、有界原生内存与双端无头解耦演进，榨干移动设备与 PC 之间的物理带宽极限。

[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](./LICENSE.txt)
[![CI Build](https://github.com/Skydomainedge/HFX-Revived/actions/workflows/ci.yml/badge.svg)](https://github.com/Skydomainedge/HFX-Revived/actions/workflows/ci.yml)
[![Protocol](https://img.shields.io/badge/Protocol-HFX%20v400%20%7C%20IPC%20v2-0ea5e9.svg)](#architecture)
[![Toolchain](https://img.shields.io/badge/Toolchain-Gradle%209.9.4%20%7C%20AGP%209.5.3%20%7C%20NDK%20r27d-14b8a6.svg)](#tech-chain-iteration)
[![Core Bytecode](https://img.shields.io/badge/Core-Java%208%20%28major%2052%29-orange.svg)](#monorepo-structure)
[![PC Engine](https://img.shields.io/badge/PC%20Engine-Java%2017%20%7C%20.NET%208%20Win11-6366f1.svg)](#quick-start)
[![Android](https://img.shields.io/badge/Android-API%2024%2B%20%7C%2016KB%20ELF-3ddc84.svg)](#tech-chain-iteration)
[![Forked From](https://img.shields.io/badge/Forked%20From-weixiansen574%2FHybridFileXfer-64748b.svg)](https://github.com/weixiansen574/HybridFileXfer)
[![AI Workflow](https://img.shields.io/badge/Harness%20v4.2-Gemini%204%20Neon%20%2B%20Codex-8b5cf6.svg)](#ai-collaboration-iteration)

[核心特性](#核心特性) · [技术链迭代](#tech-chain-iteration) · [架构设计](#architecture) · [当前实测](#当前阶段实测与演进目标) · [快速上手](#quick-start) · [源码构建](#build-from-source) · [未来路线与指标](#roadmap) · [AI 协作链迭代](#ai-collaboration-iteration) · [致谢与许可](#upstream-attribution--license)

</div>

---

> [!NOTE]
> **项目溯源与变更声明（GPL-3.0 Section 5a）**
>
> **HFX-Revived** 是基于 [`weixiansen574/HybridFileXfer`](https://github.com/weixiansen574/HybridFileXfer)（v3.0.0-beta，基线提交 `14e75ab`）于 **2026 年 11 月**发起的深度架构重构衍生项目（`v4` / `v4.5` 系列）。在保留上游多轨并行传输核心理念的基础上，对传输引擎、协议栈、有线高速轨、双端无头 IPC 解耦、零配置发现及现代工具链进行了系统级重写。

> [!IMPORTANT]
> **维护者自述与 AI 协作透明声明**
>
> 本人仍处于 **Vibe Coding 与工程治理学习实践阶段**，个人底层编码与大型工程管理能力有限；本项目从 `v4.0` 的单主代理 Vibe Coding，已迭代为 `v4.5` 的 **Harness Engineering v4.2 双引擎安全协作链**（[详见协作链迭代](#ai-collaboration-iteration)）。尽管仓库内置了多模块单测、字节码红线守护、独立只读代码审计与 SHA-256 校验脚本，仍可能存在极端环境下的边界缺陷，建议传输重要数据前先小规模试传校验，诚挚欢迎各位开发者通过 Issue / PR 指正与共建。

## 核心特性

- **HFX v400 高吞吐传输内核（`:core`）**
  - 修复底层部分写入（`writeFully`）风险，引入线程私有头缓冲与单次 `GatheringByteChannel`（`writev`）聚集发送；
  - 统一 `4 MB` Socket 收发缓冲与 `TCP_NODELAY`，协议升级至 `VERSION_CODE = 400`，支持单轨多并发流、`HFXD` 显式数据通道握手、`HMAC-SHA256` 会话鉴权及 `capFlags` 能力协商；
  - 接收端引入访问序 LRU 多文件句柄池（`OpenFileHandle`），缓解异构快慢轨乱序抵达导致的反复 `open / setLength / close` 抖动。
- **L1 / L2 / L3 三层解耦与双轨高速引擎（`v4.5-0` 升级）**
  - **接入许可 / 控制面 / 数据管线解耦**：握手期剥离数据轨建连与缓冲预分配（延迟分配），支持按需拉起 `adb forward`、无线环境单轨不可达结构化 `rail.degraded` 优雅降级与未提交握手 Socket 确定性清理；
  - **内核态 USB 网卡优先（`ncm*` / `usb*` / `rndis*`）**：Android 引擎一等公民识别 USB 虚拟网卡、只读探测 UDC 物理协商速率，并与 `USB_ADB` 自动互斥防止同线争抢；PC 端按最长前缀自动同网段 `bind` 源 IP，规避多网关与代理 TUN 劫持；
  - **现代 ADB 异步突发兜底**：PC `AdbManager` 自动降序探测最高版本 `adb`、进程级注入 `ADB_LIBUSB=1` / `ADB_BURST_MODE=1`（不污染系统环境变量），缺失 `delayed_ack` 时自动协商 4 并发流突破单流停等瓶颈。
- **双端无头业务内核与版本化 `v2` IPC 契约**
  - **PC 侧（`:pc-engine`）**：纯无头守护进程，零 UI/AWT/Swing 引用，通过冻结的 JSON-RPC 2.0 NDJSON 契约（**44 份黄金夹具：`6 v1 + 38 v2`**，`--ipc=stdio` Sidecar / `AF_UNIX` / Loopback + 一次性 `ipcToken`）向任意桌面壳提供服务；
  - **Android 侧（`HfxEngineService`）**：前台 `dataSync` 服务唯一持有 `HFXServer` 与 `IIOService` 生命周期，经 `IHfxEngine.aidl` 暴露同构契约，永久移除静态 `HFXServer.instance`，旋转屏幕或切后台传输零中断。
- **纯 Java 守护态 mDNS、防僵尸生命周期与 Win11 原生通知（`v4.5-0` 升级）**
  - **彻底告别 `jmdns` 线程泄漏**：以自研纯 Java 命名守护线程 **UDP 5353 `DatagramChannel` 监听器（方案 B）** 替代 `jmdns:3.5.9`，零非守护线程残留且对 Windows `dnscache` 共存冲突提供可观测降级；
  - **两阶段有界关闭 + 原子 Win32 Job Object**：核心落地 `BoundedShutdownCoordinator`（Phase 1 ≤1000 ms + Phase 2 ≤2000 ms，总退场 **≤3.5s**，彻底移除 `System.exit(0)` 依赖）；C# `.NET 8` `HybridFileXferLauncher` 升级 **`CREATE_SUSPENDED` → `AssignProcessToJobObject` → `ResumeThread`** 原子进程树托管（强杀宿主 **≤5s** 零端口/JAR 独占锁残留，且**严禁连坐系统共享 `adb.exe`**）；
  - **图片式 PNG QR 与离线扫码**：纯 Java 零 AWT 生成 **480×480 24-bit RGB PNG** 配合 Win11 原生 Toast（严守无 `placement="hero"`、`hint-crop="none"` 防裁切规范），Android 端内置零 GMS 离线 **CameraX 1.7.0 + ZXing** 扫码与防火墙 `pair_ack` 反向兜底。

---

<a id="tech-chain-iteration"></a>
## 开发技术链迭代（`v4.0` → `v4.5-0`）

当前 `v4.5-0` 底座已在本地完成 **M-0a / M-0b / M-0c** 三阶段闭环（基线提交 `56dfdb6`，**12/12 本地全绿门禁、`125/125` JUnit PASS、16 KB AVD 实机级 `dlopen` PASS**，待通过 PR 合入 `main` 并触发云端 CI 转正）：

| 维度 | `v4.0.0-alpha.4`（`8df56cb`） | `v4.5-0` 现代底座（`56dfdb6`，本地已验收） | 关键工程价值 |
|---|---|---|---|
| **构建工具链** | Gradle 8 / Groovy DSL / NDK `26.1` | **Gradle `9.9.4`**（含 `distributionSha256Sum`）+ **AGP `9.5.3`** + **Shadow `9.6.1`** + Kotlin DSL & `libs.versions.toml` | 现代化构建栈、供应链 SHA-256 校验锁死、全模块声明式依赖目录 |
| **JDK 与字节码分层** | 混合 Java 8/17，缺少全栈版本锁 | **JDK 21 构建**；`:core` 强制 **Java 8（`major 52`）**；`:pc-*` Java 17；`:android` Java 21 经 D8 降糖兼容 `minSdk 24` | 兼顾核心极致兼容与现代语言/工具链特性，字节码红线 CI 硬守护 |
| **Android 15+ 16 KB ELF** | 未做 16 KB 页对齐 | **NDK `27.3.13750724 (r27d)`** + `-Wl,-z,max-page-size=16384` + **CameraX `1.7.0`**；全 ABI **12/12 `.so` `p_align=0x4000`** + `zipalign -P 16` + 16 KB AVD `3/3 .so dlopen` 实绿（`targetSdk=34` 隔离 API 35 FGS 变更） | 彻底满足 Android 15/16 16 KB 页大小硬性准入 |
| **提权与日志供应链** | 遗留 GPL `rikka/sui/util`、多日志绑定隐患 | 剥离 GPL 模块，引入 **MIT `XiaoTong6666/Shizuku-API 13.1.6`** + **Apache-2.0 `libsu 6.0.0`**；Shadow JAR 唯一 **SLF4J `2.0.7`**（写 `stderr`，零污染 `stdout` NDJSON） | 许可证 100% 合规，彻底消除 `stdout` 协议流污染 |
| **发现与关闭生命周期** | `jmdns:3.5.9` 非守护线程泄漏、`System.exit(0)` 兜底 | **方案 B 纯 Java 守护线程 UDP 5353 mDNS** + **`BoundedShutdownCoordinator`（≤3.5s）** + 无 `System.exit(0)` 零非守护线程自然退场 | 消灭后台僵尸线程与退出卡死 |
| **Windows 进程安全网** | 启动后绑定 Job Object 存在瞬态竞态 | Win32 **`CREATE_SUSPENDED` 原子 Job Object 绑定** + `scripts/verify_life01_windows.ps1` + `.github/workflows/ci.yml` `windows-latest` 强杀 ≤5s 端口重绑/JAR 零锁/共享 `adb.exe` 存活门禁 | 宿主被任务管理器强杀也能原子清理子进程树且不误杀系统 `adb.exe` |
| **格式与代码治理** | 基础 Checkstyle | `.gitattributes` / `.editorconfig` / Checkstyle / `ast-grep` / `.github/scripts/check_format_and_governance.py` + 本地 `pre-commit` LF 守卫 | 杜绝 Windows CRLF 污染、禁止静默违规与非法跨层导入 |

---

<a id="当前阶段实测与演进目标"></a>
## 当前阶段实测与演进目标

| 阶段指标 | 当前基线 / 实测情况 | 说明 |
|---|---|---|
| **既有端到端多轨聚合实测** | **~434 MB/s**（6 GHz Wi-Fi + USB 多轨聚合，`v4.0` 基线） | 相比旧版有线单流 ADB 停等（~40–50 MB/s）实现数量级跨越 |
| **既有测试环境瓶颈** | **受限于既有 2.5GbE 有线网卡** | 434 MB/s 仅为前期硬件条件下的阶段性成绩，**并非引擎最终上限** |
| **下一阶段硬件与稳态目标** | **5GbE / 10GbE 回程 + Wi-Fi 7 MLO + 慢盘/缓外抗抖动稳态** | 从单纯追求峰值跑分升级为“高聚合带宽 + 低吞吐方差 + 零脏页悬崖停顿 + 有界原生内存” |

> [!TIP]
> 仓库提供全套开箱即用校验脚本：流式 SHA-256 校验（[`scripts/verify-transfer-sha256.bat`](./scripts/verify-transfer-sha256.bat)）、16 KB ELF 与对齐校验（[`scripts/verify_apk_16kb.py`](./scripts/verify_apk_16kb.py)）、许可证合规校验（[`scripts/verify_m0a_licenses.py`](./scripts/verify_m0a_licenses.py)）以及 Windows `LIFE-01` 强杀零残留集成门禁（[`scripts/verify_life01_windows.ps1`](./scripts/verify_life01_windows.ps1)）。

---

<a id="architecture"></a>
## 架构设计与模块分层

通过 Gradle 多模块依赖关系与自动化字节码守护测试，从**编译期**杜绝传输业务内核反向依赖任何 UI / Console / View 框架：

```mermaid
flowchart TB
    subgraph PC["PC 侧 (Headless Engine + Thin Shell / Future UI)"]
        PC_HOST["Win11 原生 Toast 宿主 (HybridFileXferLauncher)\n原子 CREATE_SUSPENDED Win32 Job Object / :pc-shell / 未来桌面壳"]
        PC_IPC{{"JSON-RPC 2.0 over NDJSON (v1+v2, 44 黄金夹具)\nstdio / AF_UNIX / Loopback+Token"}}
        PC_ENG[":pc-engine 无头内核\nAdbManager · NicSelector · 方案 B UDP mDNS · PairingServer · 480px PNG QR"]
        PC_HOST --> PC_IPC --> PC_ENG
    end

    subgraph MOB["Android 侧 (Foreground Service + Thin UI / Future UI)"]
        MOB_UI["极薄 UI 壳 (MainActivity · QrScanActivity · TransferActivity)\n离线 CameraX 1.7.0 + ZXing / 未来 Compose 壳"]
        MOB_IPC{{"IHfxEngine.aidl + IHfxEngineCallback.aidl\n(L1/L2/L3 解耦会话契约)"}}
        MOB_ENG["HfxEngineService 前台无头服务\nHfxEngineController · UsbNicAdvisor · NsdAdvertiser · PairClient · TrustedPcStore"]
        MOB_UI --> MOB_IPC --> MOB_ENG
    end

    CORE[":core 纯 Java 8 (major 52) 共享传输内核\nHFX v400 · DataByteChannel(writev) · LRU WriteFileCall · BoundedShutdownCoordinator · IPC v2 DTO"]
    PC_ENG --> CORE
    MOB_ENG --> CORE
```

<a id="monorepo-structure"></a>
### Monorepo 模块结构

| 模块 / 目录 | 语言与字节码基线 | 职责边界 |
|---|---|---|
| `:core` | Java 8（`major 52`） | 双端唯一共享传输引擎、HFX v400 协议、HMAC/配对编解码、`BoundedShutdownCoordinator`、统一 IPC `v1`/`v2` DTO（严格零 `java.time` / Android / UI / `PrintStream`） |
| `:pc-engine` | Java 17 | PC 无头传输引擎守护进程（方案 B UDP mDNS + 唯一 SLF4J `2.0.7`），产出 `hfx-engine-*.jar`（零 AWT / Swing / Android / 业务 `PrintStream`） |
| `:pc-shell` | Java 17 | 极薄 CLI 壳与轻量 Win11 Toast 兜底，100% 向后兼容 `-c adb` / `-c <ip>`，产出 `hfx-shell-*.jar` |
| `HybridFileXferLauncher` | C# / `.NET 8`（Win11） | 原生 WinRT Toast 宿主（`--ipc=stdio`），负责原子 Win32 Job Object 托管、无裁切 QR 展示与配对自动撤回（`-warnaserror` 零警告） |
| `:android` | Java 21 源码（D8 兼容 API 24+）+ JNI C++（NDK `r27d` 16 KB ELF） | `engine/` 无头前台服务层（零 UI / `PrintStream` 字节码守护、禁静态 `HFXServer.instance`）+ 极薄展示壳与离线 CameraX `1.7.0`/ZXing 扫码页 |
| `scripts/` | Batch / PowerShell / Python | Windows 一键启动脚本、SHA-256 校验器、16 KB ELF / 许可证 / `LIFE-01` 强杀门禁脚本 |

---

<a id="quick-start"></a>
## 快速上手

### 环境要求
- **PC 端**：Windows 10/11（或 Linux/macOS 使用纯 Java CLI）、**JDK 21**（运行最低 JDK 17+）；使用 Win11 原生 Toast 宿主需 `.NET 8` 运行时。
- **Android 端**：Android 7.0+（API 24+，完整支持 Android 15/16 16 KB 页大小设备）；访问 `/Android/data` 等受限目录可选配合 [Shizuku](https://shizuku.rikka.app/) 或 Root 管理器（`v4.5-a2` 将落地纯数据驱动直连通道）。

### 方式一：零配置自动发现与 Win11 通知扫码绑定（推荐）

1. 在手机端安装 `android-debug.apk`（或 R8 签名发布包）并授予文件读写权限。
2. PC 端双击 [`scripts/start-auto-pair.bat`](./scripts/start-auto-pair.bat)：
   - **首次绑定**：输入 `pair` 回车 → Windows 11 右下角弹出内联 **480×480 无裁切二维码**通知（支持「放大查看」与「取消」）；
   - **手机扫码**：点击手机主页顶部扫码图标 → 对准电脑二维码 → 识别后动效反馈约 1 秒并自动返回、拉起服务并建立 HMAC 加密多轨连接（若 Windows 防火墙拦截 `:5741`，自动切换 mDNS `pair_ack` 反向兜底）；
   - **二次使用**：手机点击「启动服务器并等待连接」，PC 双击 `start-auto-pair.bat` 直接回车 → 方案 B UDP mDNS `<1s` 自动发现已信任设备并免扫码秒连。

### 方式二：快捷脚本与经典 CLI（100% 向后兼容）

| 场景 | Windows 一键脚本 | 等价命令行 |
|---|---|---|
| **自动发现 / 首次扫码** | `scripts/start-auto-pair.bat` | `HybridFileXferLauncher.exe [--pair]` 或 `java -jar hfx-shell.jar --auto` |
| **ADB 极速有线轨** | `scripts/start-adb-turbo.bat` | `java -jar hfx-shell.jar -c adb [-s <serial>] [--adb-streams=4]` |
| **USB 网卡 / Wi-Fi 直连** | `scripts/start-usb-nic-or-ip.bat` | `java -jar hfx-shell.jar -c <phone-ip> [-d <dir>]` |
| **无头引擎 IPC 守护** | `scripts/start-engine-ipc.bat` | `java -jar hfx-engine.jar --ipc=tcp://127.0.0.1:0` |
| **测速造数 & SHA-256 校验** | `scripts/verify-transfer-sha256.bat` | 详见 [`scripts/README_TESTING_GUIDE.md`](./scripts/README_TESTING_GUIDE.md) |

<details>
<summary><b>展开查看完整 CLI 参数与 JSON-RPC 2.0 本地 IPC 契约速查</b></summary>

#### PC CLI 参数（`hfx-shell-*.jar`）
```text
--auto                 自动 mDNS 发现已信任设备，未发现则推送 PNG QR 通知
--pair                 立即生成 480x480 PNG QR 并推送 Win11 通知
--no-toast             禁用 Win11 通知弹窗（仅输出 PNG 绝对路径）
-c, --connect=ADDR     adb 或手机网卡 IP（向后兼容旧版脚本）
-s, --device=SERIAL    多台 ADB 设备时指定序列号
-d, --dir=DIR          可选默认目录元数据（文件管理首屏默认展示盘符根目录 /）
--adb-path=PATH        指定额外的 adb 可执行文件路径
--adb-legacy           关闭进程级 ADB_LIBUSB / ADB_BURST_MODE 注入（便于对比测速）
--adb-streams=1..8     覆盖 USB_ADB 并发流数
--no-auto-bind         关闭同网段自动源 IP 绑定
```

#### 双端统一 IPC 命令与事件（`:core/ipc` · `v1` + `v2`）
- **核心命令**：`engine.get_snapshot`、`engine.refresh_nics`、`engine.shutdown`、`pair.start_qr`、`pair.cancel`、`pair.submit_qr_uri`、`peers.list`、`peers.remove`、`server.start`、`server.stop`、`session.connect`、`session.disconnect`、`fs.list`、`fs.mkdir`、`fs.delete`、`transfer.start`、`transfer.cancel`、`policy.get_view`、`policy.update`、`policy.emergency_rollback`、`diag.get_events`、`diag.export_sanitized`、`quick_paths.put_bookmark`、`quick_paths.remove_bookmark`
- **推送事件**：`pair.qr_ready`、`pair.succeeded`、`pair.failed`、`pair.expired`、`mdns.peer_discovered`、`mdns.peer_lost`、`session.state_changed`、`rail.status`、`rail.degraded`、`rail.conflict_resolved`、`adb.version_warning`、`diagnostic.warning`、`diag.events_available`、`transfer.progress`、`transfer.completed`、`transfer.error`

</details>

---

<a id="build-from-source"></a>
## 源码构建与测试

在仓库根目录执行全量测试、产物构建与关键治理校验（需本机配置 **JDK 21**、Android SDK `compileSdk 36` / **NDK `27.3.13750724`** / CMake `3.22.1` 与 `.NET 8 SDK`）：

```powershell
# 1. 全量单元测试 + 无头引擎/薄壳 Fat JAR + Android Debug APK
.\gradlew.bat :core:test :pc-engine:test :pc-engine:shadowJar :pc-shell:test :pc-shell:shadowJar :android:testDebugUnitTest :android:assembleDebug --no-daemon

# 2. 编译 Windows 11 原生 Toast 宿主（Release，-warnaserror）并运行双自检
dotnet build HybridFileXferLauncher\HybridFileXferLauncher.csproj -c Release
.\HybridFileXferLauncher\bin\Release\net8.0-windows10.0.19041.0\HybridFileXferLauncher.exe --verify-toast-xml
.\HybridFileXferLauncher\bin\Release\net8.0-windows10.0.19041.0\HybridFileXferLauncher.exe --verify-job-object

# 3. 运行 16 KB ELF、许可证合规与 Windows LIFE-01 强杀零残留门禁
python scripts\verify_apk_16kb.py HybridFileXfer-Android\app\build\outputs\apk\debug\android-debug.apk
python scripts\verify_m0a_licenses.py
pwsh -File scripts\verify_life01_windows.ps1
```

构建产物默认输出至：
- `pc-engine/build/libs/hfx-engine-4.0.0-SNAPSHOT.jar`
- `pc-shell/build/libs/hfx-shell-4.0.0-SNAPSHOT.jar`
- `HybridFileXferLauncher/bin/Release/net8.0-windows10.0.19041.0/HybridFileXferLauncher.exe`
- `HybridFileXfer-Android/app/build/outputs/apk/debug/android-debug.apk`

---

<a id="roadmap"></a>
## 未来开发路线与量化指标（Roadmap & Hard Gates）

### 已完成里程碑
- [x] **M1–M4（`v4.0.0-alpha.1`–`alpha.4`）**：Monorepo 统一、HFX v400 多流与 HMAC 协议、LRU 句柄池、PC `AdbManager` 与同网段源 IP 绑定、双端无头 IPC 剥离、480×480 PNG QR、Win11 Toast 与离线扫码框；
- [x] **`v4.5-0` 现代工具链与防僵尸底座（`M-0a` @ `83ca8d4` → `M-0b` @ `9a81e40` → `M-0c` @ `56dfdb6`，本地 12/12 Gate 验收通过，待 PR 合入 `main`）**：Gradle `9.9.4` / AGP `9.5.3` / Shadow `9.6.1` / 16 KB ELF / MIT `Shizuku-API 13.1.6` + `libsu 6.0.0` / 单 SLF4J `2.0.7` / `v2` IPC 44 份黄金夹具 / L1-L2-L3 解耦 / 方案 B 纯 Java mDNS / `BoundedShutdownCoordinator` ≤3.5s / Win32 `CREATE_SUSPENDED` 原子 Job Object 与 Windows `LIFE-01` 门禁。

### 下一阶段多期 RFC 演进规划（拒绝机械按行数硬切，坚持稳态优先 + 热路径保护）

经过深度静态只读审计，原单期 `v4.5-a` 已拆分为 **Stage 0 + 三期独立可回滚 RFC（`v4.5-a1` / `v4.5-a2` / `v4.5-a3`）**，再衔接到 `v4.5-b` 与 `v5.0`：

- [ ] **Stage 0 · 动工前置基线与门禁固化（进行中，零生产代码改动）**
  - 在 `56dfdb6` 上落盘机读基准快照（`B01–B10`），除常规热点/GC/冷启外，新增 **1s 滑动窗口吞吐方差与最大零吞吐停顿 `max_stall_ms`**、**慢盘/缓外掉速限速注入**、**异构快慢轨与单轨断连注入** 以及 **10,000 小文件耗时归因剖析**（量化决定后续是否需要流式小文件批处理通道，门槛 `>40%`）；同步修复 Android Instrumentation 错包名以激活 `CI-L2`。
- [ ] **`RFC_v4.5-a1` · 引擎稳态底座、高速多轨数据面契约、事件隔离与理性内聚**
  - **双层零拷贝与慢盘自适应降级**：第一层强制应用层池化 Direct/Native 句柄复用并消除每块路径编码与收端 8 次原始读；第二层在单写者 `WriteFileCall` 内落地 `DiskWriteStrategy`（默认 `FAST_SEQUENTIAL_BIASED` 连续块优先且零 `fsync` 损耗；检测到机械盘/SMR/缓外 SSD/FUSE 尾延迟飙升时自动切入 `SLOW_MEDIA_COALESCED`，收敛打开句柄至 `1–2`、在池内 `≤25%` 窗口做连续聚合写并按 32–64 MiB 受控 `force(false)` 抗脏页悬崖；内核 `transferTo`/SAF 留接缝不强上）；
  - **端到端有界原生背压锚点**：将原生缓冲账本升级为 `NativeBufferLedger`（钳制对端缓冲上限、部分 OOM 全回滚、JNI C++ 防双释放登记表、有界元数据许可、`acquireLease` `<1 ms` 响应取消/代际切换，严格分离关闭返回与 `inFlight == 0` 静默释放）；
  - **三平面硬隔离与 128 KiB 完帧黑匣子**：控制 Socket 独立低延迟调优（`64 KiB` + `TCP_NODELAY`，脱离 4 MiB 数据策略）；`TransferConnection` 改无锁计数；引入双车道有界异步事件派发（进度覆盖合并，状态/终态队列封顶防慢消费者反压）；常量时间循环数组诊断环 + 引号 JSON / `hfx-pair://` 全字段脱敏 + 外层完整 JSON-RPC 帧硬保 `≤131,072 B`；
  - **无阻塞完整性与多轨预留接缝**：`WriteFileCall` 改单写者无锁块覆盖位图（严拒重复块/缺块 EOF/消失源文件）+ 每轨 SPSC 队列消除全局粗锁与队头阻塞；闭合双端代际守卫、Android 非主锁绑定与 ADB 闭合事务；预留 `BlockDispatchSource`、`RailHealthSupervisor`、`DuplicateBlockPolicy` 三大轻接缝；`≤600 LOC` 降格为评审信号，豁免核心热路径与 6 处内聚状态机。
- [ ] **`RFC_v4.5-a2` · 数据驱动型提权与策略管线（`G2`）**
  - 落地 **3 个零冗余薄执行通道**（`LocalAppChannel`、`DirectRootChannel` 真实 `libsu RootService` 零 `rikka.shizuku.*` 引用、单一 `ShizukuSuiBridgeChannel` 统一承载 Shizuku 与 `XiaoTong6666/Sui` 实时 Binder Handoff）× 运行态身份事实快照 × 声明式原子能力规则表（彻底废除业务侧 `if (tier ...)` 硬编码，严禁诱导 Sui `ADB Root`）；落地在途高权句柄安全撤销、双时钟 `≤1.5s` 状态报告与真实应用态白盒策略/回滚。
- [ ] **`RFC_v4.5-a3` · 全链路代理防劫持与无头重连体验闭环（`NET-VPN-01` + `UX-01`）**
  - 全入口拒绝 FakeIP（`198.18.0.0/15`）并显式化源 IP 绑定降级策略、补齐动态 USB 网卡热插拔重枚举；落地 PC 无头受控退避重连状态机（严格区分用户停服与异常断连）、Android `MainActivity singleTop + onResume` 快照重同步、活跃 `CONNECTED` 态诊断条、`TransferActivity` 快捷路径栏及分页/UI 任务生命周期修复。
- [ ] **`v4.5-b` · 物理链路极限、透明代理深治、Root 零挂载基座与调度演进**
  - USB 极限（MTP / RNDIS / CDC-NCM / `adb over NCM`）与 Wi-Fi 7 MLO 全链路实测归因；透明代理（eBPF / `TPROXY` / `nftables`）与隐藏态 VPN 治理；Root 零挂载运行态平行调优（`pipe EOF`/`pidfd` 看门狗 + `tmpfs` ≤5s 无痕回滚，**永久禁碰 `L3-D` KPM/`.ko`**）；`targetSdk 35` FGS `onTimeout()` 与 Edge-to-Edge 合规；基于 `a1` 接缝落地抗 Straggler 尾部重派、单轨断连会话存活及（视 `B10 >40%` 实测决定）流式小文件批处理。
- [ ] **`v5.0` · 下一代传输引擎与现代跨端 UI 壳**
  - 断点续传与原地整片整合（Chunk Bitmap/Journal + `.hfxpart` 原子 `rename`）、现代跨端桌面/移动 UI 壳，以及全平台 OS 内核级进程树托管准入红线（Win32 Job Object / Linux `PDEATHSIG` / macOS `kqueue`）。

### 核心量化验收指标与 6 条全局硬红线（`ALL_6_ENFORCED`）

| 门禁类别 | 核心量化阈值 | 当前状态 |
|---|---|---|
| **架构与供应链红线** | `:core` 100% Java 8 `major 52`（零 `java.time`/UI/`PrintStream`）；Shadow JAR 单 SLF4J `2.0.7`；12/12 `.so` 16 KB ELF；零 GPL 侵入；Win11 Toast 禁 `placement="hero"`；零 `L3-D` KPM | **`v4.5-0` 本地全绿**（持续强制） |
| **生命周期与防僵尸** | 非守护线程增量 `= 0`；取消终态 **≤2.5s**；有界关闭返回 **≤3.5s**（独立验证静默释放）；Windows 强杀宿主 **≤5s** 进程树/端口/JAR 锁归零且共享 `adb.exe` 存活 | **`v4.5-0` 退场/强杀已验**；取消静默归 `a1` 深化 |
| **吞吐与稳态曲线** | 纯内聚改动持续大文件与小文件吞吐 **≥97%** 基线（单配置 ≥95%）；记录 1s 窗口 `CV`、最低谷值与最大零吞吐停顿 `max_stall_ms` 严禁劣化 | `Stage 0` 基线采集中 → `a1` 强约束 |
| **热路径、内存与背压** | 传输内循环诊断 **`0 B/block`**；纯拆解 **`0` 新增每帧分配**；1,000 轮循环 + 慢盘注入后 JNI 未释放严格 **`= 0`**、**`0` 双释放**、峰值受全局账本封顶 | `a1` Stage 1–3 硬门禁 |
| **事件与诊断黑匣子** | 慢消费者下事件生产 `p99 ≤100 μs`（max ≤1 ms）；通知 `≤10/s`；**完整 Gson JSON-RPC 导出帧 ≤131,072 B**、零密钥/QR URI 泄露且分页游标必前进 | `a1` Stage 2 硬门禁 |

---

<a id="ai-collaboration-iteration"></a>
## AI 工程协作链迭代（Vibe Coding → Harness Engineering v4.2）

为克服单窗口 Vibe Coding 在大型跨端重构中常见的上下文衰减、自改自测失真与构建/格式漂移问题，本项目的 AI 研发流水线已完成两代演进：

| 演进代际 | 适用版本 | 协作模式与工程护栏 |
|---|---|---|
| **第一代 · 单窗口 Vibe Coding** | `v4.0`（M1–M4） | **Google Antigravity + Gemini 4 Neon (XHigh)** 单主代理包办需求、架构、编码、单测与排障；速度快，但在超长重构中易出现上下文污染与验证边界漂移 |
| **第二代 · Harness Engineering v4.2（Safe-Mode 双引擎安全协作链）** | `v4.5-0` 及后续全系 | **角色机械隔离 + 0-Token 确定性护栏 + 独立只读审计**：<br>1. **Native Gemini 4 Neon（Coordinator / Docs 专属）**：仅负责人类对齐、RFC/Taskpack 拆解、紧凑 `spec.md` + `acceptance.json` 与人读文档；由 PreToolUse 钩子机械禁止直写业务/测试代码与直跑构建；<br>2. **独立 Codex CLI Workers（`gpt-6.1-sol`，按次关闭闲置 MCP、严控 `--owned-paths`）**：`probe`（只读核查真实 `file:line`）→ `implementer`（在限定路径内完成编码+正负向单测+验证闭环）→ **`auditor`（全新线程 + OS `read-only` 沙箱独立审阅 `git diff -w`、边界对称性与 6 条全局红线）**；<br>3. **0-Token 确定性脚手架与熔断机**：以 Python 工具链承担预检（Preflight）、有界符号读取、12 项聚合验证（`hfx_verify`）、日志裁剪、36 指标防漂移台账及只读锁；内置 `exit 6`（前提反驳，零改业务文件即退回）与 `exit 7`（连续 2 轮审计驳回自动暂停交人工重审 Spec） |

> **协作原则**：所有版本进度与数据严格区分“已本地/CI 实证”与“设计规划中”，严禁将静态代码推理或未执行的压测包装为实测结论；涉及远端 `git push`、正式发版标签与 GitHub Release 发布的操作永久保留给人类维护者经 PR 与云端干净环境 CI 完成。

---

## 参与贡献

欢迎通过 Issue 反馈问题与跨端性能实测数据，更欢迎有经验的开发者直接提交 Pull Request 协助审阅与优化代码。所有 PR 均须基于独立特性/修复分支提交至 `main`，并确保全量 Gradle 单测、字节码分层守卫、格式化治理与 `.NET 8` 构建门禁全部通过（详见 [CONTRIBUTING.md](./CONTRIBUTING.md) 与 [AGENTS.md](./AGENTS.md)）。

---

<a id="upstream-attribution--license"></a>
## 致谢与开源协议

### 上游溯源与致谢
- 衷心感谢原项目作者 [**weixiansen574**](https://github.com/weixiansen574) 创建并开源 [`HybridFileXfer`](https://github.com/weixiansen574/HybridFileXfer)，奠定了多轨异构文件传输的核心思路与最初的双端实现。
- 感谢以下优秀开源项目提供的底层能力：[XiaoTong6666/Shizuku-API](https://github.com/XiaoTong6666/Shizuku-API)（MIT）与原版 [Shizuku](https://github.com/RikkaApps/Shizuku)、[topjohnwu/libsu](https://github.com/topjohnwu/libsu)（Apache-2.0）、[ZXing](https://github.com/zxing/zxing)、[SLF4J](https://www.slf4j.org/)、[AndroidX CameraX](https://developer.android.com/training/camerax)、[Gson](https://github.com/google/gson)、[Windows Community Toolkit](https://github.com/CommunityToolkit/WindowsCommunityToolkit)，以及 `v4.0` 早期阶段使用过的 [JmDNS](https://github.com/jmdns/jmdns)。

### 许可证
本项目整体遵循 **GNU General Public License v3.0 (GPL-3.0)** 开源协议，完整协议条款请参阅 [LICENSE.txt](./LICENSE.txt)。基于本项目的任何修改与再分发须遵守 GPL-3.0 协议要求，保留原版权声明、变更说明与完整源代码获取途径。
