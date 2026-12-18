#!/usr/bin/env bash
# MorphStage Stage 0 (L0) One-Command Automated Verification Harness.
# Executes:
#   1. Linux microkernel automated tests (AC-0-05/06/07/10/11/G-01)
#   2. ELF64 16 KB alignment checker self-test (AC-0-04)
#   3. Static compliance & boundary audit (AC-0-10/AC-R-02/AC-G-01)
#   4. Android 4-module unit tests + debug APK build + APK ABI/16KB audit (when /android/ is ready)

set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
export ANDROID_HOME="${ANDROID_HOME:-/root/android-sdk}"
export ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME}}"

echo "=========================================="
echo "MorphStage Stage 0 (L0) Automated Verifier"
echo "Repo: ${REPO_ROOT}"
echo "=========================================="

echo ""
echo "[1/4] Running Linux microkernel test suite..."
(cd "${REPO_ROOT}/linux-kernel" && npm test)

echo ""
echo "[2/4] Running 16 KB ELF alignment checker self-test..."
python3 "${REPO_ROOT}/scripts/check_16kb_alignment.py" --self-test

echo ""
echo "[3/4] Running static compliance & boundary audit..."
python3 "${REPO_ROOT}/scripts/audit_compliance.py"

echo ""
echo "[4/4] Checking Android 4-module project..."
if [[ -f "${REPO_ROOT}/android/settings.gradle.kts" ]]; then
  GRADLE_CMD=""
  if [[ -x "${REPO_ROOT}/android/gradlew" ]]; then
    GRADLE_CMD="./gradlew"
  elif command -v gradle >/dev/null 2>&1; then
    GRADLE_CMD="gradle"
  else
    CACHED_GRADLE="$(find /root/.gradle/wrapper/dists -maxdepth 5 -type f -name gradle 2>/dev/null | sort -V | tail -n 1 || true)"
    if [[ -n "${CACHED_GRADLE}" ]]; then
      GRADLE_CMD="${CACHED_GRADLE}"
    fi
  fi

  if [[ -z "${GRADLE_CMD}" ]]; then
    echo "ERROR: No gradlew or gradle binary found." >&2
    exit 1
  fi

  echo "Using Gradle: ${GRADLE_CMD}"
  (cd "${REPO_ROOT}/android" && "${GRADLE_CMD}" \
    :core-runtime:testDebugUnitTest \
    :core-automation:testDebugUnitTest \
    :ui-browser:testDebugUnitTest \
    :app:testDebugUnitTest \
    :app:assembleDebug)

  APK_PATH="$(find "${REPO_ROOT}/android/app/build/outputs/apk/debug" -maxdepth 2 -name "*.apk" 2>/dev/null | head -n 1 || true)"
  if [[ -n "${APK_PATH}" ]]; then
    echo "Auditing built APK ABI & 16 KB alignment: ${APK_PATH}"
    python3 "${REPO_ROOT}/scripts/check_16kb_alignment.py" --apk "${APK_PATH}"
  else
    echo "ERROR: Debug APK not found after assembleDebug!" >&2
    exit 1
  fi
else
  echo "SKIP: /android/settings.gradle.kts not ready yet (Android build/APK check will run once Android track finishes)."
fi

echo ""
echo "=========================================="
echo "Stage 0 automated verification COMPLETED."
echo "=========================================="
