# Contributing & Engineering Governance Guide

感谢参与 **HFX-Revived**（HybridFileXfer v4+）的迭代与代码治理。为保障多模块解耦边界清晰、CI 质量门禁有效与发版产物可信，所有人类贡献者与 AI 协作代理均须遵循以下协作规范。

---

## 1. 分支模型与提交红线

- **受保护主分支**：`main` 为唯一受保护发布基线，**严禁直接向 `main` 推送提交**，所有变更必须通过 Pull Request 合入。
- **分支命名规范**：
  - `feat/<scope>-<topic>`：新特性
  - `fix/<scope>-<topic>`：缺陷修复
  - `refactor/<scope>-<topic>`：模块解耦与架构重构
  - `chore/<topic>` / `ci/<topic>` / `docs/<topic>`：工程治理、CI/CD 与文档
- **严禁绕过检查与破坏历史**：
  - 严禁使用 `git push --no-verify` 绕过校验钩子；
  - 严禁对 `main` 或已发布的 `v*.*.*` 标签执行 `git push --force` / `--force-with-lease` 或删除操作；
  - 严禁向 `upstream`（原上游仓库只读远端）执行推送。
- **PR 标题规范（Conventional Commits，CI 强校验）**：
  - 格式：`<type>(<scope>): <subject>` 或 `<type>: <subject>`
  - 允许 `type`：`feat`、`fix`、`refactor`、`perf`、`test`、`docs`、`build`、`ci`、`chore`、`revert`、`style`
  - 推荐 `scope`：`core`、`pc-engine`、`pc-shell`、`android`、`android-engine`、`android-ui`、`launcher`、`ipc`、`protocol`、`transport`、`discovery`、`adb`、`net`、`scripts`、`ci`、`deps`、`docs`、`release`、`governance`
  - 示例：`refactor(pc-engine): extract session coordinator from PcEngineRuntime`

---

## 2. 模块解耦边界与架构红线

提交 PR 时应尽量保持单模块内聚，并在 PR 模板中如实填写《解耦影响评估》：

| 模块 | 允许依赖方向 | 强制架构红线（由单测 + CI 双重守卫） |
|---|---|---|
| `:core` | 无内部模块依赖 | 强制 Java 8（major 52）；零 `android.*` / `java.awt.*` / `javax.swing.*` / `PrintStream` |
| `:pc-engine` | 仅 `:core` | 零 `android.*` / `java.awt.*` / `javax.swing.*` / 业务 `PrintStream`；有界关闭零僵尸进程 |
| `:pc-shell` | 仅 `:pc-engine` | 仅保留 CLI 解析与极薄交互壳 |
| `:android` (`engine/`) | 仅 `:core` | 零 `Activity`/`View`/`Widget`/`Toast`/`RecyclerView`/`PrintStream`；永久禁止静态 `HFXServer.instance` |
| `HybridFileXferLauncher` | 通过 `--ipc=stdio` 与引擎通信 | `.NET 8` Release 0 警告（`-warnaserror`）；严禁 Toast `placement="hero"`；必须通过 `--verify-toast-xml` 与 `--verify-job-object` |

---

## 3. 提交 PR 前的本地校验命令

请在发起 PR 前在仓库根目录（`HybridFileXfer/`）执行与本次改动对应的本地验证：

```powershell
# 1. 一键本地格式校验与工程治理审计（YAML / Java / XML / 脚本 / .NET 风格与分析器 / Release 模板）
pwsh -File .github\scripts\check-format.ps1

# 2. Gradle 全量单元测试与核心产物构建（含字节码架构红线守护）
.\gradlew.bat :core:test :pc-engine:test :pc-engine:shadowJar :pc-shell:test :pc-shell:shadowJar :android:testDebugUnitTest :android:assembleDebug --no-daemon

# 3. Win11 Launcher 零警告 Release 构建与双红线自检
dotnet build HybridFileXferLauncher\HybridFileXferLauncher.csproj -c Release -warnaserror
.\HybridFileXferLauncher\bin\Release\net8.0-windows10.0.19041.0\HybridFileXferLauncher.exe --verify-toast-xml
.\HybridFileXferLauncher\bin\Release\net8.0-windows10.0.19041.0\HybridFileXferLauncher.exe --verify-job-object
```

---

## 4. 受控发版流程（严禁本地手动发版）

本项目彻底收回本地手动发版权限，**严禁在本地执行 `gh release create` 或手动上传未经云端 CI 校验的 APK / JAR / EXE / ZIP 产物**。

唯一合法的版本发布闭环如下：
1. **合入受检 PR**：所有拟发版变更通过 PR 合并至 `main`，且 `CI / Required Gate`、`CI / Lint & Security Audit`、`PR Governance / Semantic Title` 全部绿灯。
2. **演练验证（推荐）**：在 GitHub Actions 页面手动触发 `Release` 工作流（`workflow_dispatch`），保持 `dry_run = true` 执行云端洁净室验证、产物打包与 `SHA256SUMS.txt` 核验。
3. **在主分支打语义化标签并推送**：
   ```powershell
   git checkout main
   git pull --ff-only origin main
   git tag -a v4.0.0-alpha.5 -m "Release v4.0.0-alpha.5"
   git push origin v4.0.0-alpha.5
   ```
4. **移交 `github-actions[bot]` 云端构建**：`.github/workflows/release.yml` 自动完成 Linux + Windows 洁净室全量编译、单测、Launcher 双自检、APK 签名政策校验、PC 包组装、`SHA256SUMS.txt` 生成与反验，并基于 `.github/RELEASE_TEMPLATES/{RELEASE,PRERELEASE}_TEMPLATE.md`（及可选的 `docs/releases/<tag>.md` 精选摘要）自动渲染统一极客版式的 **Draft（草稿）Release**。
5. **人工复核并公开**：维护者按 [docs/releases/README.md](./docs/releases/README.md) 的 5 项复核清单在 GitHub Releases 页面核对 Draft Release 的摘要、Changelog、产物清单与 `SHA256SUMS.txt` 无误后，点击 **Publish release** 一键公开。

> 远端分支保护、Tag 保护及签名 Secrets 的激活配置详见 [docs/GITHUB_GOVERNANCE_SETUP.md](./docs/GITHUB_GOVERNANCE_SETUP.md)。
