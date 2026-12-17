> [!WARNING]
> **Pre-release (`{{RELEASE_CHANNEL}}`) Build — For Testing & Verification Only**
> This release (`{{VERSION_TAG}}`) is an early preview snapshot built in clean-room GitHub Actions (`github-actions[bot]`). Wire protocol flags, IPC fields, or launcher behavior may still evolve prior to stable graduation. Always verify critical file transfers with the bundled `verify-transfer-sha256.bat`.

{{APK_SIGNING_NOTICE}}

| Field | Value |
|---|---|
| **Version** | `{{VERSION_TAG}}` |
| **Channel** | `{{RELEASE_CHANNEL}}` (Pre-release) |
| **Commit** | [`{{SHORT_SHA}}`]({{COMMIT_URL}}) |
| **Protocol / Engine ABI** | `HFX v{{PROTOCOL_VERSION}}` · Engine `{{ENGINE_VERSION}}` |
| **Android APK Signing** | {{APK_SIGNING_BADGE}} |
| **Built (UTC)** | `{{RELEASE_DATE_UTC}}` |
| **Build Provenance** | [GitHub Actions Clean-Room Run]({{WORKFLOW_RUN_URL}}) |

## Highlights & Verification Focus

{{RELEASE_HIGHLIGHTS}}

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

## Runtime Requirements & Triage Info

- **PC**: JDK 17+ (recommended JDK 21) + `.NET 8` Desktop Runtime (for `HybridFileXferLauncher.exe` Win11 Toast host).
- **Android**: Android 7.0+ (`API 24+`); `arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`.
- **Reporting regressions**: When opening an issue against `{{VERSION_TAG}}`, please include:
  1. Commit SHA (`{{SHORT_SHA}}`), PC OS / JDK version, Android model / OS version;
  2. Active rail combination (`USB_ADB` / `ncm0` / `rndis0` / `wlan0`) and pairing path (`mDNS` / `QR` / `-c adb` / `-c <ip>`);
  3. Reproducible steps and console/diagnostic output (plus `verify-transfer-sha256.bat` result if data integrity is involved).

---
