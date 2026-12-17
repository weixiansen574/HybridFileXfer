## 1. 变更摘要与关联 Issue
<!-- 请简明说明本次 PR 解决的问题、改动动机与核心实现；PR 标题必须遵循 Conventional Commits（如 feat(core): ... / fix(transport): ... / refactor(pc-engine): ...） -->

- 关联 Issue / 专题指标（如有）：`#` / `CQ-xx` / `DECOUP-xx`
- 核心变更说明：

---

## 2. 变更所属模块（按解耦边界勾选）
- [ ] `:core`（共享传输内核 / HFX v400 协议 / 统一 IPC DTO）
- [ ] `:pc-engine`（PC 无头业务内核：`adb` / `discovery` / `ipc` / `transport` / `jdkcore`）
- [ ] `:pc-shell`（PC 极薄 CLI 壳）
- [ ] `HybridFileXferLauncher`（Win11 .NET 8 原生 Toast 与 Job Object 宿主）
- [ ] `:android (engine)`（Android 无头前台服务 `engine/` 层）
- [ ] `:android (ui / native / legacy)`（Android UI 壳 / JNI `cpp/` / AIDL / 旧直连迁移）
- [ ] `scripts/`（Windows 启动与 SHA-256 校验脚本）
- [ ] `.github/` · 构建配置 · 工程治理文档

---

## 3. 解耦影响评估（必填）
> 请如实评估本次改动对模块边界与跨端契约的影响，防止隐式耦合回流。

- **是否跨越多个核心模块？**
  - [ ] 否（单模块内聚变更）
  - [ ] 是（请说明为何必须跨模块修改，以及为何不能拆分为独立 PR）：
- **是否引入新的跨模块依赖（如修改 `build.gradle` 依赖方向或新增第三方库）？**
  - [ ] 否
  - [ ] 是（请说明依赖方向合规性及新依赖的非守护线程退出影响）：
- **是否触及跨端契约（`:core/ipc`、`:core/protocol` 或 `IHfxEngine.aidl`）？**
  - [ ] 否
  - [ ] 是（请说明向后兼容策略，或版本协商位）：
- **架构红线自查（逐项确认未违背）**：
  - [ ] `:core` 保持 Java 8（major 52），零 Android / AWT / Swing / `PrintStream` 引用
  - [ ] `:pc-engine` 保持零 AWT / Swing / Android / 业务 `PrintStream` 引用
  - [ ] Android `engine/` 保持零 UI / `PrintStream` 引用，且永久零静态 `HFXServer.instance`
  - [ ] Win11 Toast 严禁 `placement="hero"`；Sidecar/子进程改动遵守 Win32 Job Object 与有界退出零残留红线

---

## 4. 本地与 CI 校验清单
- [ ] PR 标题符合 Conventional Commits（`feat/fix/refactor/perf/test/docs/build/ci/chore(scope): subject`）
- [ ] 已在本地运行受影响模块的单元测试与构建校验：
  - Gradle 全量校验：`.\gradlew.bat :core:test :pc-engine:test :pc-engine:shadowJar :pc-shell:test :pc-shell:shadowJar :android:testDebugUnitTest :android:assembleDebug --no-daemon`
  - Launcher 校验：`dotnet build HybridFileXferLauncher\HybridFileXferLauncher.csproj -c Release -warnaserror` + `--verify-toast-xml` + `--verify-job-object`
- [ ] 未在提交中混入私钥/Keystore、`local.properties` 或未授权二进制产物（`*.apk` / `*.exe` / `*.dll` / `*.jar`）
- [ ] 确认本次变更不通过本地绕过手段发版（发版统一经合入 `main` 后打语义化 Tag 交由 `github-actions[bot]` 云端执行）
