#!/usr/bin/env bash
# Synthetic device and fixture processes; their fixed ports exist only in this test netns.
# shellcheck source-path=SCRIPTDIR
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
backend=namespace
case ${1-} in --docker|--in-test-net) backend=${1#--}; shift ;; esac
shard=all
if (( $# )); then
    if [[ $# != 2 || $1 != --shard ]]; then
        echo "Usage: $0 [--docker] [--shard phases|driver|interruptions|revisions-pixel|scenario]" >&2
        exit 2
    fi
    shard=$2
fi
case $shard in
    all) expected_groups=({1..34}) ;;
    phases) expected_groups=({1..15}) ;;
    driver) expected_groups=({16..19}) ;;
    interruptions) expected_groups=(20) ;;
    revisions-pixel) expected_groups=({21..26}) ;;
    scenario) expected_groups=({27..34}) ;;
    *) echo "Unknown gate test shard: $shard" >&2; exit 2 ;;
esac
readonly shard expected_groups
if [[ $backend == docker ]]; then
    # Hosted runners provide Docker but can restrict unprivileged user namespaces.
    image=$(docker build --quiet - < "$here/tests/Dockerfile")
    root=$(cd "$here/../.." && pwd)
    exec docker run --rm --init --network none --cap-drop ALL --security-opt no-new-privileges \
        --env GATE_TEST_PARENT_NET="$(readlink /proc/self/ns/net)" --env GATE_TEST_ROOT_DIRS='' \
        --volume "$here:/src/tools/emulator:ro" --volume "$root/gradle:/src/gradle:ro" \
        --volume "$root/devicetest/src:/src/devicetest/src:ro" \
        "$image" bash /src/tools/emulator/run-device-gate-selftest.sh --in-test-net --shard "$shard"
fi
if [[ $backend == namespace ]]; then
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
        exec bash "$1" --in-test-net --shard "$3"
    ' bash "$here/run-device-gate-selftest.sh" "$GATE_TEST_PARENT_NET" "$shard"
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
completed_groups=()
check_failed=0
fail_case() {
    printf 'FAIL %s %s\n' "$check" "$1"
    failed=1 check_failed=1
}

finish_check() {
    completed_groups+=("$check")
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

absent_path() { [[ ! -e $1 && ! -L $1 ]] || fail_case "unexpected path: ${1##*/}"; }

wants() { [[ $shard == all || $shard == "$1" ]]; }
# Only this namespace-checked runner sources the fixtures and groups, also in sharded CI.
if wants phases; then
    source "$here/tests/scanner.sh"
fi
source "$here/tests/device-fixture.sh"
if wants phases; then
    source "$here/tests/device-phases.sh"
    source "$here/tests/evidence.sh"
fi
if [[ $shard != phases ]]; then
    source "$here/tests/driver-fixture.sh"
fi
if wants driver; then source "$here/tests/driver-preflight.sh"; fi
if wants interruptions; then source "$here/tests/emulator-driver.sh"; fi
if wants revisions-pixel; then
    source "$here/tests/driver-revisions.sh"
    source "$here/tests/pixel.sh"
fi

if wants scenario; then
    source "$here/tests/setup-read.sh"
    source "$here/tests/write-send-fixture.sh"
    source "$here/tests/write-send.sh"
    source "$here/tests/write-send-driver.sh"
    source "$here/tests/git-servers.sh"
fi

if [[ ${completed_groups[*]} != "${expected_groups[*]}" ]]; then
    echo "Incomplete gate shard $shard: expected ${expected_groups[*]}, finished ${completed_groups[*]}" >&2
    exit 1
fi

exit "$failed"
