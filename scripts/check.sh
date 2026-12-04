#!/usr/bin/env bash
# Usage: scripts/check.sh <build-tools dir>
# The same secret-free checks run in CI and before the first public push.
set -euo pipefail
[ "$#" -eq 1 ] || { echo "usage: $0 <build-tools dir>" >&2; exit 2; }
# Keep local checks unsigned even when invoked from a signing shell.
unset KEYSTORE_BASE64 WPISNIK_KEYSTORE_BASE64 WPISNIK_KEYSTORE_FILE WPISNIK_KEY_ALIAS \
    WPISNIK_KEYSTORE_PASSWORD WPISNIK_KEY_PASSWORD
bt=$1
case $bt in /*) ;; *) bt=$PWD/$bt ;; esac
cd "$(dirname "$0")/.."

./gradlew :core:test :devicetest:testDebugUnitTest :app:lintDebug :app:testDebugUnitTest :app:verifyRoborazziDebug :app:assembleDebug :devicetest:assembleDebug :app:assembleRelease
bash scripts/check-apk-permissions-test.sh
scripts/release-lock-test.sh
scripts/publish-release-test.sh
scripts/prerelease-name-test.sh
case ${WPISNIK_TEST_NETWORK:-namespace} in
    namespace) bash tools/emulator/run-device-gate-selftest.sh ;;
    docker) bash tools/emulator/run-device-gate-selftest.sh --docker ;;
    *) echo 'Unknown WPISNIK_TEST_NETWORK setting' >&2; exit 2 ;;
esac
bash scripts/check-apk-permissions.sh "$bt/aapt2" app/build/outputs/apk/debug/app-debug.apk
bash scripts/check-apk-permissions.sh "$bt/aapt2" app/build/outputs/apk/release/app-release-unsigned.apk
scripts/release-guards-test.sh "$bt/apksigner" app/build/outputs/apk/debug/app-debug.apk
