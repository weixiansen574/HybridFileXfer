#!/usr/bin/env python3
"""
HFX-Revived Unified Format, Static Hygiene & Decoupling Governance Checker.

Zero third-party dependencies (Python 3 stdlib only) so local Windows/Linux
developers and GitHub Actions Runners execute the exact same verification suite.

Usage:
  python .github/scripts/check_format_and_governance.py
  python .github/scripts/check_format_and_governance.py --pr-base <base-sha>
  python .github/scripts/check_format_and_governance.py --working-tree
"""

from __future__ import annotations

import argparse
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Iterable

REPO_ROOT = Path(__file__).resolve().parents[2]

REQUIRED_RELEASE_TOKENS = {
    "{{VERSION_TAG}}",
    "{{RELEASE_CHANNEL}}",
    "{{SHORT_SHA}}",
    "{{COMMIT_URL}}",
    "{{PROTOCOL_VERSION}}",
    "{{ENGINE_VERSION}}",
    "{{APK_SIGNING_BADGE}}",
    "{{APK_SIGNING_NOTICE}}",
    "{{RELEASE_DATE_UTC}}",
    "{{WORKFLOW_RUN_URL}}",
    "{{RELEASE_HIGHLIGHTS}}",
    "{{APK_FILENAME}}",
    "{{APK_SIZE_HUMAN}}",
    "{{APK_SHA256}}",
    "{{PC_ZIP_FILENAME}}",
    "{{PC_ZIP_SIZE_HUMAN}}",
    "{{PC_ZIP_SHA256}}",
    "{{SHA256SUMS_CONTENT}}",
}

STRICT_JAVA_MODULES = ("core", "pc-engine", "pc-shell")
GOVERNANCE_MD_PATHS = (
    "AGENTS.md",
    "CONTRIBUTING.md",
    ".antigravity/rules.md",
    ".github/PULL_REQUEST_TEMPLATE.md",
    ".github/RELEASE_TEMPLATES/RELEASE_TEMPLATE.md",
    ".github/RELEASE_TEMPLATES/PRERELEASE_TEMPLATE.md",
    "docs/GITHUB_GOVERNANCE_SETUP.md",
    "docs/releases/README.md",
    "docs/releases/_TEMPLATE_HIGHLIGHTS.md",
)

errors: list[str] = []


def fail(msg: str) -> None:
    if "FIX:" not in msg:
        if any(token in msg for token in ("CRLF", "BOM", "EOF")):
            msg += "; FIX: run python -B v5_planning/scripts/hfx_preflight.py --fix-eol from workspace"
        elif "UTF-8" in msg:
            msg += "; FIX: save the file as valid UTF-8"
        elif "tab" in msg or "whitespace" in msg:
            msg += "; FIX: replace tabs with spaces and remove trailing whitespace"
        elif "import" in msg:
            msg += "; FIX: replace wildcard imports with explicit imports"
        else:
            msg += "; FIX: correct the reported governance violation and rerun this checker"
    errors.append(msg)
    print(f"[FAIL] {msg}")


def ok(msg: str) -> None:
    print(f"[PASS] {msg}")


def rel(path: Path) -> str:
    return path.relative_to(REPO_ROOT).as_posix()


def git_output(*args: str) -> list[str]:
    proc = subprocess.run(
        ["git", "-C", str(REPO_ROOT), *args],
        text=True,
        capture_output=True,
        check=False,
    )
    if proc.returncode != 0:
        return []
    return [line for line in proc.stdout.splitlines() if line.strip()]


def check_yaml_and_workflows() -> None:
    yaml_files = sorted(
        list((REPO_ROOT / ".github").rglob("*.yml"))
        + list((REPO_ROOT / ".github").rglob("*.yaml"))
        + [p for p in (REPO_ROOT / ".yamllint.yml", REPO_ROOT / ".markdownlint-cli2.yaml") if p.is_file()]
    )
    if not yaml_files:
        fail("No YAML governance files found.")
        return

    for yf in yaml_files:
        raw = yf.read_bytes()
        if raw.startswith(b"\xef\xbb\xbf"):
            fail(f"{rel(yf)}: contains UTF-8 BOM")
        if raw and not raw.endswith(b"\n"):
            fail(f"{rel(yf)}: missing final newline at EOF")
        if b"\r\n" in raw:
            fail(f"{rel(yf)}: must use LF line endings, found CRLF")
        try:
            text = raw.decode("utf-8")
        except UnicodeDecodeError as exc:
            fail(f"{rel(yf)}: invalid UTF-8 ({exc})")
            continue

        lines = text.splitlines()
        for idx, line in enumerate(lines, 1):
            if "\t" in line:
                fail(f"{rel(yf)}:{idx}: tab character is forbidden in YAML")
            if line.rstrip(" ") != line:
                fail(f"{rel(yf)}:{idx}: trailing whitespace in YAML")
            # Every ${{ expression must close on the same line
            pos = 0
            while True:
                o = line.find("${{", pos)
                if o == -1:
                    break
                c = line.find("}}", o + 3)
                if c == -1:
                    fail(f"{rel(yf)}:{idx}: unclosed GitHub Actions expression")
                    break
                pos = c + 2

        if yf.parent == REPO_ROOT / ".github" / "workflows":
            check_workflow_supply_chain_and_scripts(yf, lines)

    ok(f"YAML format, encoding (UTF-8 LF), and workflow static checks completed ({len(yaml_files)} files)")


def check_workflow_supply_chain_and_scripts(wf: Path, lines: list[str]) -> None:
    # 1. Version pinning on all third-party actions
    for idx, line in enumerate(lines, 1):
        m = re.match(r"^\s*-?\s*uses:\s*([^\s#]+)", line)
        if not m:
            continue
        ref = m.group(1).strip("'\"")
        if ref.startswith("./"):
            continue
        if "@" not in ref:
            fail(f"{rel(wf)}:{idx}: action missing @version pin: {ref}")
            continue
        ver = ref.split("@", 1)[1]
        if ver in ("main", "master", "HEAD"):
            fail(f"{rel(wf)}:{idx}: forbidden unpinned ref @{ver} in {ref}")
        elif not (re.match(r"^v\d+(\.\d+)*$", ver) or re.match(r"^[0-9a-f]{40}$", ver)):
            fail(f"{rel(wf)}:{idx}: unexpected action pin format: {ref}")

    # 2. Extract and AST-compile any embedded python3 - <<'PY' ... PY blocks
    i = 0
    n = len(lines)
    while i < n:
        m_run = re.match(r"^(\s*)run:\s*\|[-+]?\s*$", lines[i])
        if not m_run:
            i += 1
            continue
        base_indent = len(m_run.group(1))
        start_line = i + 2
        i += 1
        block_indent = None
        block_lines: list[str] = []
        while i < n:
            cur = lines[i]
            if cur.strip() == "":
                block_lines.append("")
                i += 1
                continue
            cur_indent = len(cur) - len(cur.lstrip(" "))
            if cur_indent <= base_indent:
                break
            if block_indent is None:
                block_indent = cur_indent
            block_lines.append(cur[block_indent:])
            i += 1
        script = "\n".join(block_lines)
        for pm in re.finditer(r"python3\s+-\s+<<'PY'\n(.*?)\nPY(?:\n|$)", script, flags=re.S):
            try:
                compile(pm.group(1), f"{rel(wf)}:{start_line}:embedded_py", "exec")
            except SyntaxError as exc:
                fail(f"{rel(wf)}:{start_line}: embedded python3 SyntaxError: {exc}")

    # 3. Release workflow least-privilege & verify-gate lock
    if wf.name == "release.yml":
        text = "\n".join(lines)
        if not re.search(r"(?m)^  build-and-publish:\n(?:    .*\n)*?    needs:\s*verify-gate\b", text):
            fail("release.yml: build-and-publish must strictly declare 'needs: verify-gate'")
        write_jobs = re.findall(r"(?m)^  ([a-zA-Z0-9_-]+):\n(?:    .*\n)*?      contents:\s*write\b", text)
        if write_jobs != ["build-and-publish"]:
            fail(f"release.yml: contents:write must be granted ONLY to build-and-publish (found: {write_jobs})")


def check_repo_hygiene_and_decoupling() -> None:
    tracked = git_output("ls-files")
    for f in tracked:
        if re.search(r"\.(jks|keystore|p12|pfx|pem|key|apk|aab|exe|dll)$", f) or f == "local.properties":
            fail(f"Forbidden secret or binary artifact tracked in Git: {f}")
        if f.endswith(".jar") and f != "gradle/wrapper/gradle-wrapper.jar":
            fail(f"Unauthorized JAR tracked outside gradle-wrapper: {f}")

    # Gradle module dependency direction guard (supports Kotlin DSL .gradle.kts and legacy .gradle)
    def read_build_script(mod_dir: str) -> str:
        for name in ("build.gradle.kts", "build.gradle"):
            candidate = REPO_ROOT / mod_dir / name
            if candidate.is_file():
                return candidate.read_text(encoding="utf-8")
        fail(f"Missing Gradle build script under {mod_dir}/")
        return ""

    core_gradle = read_build_script("core")
    if re.search(r"project\(['\"]:(pc-engine|pc-shell|android)['\"]\)", core_gradle):
        fail("Decoupling violation: :core must not depend on :pc-engine, :pc-shell, or :android")

    pc_engine_gradle = read_build_script("pc-engine")
    if re.search(r"project\(['\"]:(pc-shell|android)['\"]\)", pc_engine_gradle):
        fail("Decoupling violation: :pc-engine must not depend on :pc-shell or :android")

    android_gradle = read_build_script("HybridFileXfer-Android/app")
    if re.search(r"project\(['\"]:(pc-engine|pc-shell)['\"]\)", android_gradle):
        fail("Decoupling violation: :android must not depend on :pc-engine or :pc-shell")

    # Architecture red-line static invariants
    for jf in (REPO_ROOT / "HybridFileXfer-Android/app/src/main").rglob("*.java"):
        if re.search(r"HFXServer\.instance\b", jf.read_text(encoding="utf-8", errors="ignore")):
            fail(f"Architecture red-line: forbidden HFXServer.instance in {rel(jf)}")

    for csf in (REPO_ROOT / "HybridFileXferLauncher").glob("*.cs"):
        if re.search(r'new\s+XAttribute\s*\(\s*"placement"\s*,\s*"hero"\s*\)', csf.read_text(encoding="utf-8", errors="ignore")):
            fail(f"Architecture red-line: forbidden Toast placement=\"hero\" emission in {rel(csf)}")

    toast_builder = REPO_ROOT / "HybridFileXferLauncher/ToastXmlBuilder.cs"
    if not toast_builder.is_file() or "AssertQrToastXmlInvariants" not in toast_builder.read_text(encoding="utf-8"):
        fail("Architecture red-line: ToastXmlBuilder.AssertQrToastXmlInvariants guard missing")

    ok("Repository hygiene, secret/binary guard, and module decoupling invariants verified")


def check_release_templates() -> None:
    for tpl_rel in (
        ".github/RELEASE_TEMPLATES/RELEASE_TEMPLATE.md",
        ".github/RELEASE_TEMPLATES/PRERELEASE_TEMPLATE.md",
    ):
        tpl = REPO_ROOT / tpl_rel
        if not tpl.is_file():
            fail(f"Missing required release template: {tpl_rel}")
            continue
        content = tpl.read_text(encoding="utf-8")
        found = set(re.findall(r"\{\{[A-Z0-9_]+\}\}", content))
        missing = sorted(REQUIRED_RELEASE_TOKENS - found)
        unknown = sorted(found - REQUIRED_RELEASE_TOKENS)
        if missing or unknown:
            fail(f"Release template token contract mismatch in {tpl_rel} (missing={missing}, unknown={unknown})")

    proto = REPO_ROOT / "core/src/main/java/top/weixiansen574/hybridfilexfer/core/protocol/ProtocolConstants.java"
    proto_txt = proto.read_text(encoding="utf-8")
    if not (re.search(r"VERSION_CODE\s*=\s*\d+\s*;", proto_txt) and re.search(r'ENGINE_VERSION\s*=\s*"[^"]+"\s*;', proto_txt)):
        fail("Unable to parse VERSION_CODE / ENGINE_VERSION from ProtocolConstants.java")

    ok("Release & Pre-release template token contracts (18/18) and ProtocolConstants parse verified")


def check_java_file_format(jf: Path, check_star_imports: bool) -> None:
    raw = jf.read_bytes()
    if raw.startswith(b"\xef\xbb\xbf"):
        fail(f"{rel(jf)}: UTF-8 BOM is forbidden in Java source")
    if raw and not raw.endswith(b"\n"):
        fail(f"{rel(jf)}: missing final newline at EOF")
    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError as exc:
        fail(f"{rel(jf)}: invalid UTF-8 ({exc})")
        return

    for idx, line in enumerate(text.splitlines(), 1):
        if "\t" in line:
            fail(f"{rel(jf)}:{idx}: hard tab character is forbidden in Java source")
        if line.rstrip(" \t") != line:
            fail(f"{rel(jf)}:{idx}: trailing whitespace in Java source")
        if check_star_imports and re.match(r"^\s*import\s+(?:static\s+)?[A-Za-z0-9_.]+\.\*\s*;", line):
            fail(f"{rel(jf)}:{idx}: wildcard star import is disallowed by Checkstyle policy")


def check_strict_baseline_formatting() -> None:
    # 1. Core + PC Java modules (baseline is already 100% clean)
    java_count = 0
    for mod in STRICT_JAVA_MODULES:
        for jf in sorted((REPO_ROOT / mod).rglob("*.java")):
            java_count += 1
            check_java_file_format(jf, check_star_imports=False)

    # 2. Android Java: zero tabs & valid UTF-8 across entire module
    android_java_count = 0
    for jf in sorted((REPO_ROOT / "HybridFileXfer-Android/app/src").rglob("*.java")):
        android_java_count += 1
        raw = jf.read_bytes()
        if raw.startswith(b"\xef\xbb\xbf"):
            fail(f"{rel(jf)}: UTF-8 BOM is forbidden in Java source")
        try:
            text = raw.decode("utf-8")
        except UnicodeDecodeError as exc:
            fail(f"{rel(jf)}: invalid UTF-8 ({exc})")
            continue
        for idx, line in enumerate(text.splitlines(), 1):
            if "\t" in line:
                fail(f"{rel(jf)}:{idx}: hard tab character is forbidden in Java source")

    # 3. Windows batch scripts: UTF-8 without BOM
    bat_files = sorted((REPO_ROOT / "scripts").glob("*.bat"))
    for bf in bat_files:
        raw = bf.read_bytes()
        if raw.startswith(b"\xef\xbb\xbf"):
            fail(f"{rel(bf)}: UTF-8 BOM breaks Windows cmd.exe execution")
        try:
            raw.decode("utf-8")
        except UnicodeDecodeError as exc:
            fail(f"{rel(bf)}: invalid UTF-8 ({exc})")

    # 4. PowerShell scripts: valid UTF-8 (BOM expected for Windows PS 5.1 compatibility)
    ps1_files = sorted(
        list((REPO_ROOT / "scripts").glob("*.ps1"))
        + list((REPO_ROOT / ".github/scripts").glob("*.ps1"))
    )
    for pf in ps1_files:
        try:
            pf.read_bytes().decode("utf-8-sig")
        except UnicodeDecodeError as exc:
            fail(f"{rel(pf)}: invalid UTF-8 ({exc})")

    # 4b. Checkstyle XML config well-formedness & root EditorConfig presence
    checkstyle_xml = REPO_ROOT / "config/checkstyle/checkstyle.xml"
    if not checkstyle_xml.is_file():
        fail("Missing config/checkstyle/checkstyle.xml")
    else:
        try:
            ET.parse(checkstyle_xml)
        except ET.ParseError as exc:
            fail(f"config/checkstyle/checkstyle.xml: invalid XML ({exc})")

    for cfg in (".editorconfig", ".gitattributes", ".yamllint.yml", ".markdownlint-cli2.yaml"):
        if not (REPO_ROOT / cfg).is_file():
            fail(f"Missing root formatting config: {cfg}")

    # 5. Governance & Release Markdown files: UTF-8 no-BOM, no tabs, balanced fences, EOF newline
    for md_rel in GOVERNANCE_MD_PATHS:
        mp = REPO_ROOT / md_rel
        if not mp.is_file():
            fail(f"Missing governance Markdown document: {md_rel}")
            continue
        check_markdown_hygiene(mp)

    ok(
        f"Baseline formatting verified ({java_count} core/pc Java, {android_java_count} Android Java, "
        f"{len(bat_files)} bat, {len(ps1_files)} ps1, {len(GOVERNANCE_MD_PATHS)} governance docs)"
    )


def check_markdown_hygiene(mp: Path) -> None:
    raw = mp.read_bytes()
    if raw.startswith(b"\xef\xbb\xbf"):
        fail(f"{rel(mp)}: UTF-8 BOM is forbidden in Markdown")
    if raw and not raw.endswith(b"\n"):
        fail(f"{rel(mp)}: missing final newline at EOF")
    text = raw.decode("utf-8")
    fence_open = False
    for idx, line in enumerate(text.splitlines(), 1):
        if "\t" in line and not fence_open:
            fail(f"{rel(mp)}:{idx}: hard tab character in Markdown")
        if re.match(r"^\s*```", line):
            fence_open = not fence_open
    if fence_open:
        fail(f"{rel(mp)}: unclosed fenced code block (```)")


RATCHET_SUFFIXES = {
    ".java", ".kt", ".kts", ".gradle", ".xml", ".json", ".md", ".py",
    ".aidl", ".cpp", ".cc", ".c", ".h", ".hpp", ".sh", ".toml",
    ".properties", ".pro", ".yml", ".yaml",
}
RATCHET_NAMES = {".editorconfig", ".gitattributes", ".gitignore", "CMakeLists.txt", "gradlew"}


def git_records(*args: str) -> list[str]:
    proc = subprocess.run(
        ["git", "-C", str(REPO_ROOT), *args], capture_output=True, check=False,
    )
    if proc.returncode != 0:
        fail("Cannot collect Git ratchet paths; FIX: verify the Git repository and base ref")
        return []
    return proc.stdout.decode("utf-8", errors="surrogateescape").split("\0")[:-1]


def check_touched_file(rel_path: str, context: str) -> bool:
    if rel_path.startswith("third_party/"):
        return False
    p = REPO_ROOT / rel_path
    suffix = p.suffix.lower()
    if rel_path.startswith("HybridFileXferLauncher/") and (
        suffix in {".cs", ".csproj", ".sln", ".config"} or p.name == ".editorconfig"
    ):
        return False
    if not p.is_file() or (suffix not in RATCHET_SUFFIXES and p.name not in RATCHET_NAMES):
        return False
    raw = p.read_bytes()
    label = f"[{context}] {rel_path}"
    if raw.startswith(b"\xef\xbb\xbf"):
        fail(f"{label}: UTF-8 BOM forbidden")
    if b"\r\n" in raw:
        fail(f"{label}: CRLF forbidden; use LF line endings")
    elif b"\r" in raw:
        fail(f"{label}: CR line endings forbidden; FIX: save with LF line endings")
    if raw and not raw.endswith(b"\n"):
        fail(f"{label}: missing final newline at EOF")
    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError as exc:
        fail(f"{label}: invalid UTF-8 ({exc})")
        return True
    for idx, line in enumerate(text.splitlines(), 1):
        if "\t" in line:
            fail(f"{label}:{idx}: hard tab character forbidden")
        if line.rstrip(" \t") != line:
            fail(f"{label}:{idx}: trailing whitespace")
        if suffix == ".java" and re.match(
            r"^\s*import\s+(?:static\s+)?[A-Za-z0-9_.]+\.\*\s*;", line
        ):
            fail(f"{label}:{idx}: wildcard star import forbidden")
    if suffix == ".md":
        check_markdown_hygiene(p)
    return True


def check_working_tree_ratchet() -> None:
    before = len(errors)
    records = iter(git_records("status", "--porcelain=v1", "-uall", "-z"))
    if len(errors) != before:
        return
    changed = set()
    for record in records:
        status, rel_path = record[:2], record[3:]
        # With -z, renames/copies put the destination first, then the source.
        if "R" in status or "C" in status:
            next(records, None)
        changed.add(rel_path)
    checked = sum(check_touched_file(p, "Working-Tree") for p in sorted(changed))
    if len(errors) == before:
        ok(f"Working-tree strict format check passed ({checked} touched source/doc files)")


def check_pr_diff_ratchet(base_ref: str) -> None:
    before = len(errors)
    changed = git_records("diff", "--name-only", "--diff-filter=ACMR", "-z", f"{base_ref}...HEAD")
    if len(errors) != before:
        return
    if not changed:
        ok(f"Diff-ratchet format check: no modified files against {base_ref}")
        return

    checked = sum(check_touched_file(p, "PR-Diff") for p in changed)
    if len(errors) == before:
        ok(f"Diff-ratchet strict format check passed ({checked} touched source/doc files vs {base_ref})")


def main(argv: Iterable[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="HFX-Revived Format & Governance Checker")
    parser.add_argument(
        "--pr-base",
        default="",
        help="Optional Git base commit/ref for strict diff-ratchet checks on PR-modified files.",
    )
    parser.add_argument(
        "--working-tree", action="store_true",
        help="Strictly check staged, unstaged and untracked source/doc files.",
    )
    args = parser.parse_args(list(argv) if argv is not None else None)

    check_yaml_and_workflows()
    check_repo_hygiene_and_decoupling()
    check_release_templates()
    check_strict_baseline_formatting()
    if args.pr_base:
        check_pr_diff_ratchet(args.pr_base)
    if args.working_tree:
        check_working_tree_ratchet()

    print("\n=== Format & Governance Audit Summary ===")
    print(f"Total Errors: {len(errors)}")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
