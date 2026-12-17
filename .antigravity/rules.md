# Antigravity Workspace Engineering Governance Rules

> Canonical synchronized companion to `AGENTS.md` and `CONTRIBUTING.md`.
> Scope: `HybridFileXfer` (`Skydomainedge/HFX-Revived`) repository.

## Mandatory Release & Git Guardrails

1. **Zero Local Manual Releases**:
   - Strictly FORBIDDEN to run `gh release create`, `gh release upload`, or manually upload locally built binaries (`.apk`, `.jar`, `.exe`, `.zip`) to GitHub Releases.
   - All releases MUST be built, verified, checksummed (`SHA256SUMS.txt`), and staged as Draft Releases exclusively by `github-actions[bot]` via `.github/workflows/release.yml`.
2. **Zero Protection Bypass**:
   - Strictly FORBIDDEN to use `git push --no-verify`, `git push --force`, or `git push --force-with-lease` on `main` or any `v*.*.*` release tag.
   - Strictly FORBIDDEN to push commits directly to `main` or push anything to `upstream`.
   - Strictly FORBIDDEN to delete or overwrite published `v*.*.*` tags.
3. **Mandatory Controlled Release Flow & Standardized Notes**:
   - `Feature/Fix Branch` -> `PR with Conventional Title & Template` -> `All Required CI Checks Green` -> `Merge to main` -> `(Optional) docs/releases/<tag>.md Highlights` -> `Push SemVer Tag (vX.Y.Z[-prerelease]) on main` -> `github-actions[bot] Clean-Room Verify Gate + Template Rendering (.github/RELEASE_TEMPLATES/) + Build & Draft Release` -> `Human Review & Publish`.
   - Never hand-craft ad-hoc Release Note layouts that bypass `.github/RELEASE_TEMPLATES/{RELEASE,PRERELEASE}_TEMPLATE.md` or `docs/releases/README.md`.
4. **Module Decoupling & Architecture Red Lines**:
   - `:core`: Java 8 (major 52), zero Android / UI / `PrintStream`.
   - `:pc-engine`: zero AWT / Swing / Android / business `PrintStream`; bounded shutdown with zero non-daemon leaks / zombie processes.
   - `:android` (`engine/`): zero UI / `PrintStream`, zero static `HFXServer.instance`.
   - `HybridFileXferLauncher`: `.NET 8` Release `-warnaserror`, zero `placement="hero"`, mandatory Win32 Job Object (`KILL_ON_JOB_CLOSE`) self-check.
5. **Supply-Chain & Hygiene Red Lines**:
   - All GitHub Actions `uses:` references MUST lock an explicit major tag or commit SHA; `@main`, `@master`, and `@HEAD` are prohibited.
   - Never commit signing keystores (`*.jks`, `*.keystore`, `*.p12`, `*.key`), `local.properties`, or untracked build artifacts.
   - Never add UTF-8 BOM to Windows `.bat` scripts under `scripts/`.
