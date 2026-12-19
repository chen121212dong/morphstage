#!/usr/bin/env bash
# MorphStage Stage 0 (L0) One-Command Automated Verification Harness.
# Executes:
#   1. Linux microkernel automated tests (AC-0-05/06/07/10/11/G-01)
#   2. ELF64 16 KB alignment checker self-test (AC-0-04)
#   3. Static compliance & boundary audit (AC-0-10/AC-R-02/AC-G-01)
#   4. Android 4-module verification:
#      - By default on mobile/local hosts, skips heavy Gradle compilation (zero lag/heat)
#        and audits any already-built debug APK under android/app/build/outputs/apk/debug/.
#      - Pass `--run-gradle` or set `CI=true` to execute full Gradle unit tests + assembleDebug.

set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
export ANDROID_HOME="${ANDROID_HOME:-/root/android-sdk}"
export ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME}}"

RUN_GRADLE="false"
if [[ "${CI:-}" == "true" || "${CI:-}" == "1" ]]; then
  RUN_GRADLE="true"
fi
if [[ "${1:-}" == "--run-gradle" ]]; then
  RUN_GRADLE="true"
elif [[ "${1:-}" == "--skip-gradle" ]]; then
  RUN_GRADLE="false"
fi

echo "=========================================="
echo "MorphStage Stage 0 (L0) Automated Verifier"
echo "Repo: ${REPO_ROOT}"
echo "Mode: $( [[ "${RUN_GRADLE}" == "true" ]] && echo 'FULL (with Gradle)' || echo 'LIGHTWEIGHT (no local Gradle; cloud CI recommended)' )"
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
  if [[ "${RUN_GRADLE}" == "true" ]]; then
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
  else
    echo "INFO: Skipping local Gradle build (pass --run-gradle or run in GitHub Actions CI)."
  fi

  APK_PATH="$(find "${REPO_ROOT}/android/app/build/outputs/apk/debug" -maxdepth 2 -name "*.apk" 2>/dev/null | head -n 1 || true)"
  if [[ -n "${APK_PATH}" ]]; then
    echo "Auditing built APK ABI & 16 KB alignment: ${APK_PATH}"
    python3 "${REPO_ROOT}/scripts/check_16kb_alignment.py" --apk "${APK_PATH}" --require-native-libs
  else
    echo "INFO: No local Debug APK found yet (build via GitHub Actions workflow stage0-ci.yml)."
  fi
else
  echo "SKIP: /android/settings.gradle.kts not ready yet."
fi

echo ""
echo "=========================================="
echo "Stage 0 automated verification COMPLETED."
echo "=========================================="
