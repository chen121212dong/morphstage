#!/usr/bin/env bash
# MorphStage Stage 0 (WBS 0.2 / AC-0-04 / AC-R-02)
# Cross-compiles real 16 KB page-aligned arm64-v8a PRoot + unbundled loader
# using Android NDK (r27+), statically linked against talloc.
#
# Upstream sources (pinned by SHA-256, archived alongside binaries for GPL-2.0 compliance):
#   - termux/proot v5.1.107.105 (GPL-2.0)
#   - Samba talloc 2.5.0        (LGPL-3.0-or-later)
#
# Usage (intended for GitHub Actions / Linux x86_64 host with Android NDK):
#   ANDROID_NDK_HOME=/path/to/ndk ./scripts/build_proot_arm64.sh --out dist-proot-arm64

set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CHECKER="${REPO_ROOT}/scripts/check_16kb_alignment.py"

PROOT_VERSION="5.1.107.105"
PROOT_ZIP_URL="https://github.com/termux/proot/archive/v${PROOT_VERSION}.zip"
PROOT_ZIP_SHA256="d41ccba799f2998b19f13b89cf1bcc756cdd1f264f8d74f41fbf6bcf77990971"

TALLOC_VERSION="2.5.0"
TALLOC_URL="https://www.samba.org/ftp/talloc/talloc-${TALLOC_VERSION}.tar.gz"
TALLOC_SHA256="912afa237510ae542a7733998eb18a12bcda35ab6729c8e2ddb43e8d0ebab007"

API_LEVEL="${ANDROID_API_LEVEL:-26}"
OUT_DIR="${REPO_ROOT}/dist-proot-arm64"
INSTALL_JNILIBS="false"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --out)
      OUT_DIR="$2"
      shift 2
      ;;
    --install-jnilibs)
      INSTALL_JNILIBS="true"
      shift
      ;;
    --api)
      API_LEVEL="$2"
      shift 2
      ;;
    *)
      echo "Unknown argument: $1" >&2
      exit 2
      ;;
  esac
done

mkdir -p "${OUT_DIR}"
OUT_DIR="$(cd "${OUT_DIR}" && pwd)"

NDK_DIR="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-${ANDROID_NDK:-}}}"
if [[ -z "${NDK_DIR}" || ! -d "${NDK_DIR}" ]]; then
  for candidate in \
    "${ANDROID_HOME:-/usr/local/lib/android/sdk}"/ndk/* \
    /usr/local/lib/android/sdk/ndk/*; do
    if [[ -d "${candidate}/toolchains/llvm/prebuilt/linux-x86_64" ]]; then
      NDK_DIR="${candidate}"
    fi
  done
fi

if [[ -z "${NDK_DIR}" || ! -d "${NDK_DIR}" ]]; then
  echo "ERROR: Android NDK not found. Set ANDROID_NDK_HOME." >&2
  exit 1
fi

TOOLCHAIN="${NDK_DIR}/toolchains/llvm/prebuilt/linux-x86_64"
if [[ ! -d "${TOOLCHAIN}" ]]; then
  echo "ERROR: NDK LLVM toolchain not found under ${TOOLCHAIN}" >&2
  exit 1
fi

export CC="${TOOLCHAIN}/bin/aarch64-linux-android${API_LEVEL}-clang"
export CXX="${TOOLCHAIN}/bin/aarch64-linux-android${API_LEVEL}-clang++"
export AR="${TOOLCHAIN}/bin/llvm-ar"
export RANLIB="${TOOLCHAIN}/bin/llvm-ranlib"
export STRIP="${TOOLCHAIN}/bin/llvm-strip"
export OBJCOPY="${TOOLCHAIN}/bin/llvm-objcopy"
export OBJDUMP="${TOOLCHAIN}/bin/llvm-objdump"
export READELF="${TOOLCHAIN}/bin/llvm-readelf"

for tool in "${CC}" "${AR}" "${STRIP}" "${OBJCOPY}" "${OBJDUMP}" "${READELF}"; do
  if [[ ! -x "${tool}" ]]; then
    echo "ERROR: Missing NDK tool: ${tool}" >&2
    exit 1
  fi
done

WORK_DIR="$(mktemp -d)"
trap 'rm -rf "${WORK_DIR}"' EXIT

mkdir -p "${OUT_DIR}/sources" "${WORK_DIR}/prefix/include" "${WORK_DIR}/prefix/lib"

echo "=========================================="
echo "Building 16 KB aligned arm64-v8a PRoot"
echo "  NDK:    ${NDK_DIR}"
echo "  CC:     ${CC}"
echo "  PRoot:  v${PROOT_VERSION} (GPL-2.0)"
echo "  talloc: ${TALLOC_VERSION} (LGPL-3.0-or-later)"
echo "  Out:    ${OUT_DIR}"
echo "=========================================="

echo "[1/5] Downloading & verifying upstream source archives..."
curl -fsSL -o "${WORK_DIR}/talloc-${TALLOC_VERSION}.tar.gz" "${TALLOC_URL}"
echo "${TALLOC_SHA256}  ${WORK_DIR}/talloc-${TALLOC_VERSION}.tar.gz" | sha256sum -c -

curl -fsSL -o "${WORK_DIR}/proot-v${PROOT_VERSION}.zip" "${PROOT_ZIP_URL}"
echo "${PROOT_ZIP_SHA256}  ${WORK_DIR}/proot-v${PROOT_VERSION}.zip" | sha256sum -c -

cp "${WORK_DIR}/talloc-${TALLOC_VERSION}.tar.gz" "${OUT_DIR}/sources/"
cp "${WORK_DIR}/proot-v${PROOT_VERSION}.zip" "${OUT_DIR}/sources/"
# Archive the build script (which embeds the talloc replace.h glue & exact build flags)
# alongside upstream tarballs to fulfill GPL/LGPL corresponding-build-scripts obligations.
cp "${REPO_ROOT}/scripts/build_proot_arm64.sh" "${OUT_DIR}/sources/"

echo "[2/5] Cross-compiling static libtalloc.a (arm64-v8a, direct NDK compile without waf)..."
tar -xzf "${WORK_DIR}/talloc-${TALLOC_VERSION}.tar.gz" -C "${WORK_DIR}"
pushd "${WORK_DIR}/talloc-${TALLOC_VERSION}" >/dev/null
cat <<'EOF' > replace.h
#ifndef _MORPHSTAGE_TALLOC_REPLACE_H
#define _MORPHSTAGE_TALLOC_REPLACE_H
#ifndef _GNU_SOURCE
#define _GNU_SOURCE 1
#endif
#include <stdio.h>
#include <stdlib.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stddef.h>
#include <string.h>
#include <limits.h>
#include <errno.h>
#include <unistd.h>
#include <sys/types.h>

#ifndef _PUBLIC_
#define _PUBLIC_ __attribute__((visibility("default")))
#endif
#ifndef PRINTF_ATTRIBUTE
#define PRINTF_ATTRIBUTE(a1, a2) __attribute__((format(printf, a1, a2)))
#endif
#ifndef discard_const_p
#define discard_const_p(type, ptr) ((type *)(uintptr_t)(const void *)(ptr))
#endif
#ifndef MIN
#define MIN(a, b) ((a) < (b) ? (a) : (b))
#endif
#ifndef MAX
#define MAX(a, b) ((a) > (b) ? (a) : (b))
#endif
#ifndef likely
#define likely(x) __builtin_expect(!!(x), 1)
#endif
#ifndef unlikely
#define unlikely(x) __builtin_expect(!!(x), 0)
#endif
#ifndef __STRING
#define __STRING(x) #x
#endif
#ifndef __STRINGSTRING
#define __STRINGSTRING(x) __STRING(x)
#endif
#ifndef __LINESTR__
#define __LINESTR__ __STRINGSTRING(__LINE__)
#endif
#ifndef __location__
#define __location__ __FILE__ ":" __LINESTR__
#endif
static inline void *morphstage_memset_explicit(void *s, int c, size_t n) {
  volatile unsigned char *p = (volatile unsigned char *)s;
  while (n--) *p++ = (unsigned char)c;
  return s;
}
#ifndef memset_explicit
#define memset_explicit morphstage_memset_explicit
#endif
#endif
EOF

"${CC}" -O2 -fPIC -c talloc.c -o talloc.o -I. \
  -DTALLOC_BUILD_VERSION_MAJOR=2 \
  -DTALLOC_BUILD_VERSION_MINOR=5 \
  -DTALLOC_BUILD_VERSION_RELEASE=0 \
  -DHAVE_CONSTRUCTOR_ATTRIBUTE=1 \
  -DHAVE_GETAUXVAL=1 \
  -DHAVE_SYS_AUXV_H=1 \
  -DHAVE_INTPTR_T=1 \
  -DHAVE_VA_COPY=1
"${AR}" rcs "${WORK_DIR}/prefix/lib/libtalloc.a" talloc.o
cp -f talloc.h "${WORK_DIR}/prefix/include/talloc.h"
popd >/dev/null

echo "[3/5] Cross-compiling PRoot & unbundled loader (16 KB page-aligned)..."
unzip -q "${WORK_DIR}/proot-v${PROOT_VERSION}.zip" -d "${WORK_DIR}"
PROOT_SRC="${WORK_DIR}/proot-${PROOT_VERSION}"

pushd "${PROOT_SRC}/src" >/dev/null
# Pass LOADER_LDFLAGS/CFLAGS/LDFLAGS via environment so GNUmakefile `+=` appends cleanly.
# Note triple-escaped quotes on VERSION so the string literal survives make's /bin/sh expansion.
PROOT_UNBUNDLE_LOADER="/usr/libexec/proot" \
CPPFLAGS="-DARG_MAX=131072 -DVERSION=\\\"${PROOT_VERSION}\\\" -I${WORK_DIR}/prefix/include" \
CFLAGS="-O2 -fPIE -I${WORK_DIR}/prefix/include -Wno-error=implicit-function-declaration -Wno-error=incompatible-function-pointer-types -Wno-error=int-conversion" \
LDFLAGS="-pie -L${WORK_DIR}/prefix/lib -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 -Wl,-z,noexecstack" \
LOADER_LDFLAGS="-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384" \
  make -f GNUmakefile -j"$(nproc)" proot

cp -f proot "${OUT_DIR}/libproot.so"
cp -f loader/loader "${OUT_DIR}/libproot-loader.so"
"${STRIP}" --strip-unneeded "${OUT_DIR}/libproot.so" || true
chmod 0755 "${OUT_DIR}/libproot.so" "${OUT_DIR}/libproot-loader.so"
cp -f "${PROOT_SRC}/COPYING" "${OUT_DIR}/COPYING.GPL-2.0.txt"
popd >/dev/null

echo "[4/5] Auditing ELF64 AArch64 16 KB alignment & dynamic dependencies..."
python3 "${CHECKER}" "${OUT_DIR}/libproot.so" "${OUT_DIR}/libproot-loader.so"

PROOT_SIZE="$(stat -c%s "${OUT_DIR}/libproot.so")"
LOADER_SIZE="$(stat -c%s "${OUT_DIR}/libproot-loader.so")"
echo "Binary sizes: libproot.so=${PROOT_SIZE} bytes, libproot-loader.so=${LOADER_SIZE} bytes"
if [[ "${PROOT_SIZE}" -lt 20000 ]]; then
  echo "ERROR: libproot.so unexpectedly small (${PROOT_SIZE} bytes); aborting." >&2
  exit 1
fi
if [[ "${LOADER_SIZE}" -lt 1024 ]] || grep -Fq "MorphStage loader shim fixture" "${OUT_DIR}/libproot-loader.so"; then
  echo "ERROR: libproot-loader.so invalid or still a fixture stub (${LOADER_SIZE} bytes); aborting." >&2
  exit 1
fi

"${READELF}" -d "${OUT_DIR}/libproot.so" | grep NEEDED || true

echo "[5/5] Generating PROOT_SHA256SUMS.txt..."
(
  cd "${OUT_DIR}"
  sha256sum libproot.so libproot-loader.so COPYING.GPL-2.0.txt \
    "sources/proot-v${PROOT_VERSION}.zip" \
    "sources/talloc-${TALLOC_VERSION}.tar.gz" \
    "sources/build_proot_arm64.sh" > PROOT_SHA256SUMS.txt
)
cat "${OUT_DIR}/PROOT_SHA256SUMS.txt"

if [[ "${INSTALL_JNILIBS}" == "true" ]]; then
  PROOT_BIN="${OUT_DIR}/libproot.so" \
  PROOT_LOADER_BIN="${OUT_DIR}/libproot-loader.so" \
    "${REPO_ROOT}/scripts/fetch_proot_arm64.sh"
fi

echo "DONE: Real 16 KB aligned arm64-v8a PRoot binaries ready in ${OUT_DIR}."
