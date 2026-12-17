#!/usr/bin/env python3
"""
Verify Android APK 16 KB ELF page alignment (all ABIs), uncompressed ZIP 16 KB alignment,
zipalign -c -P 16 -v 4 verification, and targetSdk == 34 lock (HFX-Revived v4.5-0 M-0a / TC-02).

Zero third-party dependencies (Python 3 stdlib only).
"""

from __future__ import annotations

import argparse
import os
import re
import shutil
import struct
import subprocess
import sys
import zipfile
from pathlib import Path

PAGE_16K = 16384


def parse_elf_pt_loads(blob: bytes) -> tuple[int, list[tuple[int, int, int, bool]]]:
    if blob[:4] != b"\x7fELF":
        raise ValueError("Not an ELF binary")
    elf_class = blob[4]
    endian = "<" if blob[5] == 1 else ">"
    if elf_class == 2:
        phoff = struct.unpack_from(endian + "Q", blob, 32)[0]
        phentsize, phnum = struct.unpack_from(endian + "HH", blob, 54)
    elif elf_class == 1:
        phoff = struct.unpack_from(endian + "I", blob, 28)[0]
        phentsize, phnum = struct.unpack_from(endian + "HH", blob, 42)
    else:
        raise ValueError(f"Unsupported ELF class: {elf_class}")

    loads: list[tuple[int, int, int, bool]] = []
    for idx in range(phnum):
        off = phoff + idx * phentsize
        p_type = struct.unpack_from(endian + "I", blob, off)[0]
        if p_type != 1:  # PT_LOAD
            continue
        if elf_class == 2:
            p_offset, p_vaddr = struct.unpack_from(endian + "QQ", blob, off + 8)
            p_align = struct.unpack_from(endian + "Q", blob, off + 48)[0]
        else:
            p_offset, p_vaddr = struct.unpack_from(endian + "II", blob, off + 4)
            p_align = struct.unpack_from(endian + "I", blob, off + 28)[0]
        congruent = ((p_vaddr - p_offset) % PAGE_16K) == 0
        loads.append((p_align, p_offset, p_vaddr, congruent))
    return elf_class, loads


def find_build_tool(tool_name: str) -> Path | None:
    exe_names = [f"{tool_name}.exe", tool_name] if os.name == "nt" else [tool_name]
    sdk_roots = [
        os.environ.get("ANDROID_HOME"),
        os.environ.get("ANDROID_SDK_ROOT"),
        str(Path.home() / "AppData/Local/Android/Sdk"),
        str(Path.home() / "Android/Sdk"),
    ]
    candidates: list[tuple[tuple[int, ...], Path]] = []
    for root in sdk_roots:
        if not root:
            continue
        bt_dir = Path(root) / "build-tools"
        if not bt_dir.is_dir():
            continue
        for ver_dir in bt_dir.iterdir():
            if not ver_dir.is_dir():
                continue
            parts = tuple(int(x) for x in re.findall(r"\d+", ver_dir.name))
            if not parts or parts[0] < 35:
                continue
            for exe in exe_names:
                p = ver_dir / exe
                if p.is_file():
                    candidates.append((parts, p))
    if candidates:
        candidates.sort(key=lambda item: item[0], reverse=True)
        return candidates[0][1]
    which = shutil.which(tool_name)
    return Path(which) if which else None


def verify_apk(apk_path: Path, expected_target_sdk: int | None, skip_zipalign: bool) -> int:
    if not apk_path.is_file():
        print(f"[FAIL] APK not found: {apk_path}")
        return 1

    errors: list[str] = []
    so_count = 0
    pass_so_count = 0
    total_loads = 0
    pass_loads = 0

    with zipfile.ZipFile(apk_path, "r") as zf, apk_path.open("rb") as raw:
        for zi in zf.infolist():
            if not zi.filename.endswith(".so"):
                continue
            so_count += 1
            blob = zf.read(zi)
            elf_class, loads = parse_elf_pt_loads(blob)
            raw.seek(zi.header_offset)
            lhdr = raw.read(30)
            if lhdr[:4] != b"PK\x03\x04":
                errors.append(f"{zi.filename}: invalid ZIP local header")
                continue
            name_len, extra_len = struct.unpack_from("<HH", lhdr, 26)
            data_offset = zi.header_offset + 30 + name_len + extra_len
            uncompressed = zi.compress_type == 0
            zip_16k = (data_offset % PAGE_16K) == 0

            so_ok = uncompressed and zip_16k and len(loads) > 0
            align_strs = []
            for p_align, p_off, p_vaddr, congruent in loads:
                total_loads += 1
                is_16k_load = (p_align >= PAGE_16K) and ((p_align % PAGE_16K) == 0) and congruent
                align_strs.append(f"{hex(p_align)}{'' if congruent else '(incongruent)'}")
                if is_16k_load:
                    pass_loads += 1
                else:
                    so_ok = False
                    errors.append(
                        f"{zi.filename}: PT_LOAD failed 16KB check (p_align={hex(p_align)}, "
                        f"p_offset={hex(p_off)}, p_vaddr={hex(p_vaddr)}, congruent={congruent})"
                    )
            if not uncompressed:
                errors.append(f"{zi.filename}: compressed in APK (compress_type={zi.compress_type})")
            if not zip_16k:
                errors.append(f"{zi.filename}: ZIP data offset {data_offset} not 16KB aligned (mod={data_offset % PAGE_16K})")

            status = "PASS" if so_ok else "FAIL"
            if so_ok:
                pass_so_count += 1
            print(
                f"[{status}] {zi.filename} | ELF{32 if elf_class == 1 else 64} | "
                f"PT_LOAD=[{', '.join(align_strs)}] | uncompressed={uncompressed} | zip_mod16k={data_offset % PAGE_16K}"
            )

    if so_count == 0:
        errors.append("No .so libraries found inside APK")

    # zipalign -c -P 16 -v 4 check
    if not skip_zipalign:
        zipalign = find_build_tool("zipalign")
        if zipalign is None:
            errors.append("zipalign (build-tools >= 35) not found in ANDROID_HOME/PATH")
        else:
            proc = subprocess.run(
                [str(zipalign), "-c", "-P", "16", "-v", "4", str(apk_path)],
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
            )
            if proc.returncode == 0:
                print(f"[PASS] {zipalign.name} -c -P 16 -v 4 succeeded ({zipalign.parent.name})")
            else:
                errors.append(
                    f"zipalign -c -P 16 -v 4 failed (rc={proc.returncode}): "
                    f"{(proc.stdout + proc.stderr).strip()[-400:]}"
                )

    # targetSdk verification via aapt2 dump badging
    if expected_target_sdk is not None:
        aapt2 = find_build_tool("aapt2")
        if aapt2 is None:
            errors.append("aapt2 (build-tools >= 35) not found to verify targetSdkVersion")
        else:
            proc = subprocess.run(
                [str(aapt2), "dump", "badging", str(apk_path)],
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
            )
            if proc.returncode != 0:
                errors.append(f"aapt2 dump badging failed (rc={proc.returncode})")
            else:
                m_target = re.search(r"targetSdkVersion:'(\d+)'", proc.stdout)
                m_min = re.search(r"(?:minSdkVersion|sdkVersion):'(\d+)'", proc.stdout)
                m_compile = re.search(r"compileSdkVersion='(\d+)'", proc.stdout)
                actual_target = int(m_target.group(1)) if m_target else -1
                if actual_target != expected_target_sdk:
                    errors.append(f"targetSdkVersion mismatch: expected {expected_target_sdk}, got {actual_target}")
                else:
                    print(
                        f"[PASS] APK SDK metadata: minSdk={m_min.group(1) if m_min else '?'}, "
                        f"targetSdk={actual_target} (locked == {expected_target_sdk}), "
                        f"compileSdk={m_compile.group(1) if m_compile else '?'}"
                    )

    print(
        f"\n=== 16KB ELF Gate Summary ===\n"
        f"APK: {apk_path}\n"
        f"Libraries passed: {pass_so_count}/{so_count} | PT_LOAD segments passed: {pass_loads}/{total_loads}\n"
        f"Total Errors: {len(errors)}"
    )
    for err in errors:
        print(f"  - {err}")
    return 1 if errors else 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Verify APK 16 KB ELF alignment and targetSdk lock.")
    parser.add_argument("apk", type=Path, help="Path to APK file")
    parser.add_argument("--expected-target-sdk", type=int, default=34, help="Expected targetSdkVersion (default: 34)")
    parser.add_argument("--skip-zipalign", action="store_true", help="Skip zipalign check")
    args = parser.parse_args()
    return verify_apk(args.apk, args.expected_target_sdk, args.skip_zipalign)


if __name__ == "__main__":
    sys.exit(main())
