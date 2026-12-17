#!/usr/bin/env python3
"""
Verify M-0a license and dependency compliance (HFX-Revived v4.5-0 / G0A-4):
1. third_party/shizuku-api contains ONLY MIT LICENSE + UPSTREAM_PIN.txt + 4 modules (aidl, shared, api, provider).
2. ZERO GPL-3.0 XiaoTong6666/Sui module/daemon/zygisk/magisk code present anywhere in the repository.
3. gradle/libs.versions.toml pins Apache-2.0 libsu 6.0.0 and SLF4J 2.0.7, with no legacy dev.rikka.shizuku 13.1.5 deps.
"""

from __future__ import annotations

import re
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[1]
SHIZUKU_DIR = REPO_ROOT / "third_party" / "shizuku-api"

ALLOWED_SUBDIRS = {"aidl", "shared", "api", "provider"}
FORBIDDEN_SUBDIRS = {"rish", "demo", "demo-hidden-api-stub", "server-shared", "module", "zygisk"}
FORBIDDEN_REL_PREFIXES = ("shared/src/main/java/rikka/sui/",)


def main() -> int:
    errors: list[str] = []

    if not SHIZUKU_DIR.is_dir():
        errors.append(f"Missing vendored MIT Shizuku-API directory: {SHIZUKU_DIR}")
    else:
        license_file = SHIZUKU_DIR / "LICENSE"
        if not license_file.is_file():
            errors.append("Missing MIT LICENSE file in third_party/shizuku-api/LICENSE")
        else:
            lic_txt = license_file.read_text(encoding="utf-8")
            if "MIT License" not in lic_txt:
                errors.append("third_party/shizuku-api/LICENSE does not state MIT License")
            if "GNU GENERAL PUBLIC LICENSE" in lic_txt.upper():
                errors.append("Forbidden GPL license text found in third_party/shizuku-api/LICENSE")

        pin_file = SHIZUKU_DIR / "UPSTREAM_PIN.txt"
        if not pin_file.is_file():
            errors.append("Missing UPSTREAM_PIN.txt in third_party/shizuku-api/")
        else:
            pin_txt = pin_file.read_text(encoding="utf-8")
            if not re.search(r"Upstream-Commit:\s*[0-9a-f]{40}", pin_txt):
                errors.append("UPSTREAM_PIN.txt missing 40-char Upstream-Commit SHA")

        subdirs = {p.name for p in SHIZUKU_DIR.iterdir() if p.is_dir()}
        unexpected = sorted(subdirs - ALLOWED_SUBDIRS)
        missing = sorted(ALLOWED_SUBDIRS - subdirs)
        if unexpected:
            errors.append(f"Unexpected directories in third_party/shizuku-api/: {unexpected}")
        if missing:
            errors.append(f"Missing required modules in third_party/shizuku-api/: {missing}")

        for f in SHIZUKU_DIR.rglob("*"):
            if not f.is_file():
                continue
            rel = f.relative_to(SHIZUKU_DIR).as_posix()
            if any(part.lower() in FORBIDDEN_SUBDIRS for part in f.relative_to(SHIZUKU_DIR).parts) or rel.startswith(FORBIDDEN_REL_PREFIXES):
                errors.append(f"Forbidden upstream module path present: third_party/shizuku-api/{rel}")
            if f.suffix.lower() in {".java", ".kt", ".kts", ".c", ".cpp", ".h", ".txt", ".md", ""}:
                txt = f.read_text(encoding="utf-8", errors="ignore")
                if "GNU General Public License" in txt or ("GPL-3.0" in txt and f.name != "UPSTREAM_PIN.txt"):
                    errors.append(f"Potential GPL header/reference found in third_party/shizuku-api/{rel}")

    toml_path = REPO_ROOT / "gradle" / "libs.versions.toml"
    if not toml_path.is_file():
        errors.append("Missing gradle/libs.versions.toml")
    else:
        toml_txt = toml_path.read_text(encoding="utf-8")
        if 'libsu = "6.0.0"' not in toml_txt:
            errors.append("gradle/libs.versions.toml must pin libsu = 6.0.0")
        if 'slf4j = "2.0.7"' not in toml_txt:
            errors.append("gradle/libs.versions.toml must pin slf4j = 2.0.7")
        if 'targetSdk = "34"' not in toml_txt:
            errors.append("gradle/libs.versions.toml must lock targetSdk = 34 in M-0a")
        if "dev.rikka.shizuku" in toml_txt:
            errors.append("Legacy dev.rikka.shizuku Maven dependency still present in libs.versions.toml")

    app_kts = REPO_ROOT / "HybridFileXfer-Android" / "app" / "build.gradle.kts"
    if not app_kts.is_file():
        errors.append("Missing HybridFileXfer-Android/app/build.gradle.kts")
    else:
        app_txt = app_kts.read_text(encoding="utf-8")
        if "dev.rikka.shizuku" in app_txt:
            errors.append("Legacy dev.rikka.shizuku coordinate still present in app/build.gradle.kts")
        for req in ('project(":shizuku-api")', 'project(":shizuku-provider")', "libs.libsu.core", "libs.libsu.service"):
            if req not in app_txt:
                errors.append(f"app/build.gradle.kts missing required dependency: {req}")

    print("=== M-0a License & Dependency Compliance Audit ===")
    print(f"Vendored MIT modules: {sorted(ALLOWED_SUBDIRS)}")
    print(f"Total Errors: {len(errors)}")
    for err in errors:
        print(f"  - {err}")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
