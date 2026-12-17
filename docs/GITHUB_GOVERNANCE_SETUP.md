# GitHub 远端治理规则激活指南（Branch / Tag Rulesets、Actions 权限与 Secrets）

> **适用仓库**：`Skydomainedge/HFX-Revived`  
> **生效边界说明**：本仓库已通过 `.github/` 目录落盘 CI/CD 流水线、PR 治理、Dependabot 与 `CODEOWNERS`，但 **分支保护（Branch Rulesets）、标签保护（Tag Rulesets）、Actions 默认令牌权限及签名 Secrets 无法仅通过仓库文件生效**，必须由仓库管理员在 GitHub 网页端或通过 `gh api` 手动激活。

---

## 激活前准备：确认检查项名称已注册

在合并 `chore/github-ci-governance` 分支对应的 PR 之前或刚发起该 PR 后，GitHub Actions 会首次执行 `CI` 与 `PR Governance` 工作流并将以下 **固定 Status Check 名称** 注册到仓库检查历史中（供后续 Ruleset 精准绑定）：

- `CI / Required Gate`（聚合门禁：统一仲裁变更感知、静态审计、分模块矩阵与 Windows 验证）
- `CI / Lint & Security Audit`（Gradle Wrapper 防篡改、YAML 与 Actions 版本锁定、解耦边界与依赖漏洞审查）
- `PR Governance / Semantic Title`（Conventional Commits PR 标题强制校验）

> [!IMPORTANT]
> 请勿将动态路径过滤的矩阵子 Job（如 `CI / Module (android)` 或 `CI / Windows Engine & Launcher Verify`）直接加入 Required Status Checks，否则纯文档 PR 会因合法跳过而永久处于 Pending 状态。统一绑定上述 3 个常驻固定 Check 即可覆盖全仓门禁。

---

## 一、主分支保护规则（Main Branch Ruleset）

推荐使用 GitHub 新版 **Repository Rulesets**（兼容度更高且与 Tag Rulesets 统一管理）。

### 方式 A：GitHub 网页端逐步配置

1. 打开仓库 **Settings → Rules → Rulesets → New ruleset → New branch ruleset**。
2. 基础信息：
   - **Ruleset Name**：`Protect main branch`
   - **Enforcement status**：`Active`
   - **Bypass list**：
     - 严格模式：留空（连仓库管理员也必须走 PR 合并，杜绝误直推）；
     - 应急模式（可选）：仅添加 `Repository admin` 且限定仅用于 P0 紧急止血。
3. **Target branches**：点击 **Add target → Include default branch**（即 `refs/heads/main`）。
4. **Branch rules** 勾选以下强门禁：
   - [x] **Restrict deletions**（禁止删除 `main`）
   - [x] **Block force pushes**（禁止 `git push --force` / 改写主分支历史）
   - [x] **Require a pull request before merging**：
     - Required approvals：单人维护阶段设为 `0`（仍强制走 PR + CI 门禁）；团队协作阶段升级为 `1` 及以上；
     - [x] **Dismiss stale pull request approvals when new commits are pushed**
     - [x] **Require conversation resolution before merging**
     - [ ] *可选（团队阶段开启）*：**Require review from Code Owners**
   - [x] **Require status checks to pass**：
     - [x] **Require branches to be up to date before merging**
     - 点击 **Add checks**，依次搜索并添加（Source 选 `GitHub Actions`）：
       1. `CI / Required Gate`
       2. `CI / Lint & Security Audit`
       3. `PR Governance / Semantic Title`
   - [x] *推荐（本仓已启用 SSH 签名）*：**Require signed commits**
5. 点击 **Create** 生效。

### 方式 B：使用 `gh api` 一键创建（安装并登录 GitHub CLI 后执行）

```powershell
@'
{
  "name": "Protect main branch",
  "target": "branch",
  "enforcement": "active",
  "conditions": {
    "ref_name": {
      "include": ["~DEFAULT_BRANCH"],
      "exclude": []
    }
  },
  "rules": [
    { "type": "deletion" },
    { "type": "non_fast_forward" },
    { "type": "required_signatures" },
    {
      "type": "pull_request",
      "parameters": {
        "required_approving_review_count": 0,
        "dismiss_stale_reviews_on_push": true,
        "require_code_owner_review": false,
        "require_last_push_approval": false,
        "required_review_thread_resolution": true
      }
    },
    {
      "type": "required_status_checks",
      "parameters": {
        "strict_required_status_checks_policy": true,
        "do_not_enforce_on_create": false,
        "required_status_checks": [
          { "context": "CI / Required Gate" },
          { "context": "CI / Lint & Security Audit" },
          { "context": "PR Governance / Semantic Title" }
        ]
      }
    }
  ]
}
'@ | gh api --method POST repos/Skydomainedge/HFX-Revived/rulesets --input -
```

> 若暂不希望强制所有 Web UI Merge Commit 签名，可先移除上面 JSON 中的 `{ "type": "required_signatures" }` 行（GitHub 网页端合并的 Commit 默认由 GitHub 自动签名，但本地无签名直合或第三方 PR 需提前配置 GPG/SSH 签名）。

---

## 二、版本标签保护规则（Tag Protection Ruleset）

防止任何成员或脚本误删、覆盖或重指已发布的语义化版本标签（`v4.0.0-alpha.4`、`v4.5.0` 等）。

### 方式 A：GitHub 网页端逐步配置

1. 打开 **Settings → Rules → Rulesets → New ruleset → New tag ruleset**。
2. 基础信息：
   - **Ruleset Name**：`Protect SemVer release tags`
   - **Enforcement status**：`Active`
   - **Bypass list**：建议留空（禁止任何人覆盖/删除已发布 Tag）；若同时启用了「Restrict creations」限制仅维护者打 Tag，则将 `Repository admin` 加入 Bypass list（注意同时不要勾错导致随意删 Tag，最佳做法是拆成两条或保持删除/更新无绕过）。
3. **Target tags**：点击 **Add target → Include by pattern**，输入：
   - `v*.*.*`（GitHub fnmatch 模式下会同时匹配正式版 `v4.5.0` 与预发布版 `v4.0.0-alpha.5`）
4. **Tag rules** 勾选：
   - [x] **Restrict deletions**（严禁删除已发布版本 Tag）
   - [x] **Restrict updates**（严禁强推覆盖或移动已有 Tag 指向的 Commit）
5. 点击 **Create** 生效。

### 方式 B：使用 `gh api` 一键创建

```powershell
@'
{
  "name": "Protect SemVer release tags",
  "target": "tag",
  "enforcement": "active",
  "conditions": {
    "ref_name": {
      "include": ["refs/tags/v*.*.*"],
      "exclude": []
    }
  },
  "rules": [
    { "type": "deletion" },
    { "type": "update" }
  ]
}
'@ | gh api --method POST repos/Skydomainedge/HFX-Revived/rulesets --input -
```

---

## 三、GitHub Actions 权限与安全能力配置

### 1. Workflow 默认权限最小化
1. 打开 **Settings → Actions → General**。
2. 在 **Workflow permissions** 区域：
   - 选择 **Read repository contents and packages permissions**（最小权限默认只读）；
   - **取消勾选** `Allow GitHub Actions to create and approve pull requests`（除非后续明确引入自动发 PR 机器人）。
   - 说明：仓库内的 `release.yml` 已在 `build-and-publish` Job 精确声明 `permissions: contents: write`，`pr-governance.yml` 已在 `auto-label` Job 精确声明 `permissions: pull-requests: write`，最小权限默认设置下可正常运作。
3. 在 **Fork pull request workflows from outside collaborators** 区域：
   - 保持 **Require approval for first-time contributors**（防止陌生 Fork PR 未经审查消耗 Runner 资源）。

### 2. 开启依赖图与安全审计
1. 打开 **Settings → Security → Code security**（或 Advanced Security）。
2. 确认开启：
   - **Dependency graph**（`actions/dependency-review-action@v5` 依赖此项）
   - **Dependabot alerts**
   - **Dependabot security updates**
   - **Dependabot version updates**（自动读取 `.github/dependabot.yml`）

---

## 四、Release 签名 Secrets 配置清单

`.github/workflows/release.yml` 对 Android APK 实行分级强门禁策略：
- **配置了下方全部 4 项 Secrets**：云端执行 `:android:assembleRelease` + `zipalign` + `apksigner sign` + `apksigner verify`，产出正式签名 Release APK。
- **未配置 Secrets**：
  - 预发布 Tag（如 `v4.0.0-alpha.5`、`v4.5.0-rc.1`）与 Dry-run 演练：允许显式回退产出 `:android:assembleDebug`，并在 Release Notes 顶部插入醒目「Debug 签名预览版」警示；
  - 正式稳定版 Tag（如 `v4.5.0`，不含 `-` 后缀）：**流水线直接失败拦截**，防止误发未签名或 Debug 正式包。

### 配置路径
**Settings → Secrets and variables → Actions → Repository secrets → New repository secret**

| Secret 名称 | 说明与格式 | 必填阶段 |
|---|---|---|
| `ANDROID_KEYSTORE_BASE64` | Android 正式发布 Keystore（`.jks` / `.keystore`）文件的单行 Base64 字符串 | 正式稳定版 `vX.Y.Z` 必填；预发布可选 |
| `ANDROID_KEYSTORE_PASSWORD` | Keystore 仓库密码 | 同上 |
| `ANDROID_KEY_ALIAS` | 签名密钥别名（Alias） | 同上 |
| `ANDROID_KEY_PASSWORD` | 对应 Alias 的密钥密码 | 同上 |

### 本地安全生成 `ANDROID_KEYSTORE_BASE64`（PowerShell，勿提交至 Git）

```powershell
# 1. 如尚未拥有发布密钥，使用 JDK keytool 在仓库目录外安全生成（示例存放于用户加密备份目录）
keytool -genkeypair -v -keystore "$HOME\hfx-release.jks" -keyalg RSA -keysize 4096 -validity 10000 -alias hfx-release

# 2. 转为单行 Base64 并直接复制到剪贴板（切勿保存至仓库目录内）
[Convert]::ToBase64String([IO.File]::ReadAllBytes("$HOME\hfx-release.jks")) | Set-Clipboard
```

> [!CAUTION]
> 请务必离线多重备份 `.jks` 原始文件与密码，严禁将 `.jks` 或 Base64 文本写入仓库内任何文件；`ci.yml` 与 `release.yml` 均内置了密钥文件追踪拦截检查。

---

## 五、预置模块标签（配合 `.github/labeler.yml`）

首次启用自动打标前，建议用以下命令一次性创建规范的模块标签与统一配色（已存在时自动更新颜色与描述）：

```powershell
$labels = @(
  @{ name = "module:core";           color = "0052CC"; desc = "Shared :core Java 8 transport engine & protocol" },
  @{ name = "module:pc-engine";      color = "1D76DB"; desc = "PC headless engine (:pc-engine)" },
  @{ name = "module:pc-shell";       color = "5319E7"; desc = "PC thin CLI shell (:pc-shell)" },
  @{ name = "module:android-engine"; color = "0E8A16"; desc = "Android headless foreground engine layer" },
  @{ name = "module:android-ui";     color = "2EA44F"; desc = "Android UI shell, resources & legacy tasks" },
  @{ name = "module:launcher";       color = "6F42C1"; desc = "Win11 .NET 8 Toast & Job Object host" },
  @{ name = "area:ipc-contract";     color = "D93F0B"; desc = "Cross-end JSON-RPC / HFX protocol / AIDL contract" },
  @{ name = "area:native-jni";       color = "B60205"; desc = "Android NDK / CMake JNI native code" },
  @{ name = "area:scripts";          color = "FBCA04"; desc = "Windows launcher & SHA-256 verification scripts" },
  @{ name = "ci/cd";                 color = "006B75"; desc = "GitHub Actions workflows & CI/CD governance" },
  @{ name = "area:deps";             color = "0366D6"; desc = "Build system & third-party dependency updates" },
  @{ name = "documentation";         color = "0075CA"; desc = "Docs, rules, templates & guides" },
  @{ name = "breaking-change";       color = "B60205"; desc = "Breaking wire protocol, IPC, or CLI change" },
  @{ name = "ignore-for-release";    color = "EDEDED"; desc = "Exclude PR from auto-generated Release Notes" }
)

foreach ($l in $labels) {
  gh label create $l.name --color $l.color --description $l.desc --force --repo Skydomainedge/HFX-Revived
}
```

---

## 六、上线后首轮验收清单

1. 将分支 `chore/github-ci-governance` 推送至 `origin`，创建 PR（标题示例：`ci(governance): establish GitHub CI/CD audit, decoupling & controlled release pipeline`）。
2. 观察 PR Checks 面板确认以下状态均绿灯：
   - `CI / Detect Module Changes`
   - `CI / Lint & Security Audit`
   - `CI / Module (core)` / `(pc-engine)` / `(pc-shell)` / `(android)`
   - `CI / Windows Engine & Launcher Verify`
   - `CI / Required Gate`
   - `PR Governance / Semantic Title`
   - `PR Governance / Auto Label`（确认自动打上 `ci/cd`、`documentation` 等标签）
   - `PR Governance / Module Boundary Summary`
3. 合并 PR 至 `main` 后，按本文第一、二、三节在 GitHub 远端启用 Branch Ruleset、Tag Ruleset 与 Actions 最小权限。
4. 在 **Actions → Release → Run workflow** 中保持 `Branch: main`、`version_tag: v0.0.0-dryrun`、`dry_run: true` 执行一次云端洁净室演练，下载 `release-bundle-v0.0.0-dryrun` 核验 APK、PC ZIP 与 `SHA256SUMS.txt` 完整无误。
