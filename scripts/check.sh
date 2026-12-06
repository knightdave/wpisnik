#!/usr/bin/env bash
# Without a shard, run the complete secret-free check locally in one checkout.
set -euo pipefail
if (( $# < 1 || $# > 2 )); then
    echo "usage: $0 <build-tools dir> [android|app-outbox|app-screens|core-read|core-rest]" >&2
    exit 2
fi
# Keep local checks unsigned even when invoked from a signing shell.
unset KEYSTORE_BASE64 WPISNIK_KEYSTORE_BASE64 WPISNIK_KEYSTORE_FILE WPISNIK_KEY_ALIAS \
    WPISNIK_KEYSTORE_PASSWORD WPISNIK_KEY_PASSWORD
bt=$1
case $bt in /*) ;; *) bt=$PWD/$bt ;; esac
cd "$(dirname "$0")/.."

# The hosted android shard leaves the screen tests and their screenshots to app-screens.
android=(:devicetest:testDebugUnitTest :app:lintDebug :app:testDebugUnitTest
    :app:assembleDebug :devicetest:assembleDebug :app:assembleRelease)
full=(:devicetest:testDebugUnitTest :app:lintDebug :app:testDebugUnitTest :app:verifyRoborazziDebug
    :app:assembleDebug :devicetest:assembleDebug :app:assembleRelease)
case ${2-all} in
    core-read|core-rest) exec ./gradlew "-PwpisnikCoreShard=$2" :core:test ;;
    app-outbox) exec ./gradlew -PwpisnikAppShard=outbox :app:testDebugUnitTest ;;
    app-screens) exec ./gradlew -PwpisnikAppShard=screens :app:verifyRoborazziDebug ;;
    android) ./gradlew -PwpisnikAppShard=rest "${android[@]}" ;;
    all) ./gradlew -PwpisnikCoreShard=all :core:test "${full[@]}" ;;
    *) echo "Unknown check shard: $2" >&2; exit 2 ;;
esac
bash scripts/readme-test.sh
bash scripts/notices-test.sh --apk app/build/outputs/apk/release/app-release-unsigned.apk
bash scripts/check-apk-permissions-test.sh
scripts/release-lock-test.sh
scripts/publish-release-test.sh
bash scripts/release-key-test.sh
bash scripts/public-audit-test.sh
bash scripts/first-publish-test.sh
scripts/prerelease-name-test.sh
if [[ ${2-all} == all ]]; then
    case ${WPISNIK_TEST_NETWORK:-namespace} in
        namespace) bash tools/emulator/run-device-gate-selftest.sh ;;
        docker) bash tools/emulator/run-device-gate-selftest.sh --docker ;;
        *) echo 'Unknown WPISNIK_TEST_NETWORK setting' >&2; exit 2 ;;
    esac
fi
bash scripts/check-apk-permissions.sh "$bt/aapt2" app/build/outputs/apk/debug/app-debug.apk
bash scripts/check-apk-permissions.sh "$bt/aapt2" app/build/outputs/apk/release/app-release-unsigned.apk
scripts/release-guards-test.sh "$bt/apksigner" app/build/outputs/apk/debug/app-debug.apk
rc=0; grep -rnE 'android\.util\.Log|\bLog\.[deivw]\(|printStackTrace|println\(' app/src/main || rc=$?; [ "$rc" = 1 ]
