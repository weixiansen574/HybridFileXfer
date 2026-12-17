# Release Notes 标准化编写规范与版式体系

为确保 **HFX-Revived** 的每一次 **Pre-release**（`alpha` / `beta` / `rc`）与 **Stable Release**（`vX.Y.Z`）均具备一致、克制、可审计的开源极客风格，本仓库采用**三层解耦渲染机制**，由 `.github/workflows/release.yml` 在云端自动拼装：

```text
[层 1 · 规范版式骨架]  .github/RELEASE_TEMPLATES/{RELEASE,PRERELEASE}_TEMPLATE.md
         │  自动注入版本、Commit、协议 ABI、签名状态、产物大小与 SHA-256 校验块
         ▼
[层 2 · 精选变更摘要]  docs/releases/<tag>.md（可选；缺失时自动注入草稿待填提纲）
         │  精准嵌入 {{RELEASE_HIGHLIGHTS}} 槽位
         ▼
[层 3 · PR 变更明细]   .github/release.yml（GitHub Auto-Generated Release Notes）
         │  由 softprops/action-gh-release@v3 自动按模块与标签分类追加在文末
         ▼
   最终 Draft Release（人工复核无误后一键 Publish）
```

---

## 1. 两类发版模板定位与差异

| 维度 | Pre-release (`vX.Y.Z-alpha.N` / `-beta.N` / `-rc.N`) | Stable Release (`vX.Y.Z`) |
|---|---|---|
| **模板文件** | `.github/RELEASE_TEMPLATES/PRERELEASE_TEMPLATE.md` | `.github/RELEASE_TEMPLATES/RELEASE_TEMPLATE.md` |
| **顶部警示** | 强制 `[!WARNING]` 预发布测试与 `verify-transfer-sha256.bat` 提示 | 简洁正式版 Provenance 声明 |
| **APK 签名策略** | 未配密钥时自动输出 `[!NOTE]` Debug 预览版提示；配密钥时输出正式签名徽章 | **强门禁**：必须配置 `ANDROID_KEYSTORE_*` 正式签名密钥，否则构建中断 |
| **核心栏位** | 元数据表 · 变更与重点测试项 · 产物与 SHA-256 · 问题复现上报指引 | 元数据表 · 核心亮点与架构演进 · 运行时/ABI 兼容矩阵 · 产物与 SHA-256 · 升级速查 |

---

## 2. 模板占位符契约（由 `ci.yml` 与 `release.yml` 双向守护）

以下占位符由 `release.yml` 在云端洁净环境自动计算并渲染（若渲染后残留任何未替换的 `{{...}}` 占位符，发版流水线立即失败拦截）：

| 占位符 | 数据来源与格式 |
|---|---|
| `{{VERSION_TAG}}` | 触发标签（如 `v4.5.0`、`v4.0.0-alpha.5`） |
| `{{RELEASE_CHANNEL}}` | 自动推断：`stable` / `alpha` / `beta` / `rc` / `preview` |
| `{{SHORT_SHA}}` / `{{COMMIT_URL}}` | 7 位短 SHA 及完整 GitHub Commit 链接 |
| `{{PROTOCOL_VERSION}}` / `{{ENGINE_VERSION}}` | 动态解析自 `core/.../ProtocolConstants.java`（`VERSION_CODE` 与 `ENGINE_VERSION`） |
| `{{RELEASE_DATE_UTC}}` | 构建 UTC 时间戳（`YYYY-MM-DD HH:MM UTC`） |
| `{{WORKFLOW_RUN_URL}}` | 本次云端洁净室 Actions Run 审计直链 |
| `{{APK_SIGNING_BADGE}}` / `{{APK_SIGNING_NOTICE}}` | 自动区分 `Signed Release APK (apksigner verified)` 与 `Debug Preview APK (unsigned release fallback)` |
| `{{APK_FILENAME}}` / `{{APK_SIZE_HUMAN}}` / `{{APK_SHA256}}` | Android 产物名、MiB 精确大小与 SHA-256 |
| `{{PC_ZIP_FILENAME}}` / `{{PC_ZIP_SIZE_HUMAN}}` / `{{PC_ZIP_SHA256}}` | PC Win-x64 压缩包产物名、MiB 精确大小与 SHA-256 |
| `{{SHA256SUMS_CONTENT}}` | `SHA256SUMS.txt` 原文 |
| `{{RELEASE_HIGHLIGHTS}}` | 自动读取 `docs/releases/<tag>.md` 正文；若不存在则自动写入 Draft 审阅占位提示 |

---

## 3. 编写 `docs/releases/<tag>.md` 极客风格守则（推荐）

准备发布正式版或重要里程碑 Pre-release 前，建议在发版前的最后一个 PR 中复制 [`_TEMPLATE_HIGHLIGHTS.md`](./_TEMPLATE_HIGHLIGHTS.md) 创建 `docs/releases/<tag>.md`（例如 `docs/releases/v4.5.0.md`），遵循以下风格约束：

1. **克制精准，零营销形容词**：禁用「史诗级」「颠覆性」「完美解决」等空泛修饰，直接陈述技术机制与实测指标。
2. **标识符代码化**：所有模块名（`:core`、`:pc-engine`）、协议位（`CAP_EXCLUDE_ADB_RAIL`）、CLI 参数（`--verify-job-object`）、端口（`:5740`）与文件名一律用反引号包裹。
3. **Breaking Changes 置顶**：若涉及不兼容的协议版本、CLI 参数变更或最低运行时要求升级，必须放在第一小节并用 `> [!CAUTION]` 标出迁移方案。
4. **性能与修复附带上下文**：性能数据注明硬件/链路前提（如 `6 GHz Wi-Fi + USB NCM`），修复项简明写清「现象 → 根因 → 方案」。
5. **不重复搬运校验和与 PR 列表**：产物表、`SHA256SUMS.txt` 与分类 PR 明细由 CI 自动生成，切勿在 `docs/releases/<tag>.md` 中手工重复编写。

---

## 4. Draft Release 人工复核清单（Publish 前必查）

每次云端 `release.yml` 生成 Draft Release 后，点击 **Publish release** 前须核对以下 5 项：
- [ ] Release 标题与 Tag 严格一致（`HFX-Revived vX.Y.Z[-prerelease]`），且 Pre-release 勾选状态正确；
- [ ] `Highlights` 区域已替换掉所有待填占位符（无 `<!-- TODO -->` 残留）；
- [ ] 产物列表中恰好包含 3 个资产（`*-android.apk`、`*-pc-win-x64.zip`、`SHA256SUMS.txt`）且无 0 字节损坏包；
- [ ] 正文表格中的 SHA-256 与 `SHA256SUMS.txt` 附件完全一致；
- [ ] 正式稳定版（`vX.Y.Z`）的 `Android APK Signing` 列显示为正式签名状态。
