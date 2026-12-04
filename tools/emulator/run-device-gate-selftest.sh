#!/usr/bin/env bash
# Synthetic device and fixture processes; their fixed ports exist only in this test netns.
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
if [[ ${1-} == --docker ]]; then
    # Hosted runners provide Docker but can restrict unprivileged user namespaces.
    image=$(docker build --quiet - < "$here/tests/Dockerfile")
    root=$(cd "$here/../.." && pwd)
    exec docker run --rm --init --network none --cap-drop ALL --security-opt no-new-privileges \
        --env GATE_TEST_PARENT_NET="$(readlink /proc/self/ns/net)" --env GATE_TEST_ROOT_DIRS='' \
        --volume "$here:/src/tools/emulator:ro" --volume "$root/gradle:/src/gradle:ro" \
        --volume "$root/devicetest/src:/src/devicetest/src:ro" \
        "$image" bash /src/tools/emulator/run-device-gate-selftest.sh --in-test-net
fi
if [[ ${1-} != --in-test-net ]]; then
    # Single-UID user namespaces display host root as the overflow UID.
    # Preserve the identity of root-owned ancestors for the synthetic remote.
    root_dirs=''
    ancestor=$(realpath -e -- "$HOME")
    while :; do
        if [[ $(stat -c '%u' -- "$ancestor") == 0 ]]; then
            root_dirs+=" $(stat -c '%d:%i' -- "$ancestor")"
        fi
        [[ $ancestor != / ]] || break
        ancestor=$(dirname -- "$ancestor")
    done
    export GATE_TEST_ROOT_DIRS="$root_dirs " GATE_TEST_PARENT_NET
    GATE_TEST_PARENT_NET=$(readlink /proc/self/ns/net)
    # shellcheck disable=SC2016 # Expanded inside the test namespace.
    exec unshare --user --map-current-user --keep-caps --net bash -c '
        [[ $(readlink /proc/self/ns/net) != "$2" ]] || exit 99
        ip link set lo up || exit 99
        exec bash "$1" --in-test-net
    ' bash "$here/run-device-gate-selftest.sh" "$(readlink /proc/self/ns/net)"
fi
[[ -n ${GATE_TEST_PARENT_NET-} && $(readlink /proc/self/ns/net) != "$GATE_TEST_PARENT_NET" ]] || exit 99
# Both backends must provide a private, loopback-only network.
[[ $(ip -o link show | cut -d: -f2 | tr -d " ") == lo ]] || { echo 'Expected only a loopback interface' >&2; exit 99; }
export LC_ALL=C
scanner=$here/scan-log.sh
mkdir -p "$HOME/tmp"
t=$(mktemp -d "$HOME/tmp/wpisnik-gate-selftest.XXXXXX")
trap 'find "$t" -depth -delete' EXIT
export HOME=$t/home
mkdir "$HOME"
# shellcheck source=tools/emulator/scan-log.sh
WPISNIK_SCAN_LIB=1 source "$scanner"

nonce=r1-debug-run1
# Not an actual SSH key: only its record syntax matters here.
key='ssh-ed25519 YWJjZA=='
key_record="WPISNIK-PUBKEY $key synthetic-comment"
literal=$(grep -E '^[[:space:]]+val RUN_NAMES: List<String> = listOf\("[a-z0-9-]+"(, "[a-z0-9-]+")*\)$' \
    "$here/../../devicetest/src/main/kotlin/pl/rycerz/wpisnik/devicetest/DeviceChecks.kt")
names=${literal#*listOf(}
names=${names%)}
names=${names//\"/}
names=${names//,/}
read -r -a run_names <<<"$names"

record() {
    local message=$1 tag=${2:-WpisnikCheck} pid=${3:-4242} level=${4:-I} tid=${5:-4244} millis=${6:-123}
    printf '12-03 14:15:16.%s %5s %5s %s %-12s: %s\n' "$millis" "$pid" "$tid" "$level" "$tag" "$message"
}

start() {
    record "WPISNIK-START $1 pid=${2:-4242} nonce=${3:-$nonce}"
}

# Replace one numbered check (or omit it with an empty replacement).
run_checks() {
    local substitute=${1:-0} n
    for n in "${!run_names[@]}"; do
        if ((n + 1 == substitute)); then
            if [[ -n $2 ]]; then record "$2"; fi
        else
            record "WPISNIK-CHECK $((n + 1)) PASS ${run_names[n]}: synthetic"
        fi
    done
}

run_body() {
    printf '%s\n' '--------- beginning of main'
    record 'process starting' AndroidRuntime
    start run
    record "$key_record"
    run_checks "$@"
}

failed=0
check_failed=0
fail_case() {
    printf 'FAIL %s %s\n' "$check" "$1"
    failed=1 check_failed=1
}

finish_check() {
    if [[ $check_failed == 0 ]]; then printf 'ok %s\n' "$check"; fi
    check_failed=0
}

expect_result() {
    local label=$1 status=$2 pattern=$3 actual rc=0
    shift 3
    actual=$("$@") || rc=$?
    # shellcheck disable=SC2053 # detail-bearing outcomes are checked by prefix
    if [[ $rc != "$status" || $actual != $pattern || $actual == *$'\n'* ]]; then
        fail_case "$label (expected $status [$pattern], got $rc [$actual])"
    fi
}

expect_scan() {
    expect_result "$1" "$2" "$3" "$scanner" "$4" "${5:-run}" "$nonce"
}

# Groups execute in this shell and share its private checkout. Only this runner sources them.
gate_selftest_ready() {
    local current_net
    current_net=$(readlink /proc/self/ns/net) || return 1
    [[ ${BASH_SOURCE[2]-} == "$here/run-device-gate-selftest.sh" &&
       $HOME == "$t/home" && -d $HOME &&
       -n $current_net && -n ${GATE_TEST_PARENT_NET-} && $current_net != "$GATE_TEST_PARENT_NET" ]]
}

# Load each group in order. Later groups reuse the same isolated checkout and device fixtures.
# shellcheck source=tools/emulator/tests/scanner.sh
source "$here/tests/scanner.sh"
# shellcheck source=tools/emulator/tests/device-phases.sh
source "$here/tests/device-phases.sh"
# shellcheck source=tools/emulator/tests/evidence.sh
source "$here/tests/evidence.sh"
# shellcheck source=tools/emulator/tests/emulator-driver.sh
source "$here/tests/emulator-driver.sh"
# shellcheck source=tools/emulator/tests/pixel.sh
source "$here/tests/pixel.sh"

exit "$failed"
