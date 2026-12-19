#!/usr/bin/env python3
"""
MorphStage Stage 0 Compliance & Architectural Boundary Auditor (AC-0-10, AC-R-02, AC-G-01).

Audits:
1. License files: root LICENSE (MIT) and THIRD_PARTY_NOTICES.md (PRoot GPL-2.0 section).
2. Zero Telemetry (AC-0-10): no telemetry/analytics SDKs or external CDN links in offline assets.
3. Forbidden Source / Runtime Guardrails (AC-R-02): no dsh-go AGPL source code, no musl/Alpine rootfs URLs.
4. Platform Independence (AC-G-01): /linux-kernel/src/ has zero Android API imports.
5. Android Module Dependency Direction & Packaging (AC-G-01, AC-0-04): when /android/ exists,
   verifies module dependency rules, arm64-v8a ABI filter, and useLegacyPackaging = true.
"""

from __future__ import annotations

import json
import os
import re
import sys
from pathlib import Path
from typing import List

REPO_ROOT = Path(__file__).resolve().parent.parent

TELEMETRY_PATTERNS = [
    re.compile(r"\b(sentry\.io|mixpanel|amplitude|posthog|segment\.io|appsflyer)\b", re.I),
    re.compile(r"\b(google-analytics|firebase-analytics|firebase-crashlytics|com\.tencent\.bugly|com\.umeng)\b", re.I),
]

ANDROID_API_PATTERN = re.compile(r"\b(android\.|androidx\.|dalvik\.|com\.android\.)")
EXTERNAL_URL_PATTERN = re.compile(
    r"(?:https?|wss?)://(?!127\.0\.0\.1|localhost|\[::1\])|(?<=['\"(=])//[a-z0-9-]+(?:\.[a-z0-9-]+)+",
    re.I,
)
FORBIDDEN_ALPINE_URL_PATTERN = re.compile(r"https?://[^\s\"']*(alpinelinux|alpine-minirootfs|musl)[^\s\"']*", re.I)
FORBIDDEN_DSH_GO_PATTERN = re.compile(r"\b(github\.com/[^/\s]+/dsh-go|package\s+dshgo)\b", re.I)


def strip_kotlin_comments(text: str) -> str:
    text = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
    return re.sub(r"//[^\n]*", "", text)


def iter_source_files(base_dir: Path, suffixes: tuple[str, ...]) -> List[Path]:
    if not base_dir.exists():
        return []
    files: List[Path] = []
    for root, dirs, names in os.walk(base_dir):
        dirs[:] = [d for d in dirs if d not in {".git", ".gradle", "build", "node_modules", ".idea"}]
        for name in names:
            if name.endswith(suffixes):
                files.append(Path(root) / name)
    return sorted(files)


def audit_licenses(errors: List[str]) -> None:
    license_file = REPO_ROOT / "LICENSE"
    notices_file = REPO_ROOT / "THIRD_PARTY_NOTICES.md"

    if not license_file.is_file():
        errors.append("Missing root LICENSE file")
    else:
        text = license_file.read_text(encoding="utf-8", errors="replace")
        if "MIT License" not in text:
            errors.append("Root LICENSE does not declare MIT License")

    if not notices_file.is_file():
        errors.append("Missing root THIRD_PARTY_NOTICES.md")
    else:
        text = notices_file.read_text(encoding="utf-8", errors="replace")
        if "PRoot" not in text or "GPL-2.0" not in text:
            errors.append("THIRD_PARTY_NOTICES.md must include independent PRoot GPL-2.0 section")


def audit_linux_kernel(errors: List[str]) -> None:
    kernel_src = REPO_ROOT / "linux-kernel" / "src"
    files = iter_source_files(kernel_src, (".ts", ".js", ".mjs", ".json"))
    if not files:
        errors.append("Missing /linux-kernel/src/ source files")
        return

    for path in files:
        content = path.read_text(encoding="utf-8", errors="replace")
        if ANDROID_API_PATTERN.search(content):
            errors.append(f"[AC-G-01] Android API reference found in platform-agnostic kernel: {path}")
        for pat in TELEMETRY_PATTERNS:
            if pat.search(content):
                errors.append(f"[AC-0-10] Telemetry reference found in {path}: {pat.pattern}")
        if FORBIDDEN_DSH_GO_PATTERN.search(content):
            errors.append(f"[AC-R-02] Forbidden dsh-go AGPL source reference found in {path}")
        if FORBIDDEN_ALPINE_URL_PATTERN.search(content):
            errors.append(f"[AC-R-02] Forbidden musl/Alpine rootfs URL found in {path}")

    # Also scan linux-kernel/package.json (and lockfile if introduced in Stage 1+) for telemetry/AGPL deps
    for manifest_name in ("package.json", "package-lock.json"):
        manifest_path = REPO_ROOT / "linux-kernel" / manifest_name
        if manifest_path.is_file():
            content = manifest_path.read_text(encoding="utf-8", errors="replace")
            for pat in TELEMETRY_PATTERNS:
                if pat.search(content):
                    errors.append(f"[AC-0-10] Telemetry dependency found in {manifest_path}: {pat.pattern}")
            if FORBIDDEN_DSH_GO_PATTERN.search(content):
                errors.append(f"[AC-R-02] Forbidden dsh-go AGPL reference found in {manifest_path}")


def audit_builtin_stage(errors: List[str]) -> None:
    builtin_root = REPO_ROOT / "plugins-builtin"
    default_stage_dir = builtin_root / "default-stage"
    if not iter_source_files(default_stage_dir, (".html", ".css", ".js", ".json")):
        errors.append("Missing /plugins-builtin/default-stage/ files")
        return

    # Audit ALL built-in plugins (Stage 0 default-stage + Stage 1/2 games, chatroom, local Eruda)
    files = iter_source_files(builtin_root, (".html", ".htm", ".css", ".js", ".mjs", ".ts", ".json"))
    for path in files:
        content = path.read_text(encoding="utf-8", errors="replace")
        if EXTERNAL_URL_PATTERN.search(content):
            errors.append(f"[AC-0-10] External URL found in offline built-in plugin asset: {path}")
        for pat in TELEMETRY_PATTERNS:
            if pat.search(content):
                errors.append(f"[AC-0-10] Telemetry reference found in {path}")


def audit_android(errors: List[str], warnings: List[str]) -> None:
    android_dir = REPO_ROOT / "android"
    if not android_dir.exists():
        warnings.append("/android/ directory not yet present (skipped Android-side static checks)")
        return

    # Scan Kotlin/Java/Gradle/Version Catalog/XML sources for telemetry & forbidden URLs
    src_files = iter_source_files(android_dir, (".kt", ".java", ".kts", ".toml", ".xml"))
    for path in src_files:
        # Skip unit tests when checking negative test fixtures
        if "/test/" in path.as_posix() or "/androidTest/" in path.as_posix():
            continue
        content = path.read_text(encoding="utf-8", errors="replace")
        for pat in TELEMETRY_PATTERNS:
            if pat.search(content):
                errors.append(f"[AC-0-10] Telemetry dependency/reference in {path}")
        if FORBIDDEN_DSH_GO_PATTERN.search(content):
            errors.append(f"[AC-R-02] Forbidden dsh-go AGPL reference in {path}")
        if FORBIDDEN_ALPINE_URL_PATTERN.search(content):
            errors.append(f"[AC-R-02] Forbidden musl/Alpine rootfs URL in {path}")

    # Module dependency direction check (AC-G-01)
    core_runtime_gradle = android_dir / "core-runtime" / "build.gradle.kts"
    if core_runtime_gradle.is_file():
        text = strip_kotlin_comments(core_runtime_gradle.read_text(encoding="utf-8", errors="replace"))
        for forbidden in (":ui-browser", ":app", ":core-automation"):
            if f'"{forbidden}"' in text or f"'{forbidden}'" in text:
                errors.append(f"[AC-G-01] :core-runtime must NOT depend on {forbidden}")

    core_auto_gradle = android_dir / "core-automation" / "build.gradle.kts"
    if core_auto_gradle.is_file():
        text = strip_kotlin_comments(core_auto_gradle.read_text(encoding="utf-8", errors="replace"))
        for forbidden in (":ui-browser", ":app"):
            if f'"{forbidden}"' in text or f"'{forbidden}'" in text:
                errors.append(f"[AC-G-01] :core-automation must NOT depend on {forbidden}")

    ui_browser_gradle = android_dir / "ui-browser" / "build.gradle.kts"
    if ui_browser_gradle.is_file():
        text = strip_kotlin_comments(ui_browser_gradle.read_text(encoding="utf-8", errors="replace"))
        if '":app"' in text or "':app'" in text:
            errors.append("[AC-G-01] :ui-browser must NOT depend on :app")

    app_gradle = android_dir / "app" / "build.gradle.kts"
    if app_gradle.is_file():
        text = strip_kotlin_comments(app_gradle.read_text(encoding="utf-8", errors="replace"))
        if not re.search(r"abiFilters\b[^\n]*arm64-v8a", text):
            errors.append("[AC-0-04] :app/build.gradle.kts must restrict abiFilters to arm64-v8a")
        if not re.search(r"useLegacyPackaging\s*=\s*true\b", text):
            errors.append("[AC-0-04] :app/build.gradle.kts must set useLegacyPackaging = true")


def audit_rootfs_manifest(errors: List[str], warnings: List[str]) -> None:
    manifest_file = REPO_ROOT / "scripts" / "rootfs-manifest.json"
    if not manifest_file.is_file():
        errors.append("Missing scripts/rootfs-manifest.json")
        return

    try:
        data = json.loads(manifest_file.read_text(encoding="utf-8"))
    except Exception as exc:
        errors.append(f"Invalid JSON in scripts/rootfs-manifest.json: {exc}")
        return

    if data.get("arch") != "arm64-v8a":
        errors.append(f"[AC-0-04] rootfs-manifest.json arch must be arm64-v8a, got {data.get('arch')!r}")
    if data.get("libc") != "glibc":
        errors.append(f"[AC-R-02] rootfs-manifest.json libc must be glibc (no musl/Alpine), got {data.get('libc')!r}")

    mirrors = data.get("mirrors")
    if not isinstance(mirrors, list) or not mirrors:
        errors.append("rootfs-manifest.json must declare at least one HTTPS mirror URL")
    else:
        for url in mirrors:
            if not isinstance(url, str) or not url.startswith("https://"):
                errors.append(f"rootfs-manifest.json mirror must use HTTPS: {url!r}")
            elif FORBIDDEN_ALPINE_URL_PATTERN.search(url):
                errors.append(f"[AC-R-02] Forbidden musl/Alpine URL in rootfs-manifest.json: {url}")

    sha256 = data.get("sha256", "")
    if sha256 == "":
        warnings.append("scripts/rootfs-manifest.json sha256 is empty (run build-rootfs-arm64.yml and lock SHA-256 before device release)")
    elif not isinstance(sha256, str) or not re.fullmatch(r"[0-9a-f]{64}", sha256):
        errors.append(f"rootfs-manifest.json sha256 must be empty or 64 lowercase hex chars, got {sha256!r}")


def main() -> int:
    errors: List[str] = []
    warnings: List[str] = []

    audit_licenses(errors)
    audit_linux_kernel(errors)
    audit_builtin_stage(errors)
    audit_rootfs_manifest(errors, warnings)
    audit_android(errors, warnings)

    for warn in warnings:
        print(f"WARN: {warn}")

    if errors:
        print(f"COMPLIANCE AUDIT FAILED ({len(errors)} issue(s)):", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 1

    print("COMPLIANCE AUDIT PASSED (AC-0-10 zero telemetry, AC-R-02 license/guardrails, AC-G-01 boundaries)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
