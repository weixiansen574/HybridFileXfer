<!--
Usage:
  Copy this file to `docs/releases/<tag>.md` (e.g., `docs/releases/v4.5.0-alpha.1.md`)
  in your release-prep PR before pushing `<tag>`.
  `.github/workflows/release.yml` will automatically embed this file into `{{RELEASE_HIGHLIGHTS}}`.
  Delete this HTML comment block before committing.
-->

### Breaking Changes / Migration Notes
- None (fully wire-compatible with `HFX v400` peers).

### Core & Transport
- **`:core`**: Concise technical summary of protocol, framing, scheduler, or recovery changes.
- **`:pc-engine` / `:android (engine)`**: Concise summary of engine lifecycle, discovery, or rail orchestration changes.

### Desktop & Mobile Shells
- **`HybridFileXferLauncher` / `:pc-shell`**: Concise summary of CLI flags, Win11 Toast, or process host updates.
- **`:android (ui)`**: Concise summary of UI, QR scanning, or permission flow updates.

### Verification Focus & Known Limitations *(Pre-release only; omit for Stable)*
- **Verify**: Specific hardware/network scenario testers should focus on (e.g., mid-transfer Wi-Fi SSID roaming with `USB_ADB` + `wlan0`).
- **Known limitation**: Documented non-blocking caveat with tracking issue link if applicable.
