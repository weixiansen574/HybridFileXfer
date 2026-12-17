> **HFX-Revived {{VERSION_TAG}}** — Stable production release built & verified in clean-room GitHub Actions (`github-actions[bot]`).

| Field | Value |
|---|---|
| **Version** | `{{VERSION_TAG}}` |
| **Channel** | `{{RELEASE_CHANNEL}}` |
| **Commit** | [`{{SHORT_SHA}}`]({{COMMIT_URL}}) |
| **Protocol / Engine ABI** | `HFX v{{PROTOCOL_VERSION}}` · Engine `{{ENGINE_VERSION}}` |
| **Android APK Signing** | {{APK_SIGNING_BADGE}} |
| **Built (UTC)** | `{{RELEASE_DATE_UTC}}` |
| **Build Provenance** | [GitHub Actions Clean-Room Run]({{WORKFLOW_RUN_URL}}) |

{{APK_SIGNING_NOTICE}}

## Highlights & Architecture Changes

{{RELEASE_HIGHLIGHTS}}

## Runtime & Compatibility Matrix

| Component | Runtime / ABI Baseline | Compatibility Notes |
|---|---|---|
| `:core` | Java 8 bytecode (`major 52`) | Shared wire engine (`HFX v{{PROTOCOL_VERSION}}`), HMAC-SHA256 auth, JSON-RPC 2.0 IPC DTOs |
| `:pc-engine` / `:pc-shell` | JDK 17+ (JDK 21 recommended) | Cross-platform headless engine (`hfx-engine`) & CLI shell (`hfx-shell`) |
| `HybridFileXferLauncher` | Windows 10/11 x64 · `.NET 8` Desktop Runtime | Native Win11 inline Toast QR host + Win32 Job Object process tree guard |
| `:android` | Android 7.0+ (`API 24+`) · `arm64-v8a` / `armeabi-v7a` / `x86` / `x86_64` | Foreground headless `HfxEngineService` (`IHfxEngine.aidl`) + offline CameraX/ZXing QR |

## Artifacts & Integrity Verification

| Artifact | Target Platform | Size | SHA-256 |
|---|---|---|---|
| `{{APK_FILENAME}}` | Android (API 24+) | `{{APK_SIZE_HUMAN}}` | `{{APK_SHA256}}` |
| `{{PC_ZIP_FILENAME}}` | Windows 10/11 x64 (PC Bundle) | `{{PC_ZIP_SIZE_HUMAN}}` | `{{PC_ZIP_SHA256}}` |
| `SHA256SUMS.txt` | All platforms (Manifest) | — | Standard `sha256sum` manifest |

<details>
<summary><b>Verify checksums (PowerShell / Linux / macOS) &amp; inspect <code>SHA256SUMS.txt</code></b></summary>

```text
{{SHA256SUMS_CONTENT}}
```

**Windows (PowerShell)**:
```powershell
Get-FileHash "{{APK_FILENAME}}", "{{PC_ZIP_FILENAME}}" -Algorithm SHA256 | Format-Table Algorithm, Hash, Path -AutoSize
```

**Linux / macOS / Git Bash**:
```bash
sha256sum -c SHA256SUMS.txt
```

</details>

## Quick Start & Upgrade

1. **Verify integrity** of downloaded artifacts against `SHA256SUMS.txt` above.
2. **Android**: Install `{{APK_FILENAME}}` and grant storage permissions (optional: Shizuku for `/Android/data` access).
3. **PC (Windows)**: Extract `{{PC_ZIP_FILENAME}}` to a local folder and launch:
   - Zero-config mDNS / QR pairing: `start-auto-pair.bat`
   - High-speed wired ADB Turbo: `start-adb-turbo.bat`
   - USB NIC (`ncm`/`rndis`) or direct LAN IP: `start-usb-nic-or-ip.bat`
   - End-to-end transfer bit-level verification: `verify-transfer-sha256.bat`

---
