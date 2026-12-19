#!/usr/bin/env python3
"""
MorphStage Stage 0 (WBS 0.2 / AC-0-04) 16 KB ELF Page Alignment & APK ABI Auditor.

Checks:
1. ELF64 binary is little-endian AArch64 (e_machine == 183 / EM_AARCH64).
2. Every PT_LOAD program header has p_align >= 16384 (0x4000, 16 KB) and p_align % 16384 == 0.
3. For APK files: all native libraries under lib/ are strictly arm64-v8a only,
   and every packaged .so satisfies the 16 KB ELF alignment requirement.

Usage:
  python3 scripts/check_16kb_alignment.py --self-test
  python3 scripts/check_16kb_alignment.py path/to/libproot.so
  python3 scripts/check_16kb_alignment.py --apk path/to/app-debug.apk
"""

from __future__ import annotations

import argparse
import os
import struct
import sys
import tempfile
import zipfile
from dataclasses import dataclass
from typing import List, Tuple

ELF_MAGIC = b"\x7fELF"
ELFCLASS64 = 2
ELFDATA2LSB = 1
EM_AARCH64 = 183
PT_LOAD = 1
MIN_PAGE_ALIGN = 16384  # 16 KB


@dataclass
class ElfAuditResult:
    name: str
    ok: bool
    errors: List[str]
    load_alignments: List[int]


def audit_elf_bytes(data: bytes, name: str) -> ElfAuditResult:
    errors: List[str] = []
    load_alignments: List[int] = []

    if len(data) < 64:
        return ElfAuditResult(name, False, ["File too small to be a valid ELF64 binary (< 64 bytes)"], [])

    if data[:4] != ELF_MAGIC:
        return ElfAuditResult(name, False, ["Invalid ELF magic header"], [])

    ei_class = data[4]
    ei_data = data[5]
    if ei_class != ELFCLASS64:
        errors.append(f"Expected ELFCLASS64 (2), got {ei_class}")
    if ei_data != ELFDATA2LSB:
        errors.append(f"Expected little-endian ELFDATA2LSB (1), got {ei_data}")
    if errors:
        return ElfAuditResult(name, False, errors, [])

    # ELF64 header fields (little-endian)
    # e_type(H), e_machine(H), e_version(I), e_entry(Q), e_phoff(Q), e_shoff(Q),
    # e_flags(I), e_ehsize(H), e_phentsize(H), e_phnum(H)
    e_type, e_machine, _e_ver, _e_entry, e_phoff, _e_shoff, _e_flags, _e_ehsize, e_phentsize, e_phnum = (
        struct.unpack_from("<HHIQQQIHHH", data, 16)
    )

    if e_machine != EM_AARCH64:
        errors.append(f"Expected EM_AARCH64 ({EM_AARCH64}), got e_machine={e_machine}")

    if e_phnum == 0 or e_phentsize < 56:
        errors.append(f"Invalid ELF64 program header table (e_phnum={e_phnum}, e_phentsize={e_phentsize})")
        return ElfAuditResult(name, False, errors, [])

    for idx in range(e_phnum):
        offset = e_phoff + idx * e_phentsize
        if offset + 56 > len(data):
            errors.append(f"Program header {idx} truncated at offset {offset}")
            break
        # Elf64_Phdr: p_type(I), p_flags(I), p_offset(Q), p_vaddr(Q), p_paddr(Q),
        # p_filesz(Q), p_memsz(Q), p_align(Q)
        p_type, _p_flags, p_offset, p_vaddr, _p_paddr, _p_filesz, _p_memsz, p_align = struct.unpack_from(
            "<IIQQQQQQ", data, offset
        )
        if p_type == PT_LOAD:
            load_alignments.append(p_align)
            if p_align < MIN_PAGE_ALIGN or (p_align % MIN_PAGE_ALIGN) != 0:
                errors.append(
                    f"PT_LOAD[{idx}] p_align={p_align} (0x{p_align:x}) < 16384 (16 KB) or not 16 KB aligned"
                )
            elif (p_offset % MIN_PAGE_ALIGN) != (p_vaddr % MIN_PAGE_ALIGN):
                errors.append(
                    f"PT_LOAD[{idx}] p_offset (0x{p_offset:x}) and p_vaddr (0x{p_vaddr:x}) congruent mod 16 KB failed"
                )

    if not load_alignments:
        errors.append("No PT_LOAD segments found in ELF64 binary")

    return ElfAuditResult(name, len(errors) == 0, errors, load_alignments)


def audit_apk(
    apk_path: str,
    require_native_libs: bool = False,
    required_libs: List[str] | None = None,
    min_lib_sizes: dict[str, int] | None = None,
    forbidden_texts: dict[str, bytes] | None = None,
) -> Tuple[bool, List[str], List[ElfAuditResult]]:
    errors: List[str] = []
    elf_results: List[ElfAuditResult] = []
    required_libs = required_libs or []
    min_lib_sizes = min_lib_sizes or {}
    forbidden_texts = forbidden_texts or {}

    if not os.path.isfile(apk_path):
        return False, [f"APK file not found: {apk_path}"], []

    with zipfile.ZipFile(apk_path, "r") as zf:
        lib_entries = [name for name in zf.namelist() if name.startswith("lib/") and name.endswith(".so")]
        abis = sorted({entry.split("/")[1] for entry in lib_entries if len(entry.split("/")) >= 3})

        disallowed_abis = [abi for abi in abis if abi != "arm64-v8a"]
        if disallowed_abis:
            errors.append(f"Disallowed ABIs found in APK (only arm64-v8a permitted): {disallowed_abis}")

        if require_native_libs and not lib_entries:
            errors.append("No native .so libraries found in APK (expected arm64-v8a native libs)")

        arm64_sizes: dict[str, int] = {}
        arm64_bytes: dict[str, bytes] = {}
        for entry in lib_entries:
            info = zf.getinfo(entry)
            raw = zf.read(entry)
            if entry.startswith("lib/arm64-v8a/"):
                base = os.path.basename(entry)
                arm64_sizes[base] = info.file_size
                arm64_bytes[base] = raw
            res = audit_elf_bytes(raw, entry)
            elf_results.append(res)
            if not res.ok:
                errors.extend(f"{entry}: {e}" for e in res.errors)

        for req_lib in required_libs:
            if req_lib not in arm64_sizes:
                errors.append(f"Required arm64-v8a native library missing from APK: lib/arm64-v8a/{req_lib}")

        for lib_name, min_bytes in min_lib_sizes.items():
            actual = arm64_sizes.get(lib_name)
            if actual is None:
                errors.append(f"Required arm64-v8a native library missing for size check: lib/arm64-v8a/{lib_name}")
            elif actual < min_bytes:
                errors.append(
                    f"lib/arm64-v8a/{lib_name} too small ({actual} B < {min_bytes} B; stub binary packaged?)"
                )

        for lib_name, needle in forbidden_texts.items():
            raw = arm64_bytes.get(lib_name)
            if raw is None:
                errors.append(f"Required arm64-v8a native library missing for marker check: lib/arm64-v8a/{lib_name}")
            elif needle in raw:
                errors.append(
                    f"lib/arm64-v8a/{lib_name} contains forbidden fixture/stub marker ({needle.decode('utf-8', 'replace')!r})"
                )

    return len(errors) == 0, errors, elf_results


def _build_synthetic_elf(e_machine: int, p_align: int) -> bytes:
    """Constructs a minimal ELF64 little-endian header + 1 PT_LOAD phdr for self-testing."""
    e_ident = ELF_MAGIC + bytes([ELFCLASS64, ELFDATA2LSB, 1, 0]) + bytes(8)
    ehdr_rest = struct.pack(
        "<HHIQQQIHHHHHH",
        3,          # ET_DYN
        e_machine,
        1,          # EV_CURRENT
        0,          # e_entry
        64,         # e_phoff
        0,          # e_shoff
        0,          # e_flags
        64,         # e_ehsize
        56,         # e_phentsize
        1,          # e_phnum
        0,          # e_shentsize
        0,          # e_shnum
        0,          # e_shstrndx
    )
    phdr = struct.pack(
        "<IIQQQQQQ",
        PT_LOAD,
        5,          # PF_R | PF_X
        0,          # p_offset
        0,          # p_vaddr
        0,          # p_paddr
        120,        # p_filesz
        120,        # p_memsz
        p_align,
    )
    return e_ident + ehdr_rest + phdr


def run_self_test() -> int:
    valid_elf = _build_synthetic_elf(EM_AARCH64, 16384)
    res_ok = audit_elf_bytes(valid_elf, "synthetic_16k_arm64.so")
    assert res_ok.ok, f"Expected valid 16KB ELF to pass, got {res_ok.errors}"

    bad_align_elf = _build_synthetic_elf(EM_AARCH64, 4096)
    res_4k = audit_elf_bytes(bad_align_elf, "synthetic_4k_arm64.so")
    assert not res_4k.ok, "Expected 4KB aligned ELF to fail"

    bad_arch_elf = _build_synthetic_elf(62, 16384)  # EM_X86_64
    res_arch = audit_elf_bytes(bad_arch_elf, "synthetic_x86_64.so")
    assert not res_arch.ok, "Expected x86_64 ELF to fail"

    with tempfile.TemporaryDirectory(prefix="morphstage-elf-selftest-") as tmpdir:
        good_apk = os.path.join(tmpdir, "good.apk")
        with zipfile.ZipFile(good_apk, "w") as zf:
            zf.writestr("lib/arm64-v8a/libproot.so", valid_elf)
        ok, errs, _ = audit_apk(good_apk, require_native_libs=True)
        assert ok, f"Expected valid arm64 APK to pass, got {errs}"

        bad_abi_apk = os.path.join(tmpdir, "bad_abi.apk")
        with zipfile.ZipFile(bad_abi_apk, "w") as zf:
            zf.writestr("lib/arm64-v8a/libproot.so", valid_elf)
            zf.writestr("lib/x86_64/libfoo.so", bad_arch_elf)
        ok2, errs2, _ = audit_apk(bad_abi_apk, require_native_libs=True)
        assert not ok2 and any("Disallowed ABIs" in e for e in errs2), "Expected multi-ABI APK to fail"

        ok3, errs3, _ = audit_apk(good_apk, required_libs=["libproot.so", "libproot-loader.so"])
        assert not ok3 and any("libproot-loader.so" in e for e in errs3), "Expected missing required lib to fail"

        ok4, errs4, _ = audit_apk(good_apk, min_lib_sizes={"libproot.so": 20000})
        assert not ok4 and any("too small" in e for e in errs4), "Expected undersized stub lib to fail"

        stub_apk = os.path.join(tmpdir, "stub.apk")
        with zipfile.ZipFile(stub_apk, "w") as zf:
            zf.writestr("lib/arm64-v8a/libproot-loader.so", valid_elf + b"MorphStage loader shim fixture")
        ok5, errs5, _ = audit_apk(stub_apk, forbidden_texts={"libproot-loader.so": b"MorphStage loader shim fixture"})
        assert not ok5 and any("forbidden fixture/stub marker" in e for e in errs5), "Expected stub marker to fail"

    print("check_16kb_alignment.py self-test: ALL PASSED (8/8 cases)")
    return 0


def parse_min_lib_sizes(items: List[str]) -> dict[str, int]:
    parsed: dict[str, int] = {}
    for item in items:
        if "=" not in item:
            raise ValueError(f"Invalid --min-lib-size format (expected NAME=BYTES): {item}")
        name, raw_bytes = item.split("=", 1)
        parsed[name.strip()] = int(raw_bytes.strip())
    return parsed


def parse_forbidden_texts(items: List[str]) -> dict[str, bytes]:
    parsed: dict[str, bytes] = {}
    for item in items:
        if "=" not in item:
            raise ValueError(f"Invalid --forbid-text format (expected NAME=TEXT): {item}")
        name, text = item.split("=", 1)
        parsed[name.strip()] = text.encode("utf-8")
    return parsed


def main() -> int:
    parser = argparse.ArgumentParser(description="Audit ELF64 AArch64 16 KB page alignment and APK ABI")
    parser.add_argument("files", nargs="*", help="ELF binary files to audit")
    parser.add_argument("--apk", help="Path to an Android APK archive to audit")
    parser.add_argument(
        "--require-native-libs",
        action="store_true",
        help="Fail APK check if no native .so libraries are packaged yet",
    )
    parser.add_argument(
        "--require-lib",
        action="append",
        default=[],
        help="Require specific arm64-v8a .so basename in APK (repeatable)",
    )
    parser.add_argument(
        "--min-lib-size",
        action="append",
        default=[],
        help="Require minimum uncompressed byte size for arm64-v8a .so, e.g. libproot.so=20000 (repeatable)",
    )
    parser.add_argument(
        "--forbid-text",
        action="append",
        default=[],
        help="Fail if arm64-v8a .so contains stub marker substring, e.g. libproot-loader.so=fixture (repeatable)",
    )
    parser.add_argument("--self-test", action="store_true", help="Run built-in unit self-test")
    args = parser.parse_args()

    if args.self_test:
        return run_self_test()

    if not args.apk and not args.files:
        parser.print_help()
        return 2

    all_ok = True

    if args.apk:
        min_sizes = parse_min_lib_sizes(args.min_lib_size)
        forbidden = parse_forbidden_texts(args.forbid_text)
        ok, errs, elf_results = audit_apk(
            args.apk,
            require_native_libs=args.require_native_libs,
            required_libs=args.require_lib,
            min_lib_sizes=min_sizes,
            forbidden_texts=forbidden,
        )
        print(f"[APK] {args.apk}: {'PASS' if ok else 'FAIL'} ({len(elf_results)} native .so audited)")
        for res in elf_results:
            aligns = ", ".join(f"0x{a:x}" for a in res.load_alignments)
            print(f"  - {res.name}: {'OK' if res.ok else 'FAIL'} (PT_LOAD p_align: {aligns or 'none'})")
        for err in errs:
            print(f"  ERROR: {err}", file=sys.stderr)
        if not ok:
            all_ok = False

    for file_path in args.files:
        with open(file_path, "rb") as fh:
            res = audit_elf_bytes(fh.read(), file_path)
        aligns = ", ".join(f"0x{a:x}" for a in res.load_alignments)
        print(f"[ELF] {file_path}: {'PASS' if res.ok else 'FAIL'} (PT_LOAD p_align: {aligns or 'none'})")
        for err in res.errors:
            print(f"  ERROR: {err}", file=sys.stderr)
        if not res.ok:
            all_ok = False

    return 0 if all_ok else 1


if __name__ == "__main__":
    sys.exit(main())
