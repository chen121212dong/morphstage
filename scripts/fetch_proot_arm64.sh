#!/usr/bin/env bash
# MorphStage Stage 0 (WBS 0.2 / AC-0-04 / AC-R-02)
# Verified arm64-v8a PRoot + loader packaging helper.
#
# Policy:
# - NEVER install unverified binaries into jniLibs/arm64-v8a/.
# - PRoot is licensed under GPL-2.0 (independent from MorphStage MIT).
#   Whenever PRoot binaries are packaged/distributed, matching GPL-2.0 license text,
#   source archive reference, and build flags MUST be recorded in THIRD_PARTY_NOTICES.md.
#
# Usage:
#   # Validate & install locally built or downloaded PRoot binaries (16 KB page-aligned):
#   PROOT_BIN=/path/to/libproot.so PROOT_LOADER_BIN=/path/to/libproot-loader.so ./scripts/fetch_proot_arm64.sh
#
#   # Or inspect existing jniLibs/arm64-v8a/ binaries:
#   ./scripts/fetch_proot_arm64.sh --verify-only

set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TARGET_DIR="${TARGET_DIR:-${REPO_ROOT}/android/core-runtime/src/main/jniLibs/arm64-v8a}"
CHECKER="${REPO_ROOT}/scripts/check_16kb_alignment.py"

if [[ "${1:-}" == "--verify-only" ]]; then
  if [[ ! -f "${TARGET_DIR}/libproot.so" ]]; then
    echo "INFO: ${TARGET_DIR}/libproot.so not installed yet."
    echo "      Supply 16 KB aligned arm64-v8a PRoot binaries before device sideloading:"
    echo "      PROOT_BIN=/path/to/proot PROOT_LOADER_BIN=/path/to/loader $0"
    exit 0
  fi
  python3 "${CHECKER}" "${TARGET_DIR}/libproot.so"
  if [[ -f "${TARGET_DIR}/libproot-loader.so" ]]; then
    python3 "${CHECKER}" "${TARGET_DIR}/libproot-loader.so"
  fi
  exit 0
fi

if [[ -z "${PROOT_BIN:-}" ]]; then
  cat <<'EOF'
Usage:
  PROOT_BIN=/path/to/arm64-proot [PROOT_LOADER_BIN=/path/to/arm64-loader] ./scripts/fetch_proot_arm64.sh
  ./scripts/fetch_proot_arm64.sh --verify-only

Notes for building 16 KB aligned PRoot (arm64-v8a, GPL-2.0):
  1. Upstream reference: https://github.com/termux/proot (GPL-2.0)
  2. Automated cloud build: .github/workflows/build-proot-arm64.yml (uses scripts/build_proot_arm64.sh)
  3. Link with Android NDK r27+ using: LDFLAGS="-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384"
  4. Record exact commit/tag, SHA-256 checksums, and source archive link in THIRD_PARTY_NOTICES.md.
EOF
  exit 2
fi

if [[ ! -f "${PROOT_BIN}" ]]; then
  echo "ERROR: PROOT_BIN not found: ${PROOT_BIN}" >&2
  exit 1
fi

echo "[1/3] Auditing 16 KB ELF64 AArch64 alignment of PROOT_BIN..."
python3 "${CHECKER}" "${PROOT_BIN}"

if [[ -n "${PROOT_LOADER_BIN:-}" ]]; then
  if [[ ! -f "${PROOT_LOADER_BIN}" ]]; then
    echo "ERROR: PROOT_LOADER_BIN not found: ${PROOT_LOADER_BIN}" >&2
    exit 1
  fi
  echo "[1b/3] Auditing 16 KB ELF64 AArch64 alignment of PROOT_LOADER_BIN..."
  python3 "${CHECKER}" "${PROOT_LOADER_BIN}"
fi

echo "[2/3] Installing into ${TARGET_DIR}..."
mkdir -p "${TARGET_DIR}"
install -m 0755 "${PROOT_BIN}" "${TARGET_DIR}/libproot.so"
if [[ -n "${PROOT_LOADER_BIN:-}" ]]; then
  install -m 0755 "${PROOT_LOADER_BIN}" "${TARGET_DIR}/libproot-loader.so"
fi

echo "[3/3] SHA-256 checksums (record in THIRD_PARTY_NOTICES.md before release):"
sha256sum "${TARGET_DIR}/libproot.so"
if [[ -f "${TARGET_DIR}/libproot-loader.so" ]]; then
  sha256sum "${TARGET_DIR}/libproot-loader.so"
fi
echo "DONE: arm64-v8a PRoot native binaries verified and staged."
