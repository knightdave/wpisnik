#!/usr/bin/env bash
# Without a shard, run the complete secret-free check locally in one checkout.
set -euo pipefail
if (( $# < 1 || $# > 2 )); then
    echo "usage: $0 <build-tools dir> [android|app-apk|app-lint|app-outbox|app-screens|app-screens-home|core-read|core-rest]" >&2
    exit 2
fi
bt=$1
case $bt in /*) ;; *) bt=$PWD/$bt ;; esac
cd "$(dirname "$0")/.."

# The hosted android shard leaves the screen tests and their screenshots to app-screens and
# app-screens-home, lint to app-lint, and the APKs and the checks that read them to app-apk.
android=(:devicetest:testDebugUnitTest :app:testDebugUnitTest)
apks=(:app:assembleDebug :devicetest:assembleDebug :app:assembleRelease)
debug_apk=app/build/outputs/apk/debug/app-debug.apk
release_apk=app/build/outputs/apk/release/app-release-unsigned.apk
case ${2-all} in
    core-read|core-rest) exec ./gradlew "-PwpisnikCoreShard=$2" :core:test ;;
    app-outbox) exec ./gradlew -PwpisnikAppShard=outbox :app:testDebugUnitTest ;;
    app-screens) exec ./gradlew -PwpisnikAppShard=screens :app:verifyRoborazziDebug ;;
    app-screens-home) exec ./gradlew -PwpisnikAppShard=screens-home :app:verifyRoborazziDebug ;;
    app-lint) ./gradlew :app:lintDebug ;;
    android) ./gradlew -PwpisnikAppShard=rest "${android[@]}" ;;
    app-apk) ./gradlew "${apks[@]}" ;;
    all) ./gradlew -PwpisnikCoreShard=all :core:test "${android[@]}" :app:lintDebug "${apks[@]}" :app:verifyRoborazziDebug ;;
    *) echo "Unknown check shard: $2" >&2; exit 2 ;;
esac
if [[ ${2-all} == all || ${2-all} == android ]]; then
    bash scripts/readme-test.sh
    bash scripts/check-apk-permissions-test.sh
    scripts/release-lock-test.sh
    scripts/publish-release-test.sh
    bash scripts/public-audit-test.sh
    scripts/prerelease-name-test.sh
fi
if [[ ${2-all} == all || ${2-all} == app-lint ]]; then
    rc=0; grep -rnE 'android\.util\.Log|\bLog\.[deivw]\(|printStackTrace|println\(' app/src/main || rc=$?; [ "$rc" = 1 ]
fi
if [[ ${2-all} == all ]]; then
    case ${WPISNIK_TEST_NETWORK:-namespace} in
        namespace) bash tools/emulator/run-device-gate-selftest.sh ;;
        docker) bash tools/emulator/run-device-gate-selftest.sh --docker ;;
        *) echo 'Unknown WPISNIK_TEST_NETWORK setting' >&2; exit 2 ;;
    esac
fi
if [[ ${2-all} == all || ${2-all} == app-apk ]]; then
    # Gradle finds the commit in a fresh checkout only: not in a linked worktree or after git packed the branch.
    if [[ ${GITHUB_ACTIONS-} == true ]]; then
        scripts/check-built-apk.sh "$bt/aapt2" "$release_apk" "${WPISNIK_VERSION_CODE:-1}" "${WPISNIK_VERSION_NAME:-dev}" "$(git rev-parse HEAD)"
    fi
    bash scripts/notices-test.sh --apk "$release_apk"
    bash scripts/check-apk-permissions.sh "$bt/aapt2" "$debug_apk"
    bash scripts/check-apk-permissions.sh "$bt/aapt2" "$release_apk"
    scripts/release-guards-test.sh "$bt/apksigner" "$debug_apk"
fi
