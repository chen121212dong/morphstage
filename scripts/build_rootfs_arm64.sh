#!/usr/bin/env bash
# MorphStage Stage 0 (WBS 0.3 / AC-0-02 / AC-0-03 / AC-R-02)
# Builds a minimal arm64 glibc rootfs tarball (Debian bookworm-slim + official Node.js 24 + git)
# for MorphStage first-boot download & SHA-256 verification.
#
# Guardrails:
#   - Strictly glibc (Debian arm64), ZERO musl/Alpine binaries or files.
#   - Ships official Node.js v24.x linux-arm64 (verified by SHA-256) + git + ca-certificates.
#   - Produces morphstage-rootfs-arm64-glibc.tar.gz, SHA256SUMS.txt, and rootfs-manifest.json.
#
# Usage (GitHub Actions / Linux host with Docker + qemu-user-static arm64):
#   ./scripts/build_rootfs_arm64.sh --out dist-rootfs-arm64 --version stage0-rootfs-v1

set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_DIR="${REPO_ROOT}/dist-rootfs-arm64"
ROOTFS_VERSION="${ROOTFS_VERSION:-stage0-rootfs-v1}"
DEBIAN_IMAGE="${DEBIAN_IMAGE:-debian:bookworm-slim}"
NODE_VERSION="${NODE_VERSION:-24.24.0}"
NODE_SHA256="${NODE_SHA256:-1d72b6c0f94bed300f455af7a57c373b1b899cf6768c51176b336a200db5de31}"
RELEASE_REPO="${RELEASE_REPO:-chen121212dong/morphstage}"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --out)
      OUT_DIR="$2"
      shift 2
      ;;
    --version)
      ROOTFS_VERSION="$2"
      shift 2
      ;;
    *)
      echo "Unknown argument: $1" >&2
      exit 2
      ;;
  esac
done

mkdir -p "${OUT_DIR}"
ARCHIVE_NAME="morphstage-rootfs-arm64-glibc.tar.gz"
ARCHIVE_PATH="${OUT_DIR}/${ARCHIVE_NAME}"
CONTAINER_NAME="morphstage-rootfs-build-$$"

cleanup() {
  docker rm -f "${CONTAINER_NAME}" >/dev/null 2>&1 || true
}
trap cleanup EXIT

echo "=========================================="
echo "Building MorphStage arm64 glibc rootfs"
echo "  Base:    ${DEBIAN_IMAGE} (linux/arm64)"
echo "  Node.js: v${NODE_VERSION} (arm64, SHA-256 pinned)"
echo "  Version: ${ROOTFS_VERSION}"
echo "  Out:     ${ARCHIVE_PATH}"
echo "=========================================="

echo "[1/4] Creating arm64 Debian glibc container with git + Node.js v${NODE_VERSION}..."
docker run --name "${CONTAINER_NAME}" --platform linux/arm64 "${DEBIAN_IMAGE}" /bin/bash -euxc "
  export DEBIAN_FRONTEND=noninteractive
  apt-get update
  apt-get install -y --no-install-recommends \
    ca-certificates \
    curl \
    git \
    xz-utils
  curl -fsSL -o /tmp/node.tar.xz 'https://nodejs.org/dist/v${NODE_VERSION}/node-v${NODE_VERSION}-linux-arm64.tar.xz'
  echo '${NODE_SHA256}  /tmp/node.tar.xz' | sha256sum -c -
  tar -xJf /tmp/node.tar.xz --strip-components=1 -C /usr \
    --exclude='*/share/doc/*' \
    --exclude='*/share/man/*' \
    --exclude='*/include/*'
  rm -f /tmp/node.tar.xz

  # Verify runtime inside arm64 rootfs
  /usr/bin/node -v
  /usr/bin/git --version
  test -f /usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1 || test -f /lib/aarch64-linux-gnu/ld-linux-aarch64.so.1

  # Ensure standard guest mountpoints & default DNS exist
  mkdir -p /workspace /workspace/plugins /workspace/shell /data /home/user /diagnostics /runtime /tmp
  chmod 1777 /tmp
  printf 'nameserver 1.1.1.1\nnameserver 8.8.8.8\n' > /etc/resolv.conf

  # Trim apt caches & docs to keep rootfs download lean
  apt-get purge -y --auto-remove xz-utils
  rm -rf /var/lib/apt/lists/* /var/cache/apt/archives/*.deb /var/cache/apt/archives/partial/* /tmp/* /usr/share/doc/* /usr/share/man/*
"

echo "[2/4] Exporting rootfs tarball (gzip -9)..."
docker export "${CONTAINER_NAME}" | gzip -9 > "${ARCHIVE_PATH}"

echo "[3/4] Auditing tarball contents (glibc arm64, Node.js, git, zero musl/Alpine)..."
TAR_LIST="$(mktemp)"
tar -tzf "${ARCHIVE_PATH}" > "${TAR_LIST}"

if grep -Eqi '(ld-musl-|alpine-release|/alpine/)' "${TAR_LIST}"; then
  echo "ERROR: Forbidden musl/Alpine entry detected in rootfs tarball!" >&2
  rm -f "${TAR_LIST}"
  exit 1
fi
for required in 'ld-linux-aarch64' 'usr/bin/node' 'usr/bin/git'; do
  if ! grep -Fq "${required}" "${TAR_LIST}"; then
    echo "ERROR: Required runtime artifact missing from rootfs tarball: ${required}" >&2
    rm -f "${TAR_LIST}"
    exit 1
  fi
done
rm -f "${TAR_LIST}"

echo "[4/4] Computing SHA-256 & generating rootfs-manifest.json..."
SHA256="$(sha256sum "${ARCHIVE_PATH}" | awk '{print $1}')"
SIZE_BYTES="$(stat -c%s "${ARCHIVE_PATH}")"
(cd "${OUT_DIR}" && sha256sum "${ARCHIVE_NAME}" > SHA256SUMS.txt)

cat <<EOF > "${OUT_DIR}/rootfs-manifest.json"
{
  "version": "${ROOTFS_VERSION}",
  "arch": "arm64-v8a",
  "libc": "glibc",
  "nodeVersion": "${NODE_VERSION}",
  "sha256": "${SHA256}",
  "mirrors": [
    "https://github.com/${RELEASE_REPO}/releases/download/${ROOTFS_VERSION}/${ARCHIVE_NAME}"
  ]
}
EOF

echo "Archive size: ${SIZE_BYTES} bytes"
cat "${OUT_DIR}/SHA256SUMS.txt"
cat "${OUT_DIR}/rootfs-manifest.json"
echo "DONE: arm64 glibc rootfs ready in ${OUT_DIR}."
