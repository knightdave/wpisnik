#!/usr/bin/env bash
# Tests 1 to 10 use only synthetic logcat files, no host, emulator or network.
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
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
    local message=$1 tag=${2:-WpisnikCheck} pid=${3:-4242} level=${4:-I}
    printf '12-03 14:15:16.123 %5s %5s %s %-12s: %s\n' "$pid" 4244 "$level" "$tag" "$message"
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

check=1
{ run_body; record 'WPISNIK-DONE 17/17'; record 'normal shutdown' Runtime
  printf '%s\n' 'FATAL EXCEPTION: not a threadtime record'; } >"$t/run"
expect_scan clean-run 0 PASS "$t/run"
expect_result run-names 0 "$names" scan_run_names
finish_check

check=2
{ start keygen; record "$key_record"; record 'WPISNIK-CHECK 1 PASS keygen: synthetic'; record 'WPISNIK-DONE 1/1'; } >"$t/keygen"
expect_scan clean-keygen 0 PASS "$t/keygen" keygen
expect_result public-key 0 "$key" pubkey_from_log "$t/keygen"
{ start keygen; record 'WPISNIK-CHECK 1 PASS keygen: synthetic'; record 'WPISNIK-DONE 1/1'; } >"$t/no-key"
{ start keygen; record "$key_record"; record "WPISNIK-PUBKEY $key"; record 'WPISNIK-CHECK 1 PASS keygen: synthetic'; record 'WPISNIK-DONE 1/1'; } >"$t/two-keys"
for fixture in no-key two-keys; do
    expect_scan "$fixture" 2 'HARNESS_ERROR pubkey' "$t/$fixture" keygen
    expect_result "helper-$fixture" 1 '' pubkey_from_log "$t/$fixture"
done
# An unparsed line and another tag cannot supply a public key.
{ printf '%s\n' "$key_record"; record "$key_record" OtherTag; } >"$t/not-a-key-record"
expect_result helper-record-scope 1 '' pubkey_from_log "$t/not-a-key-record"
{ record "$key_record"; record 'WPISNIK-PUBKEY invalid'; } >"$t/mixed-keys"
expect_result helper-mixed-keys 1 '' pubkey_from_log "$t/mixed-keys"
finish_check

check=3
{ run_body 7 'WPISNIK-CHECK 7 FAIL http-no-filter: synthetic'; record 'WPISNIK-DONE 16/17'; } >"$t/fail"
expect_scan failed-check 1 'CHECK_FAILED check 7 http-no-filter' "$t/fail"
# A phase configuration refusal is a well-formed failure despite check 0.
{ start run; record 'WPISNIK-CHECK 0 FAIL config: synthetic'; } >"$t/config-fail"
expect_scan configuration-refusal 1 'CHECK_FAILED check 0 config' "$t/config-fail"
finish_check

check=4
for message in \
    'WPISNIK-TRACE 16 java.lang.NoClassDefFoundError: javax/security/auth/login/FailedLoginException' \
    'java.lang.NoSuchMethodError: ByteArrayInputStream.readNBytes' \
    'java.lang.NoSuchFieldError: missing' \
    'java.lang.VerifyError: bad bytecode'; do
    { start run; record "$message"; } >"$t/case"
    expect_scan "$message" 1 "CHECK_FAILED linkage $message" "$t/case"
done
# A later diagnostic outranks a FAIL; order is by rule, not record position.
linkage='java.lang.NoSuchFieldError: missing'
{ start run; record 'WPISNIK-CHECK 7 FAIL http-no-filter: synthetic'; record "$linkage" Runtime; } >"$t/case"
expect_scan linkage-before-fail 1 "CHECK_FAILED linkage $linkage" "$t/case"
finish_check

check=5
for message in \
    'Accessing hidden method Ljava/nio/ByteBuffer;->flip()Ljava/nio/ByteBuffer; (unsupported, reflection, allowed)' \
    'hiddenapi: Accessing hidden method Ljava/nio/ByteBuffer;->flip()Ljava/nio/ByteBuffer; (runtime_flags=0, domain=core-platform, api=unsupported) from Lorg/eclipse/jgit/x; (domain=app) using reflection: allowed' \
    'unsupported hidden API call'; do
    { start run; record "$message" Runtime 4242 W; } >"$t/case"
    expect_scan "$message" 1 "CHECK_FAILED hidden-api $message" "$t/case"
done
message='WPISNIK-NONSDK synthetic violation'
{ start run; record 'WPISNIK-CHECK 7 FAIL http-no-filter: synthetic'; record "$message"; } >"$t/case"
expect_scan nonsdk-before-fail 1 "CHECK_FAILED nonsdk $message" "$t/case"
message='WPISNIK-NONSDK notification delivered after listener shutdown'
{ run_body; record 'WPISNIK-DONE 17/17'; record "$message"; } >"$t/case"
expect_scan late-nonsdk 1 "CHECK_FAILED nonsdk $message" "$t/case"
message='hiddenapi: synthetic diagnostic'
{ start run; record 'WPISNIK-NONSDK synthetic violation'; record "$message" Runtime; } >"$t/case"
expect_scan hidden-before-nonsdk 1 "CHECK_FAILED hidden-api $message" "$t/case"
record "$linkage" Runtime >>"$t/case"
expect_scan linkage-before-hidden 1 "CHECK_FAILED linkage $linkage" "$t/case"
finish_check

check=6
{ start run; record 'FATAL EXCEPTION: main' AndroidRuntime 4242 E
  record 'Process: pl.rycerz.wpisnik.devicetest, PID: 4242' AndroidRuntime 4242 E; } >"$t/crash"
expect_scan early-crash 1 'CHECK_FAILED crash' "$t/crash"
{ start run; record "$linkage" Runtime; record 'FATAL EXCEPTION: main' AndroidRuntime 4242 E; } >"$t/case"
expect_scan crash-before-linkage 1 'CHECK_FAILED crash' "$t/case"
finish_check

check=7
run_body >"$t/no-done"
expect_scan missing-done 2 'HARNESS_ERROR done *' "$t/no-done"
for done_line in 'WPISNIK-DONE 16/17' 'WPISNIK-DONE 17/18'; do
    { run_body; record "$done_line"; } >"$t/case"
    expect_scan "$done_line" 2 'HARNESS_ERROR done *' "$t/case"
done
{ run_body; record 'WPISNIK-DONE 17/17'; record 'WPISNIK-DONE 17/17'; } >"$t/case"
expect_scan two-done 2 'HARNESS_ERROR done *' "$t/case"
{ start run; run_checks; record 'WPISNIK-DONE 17/17'; record "$key_record"; } >"$t/case"
expect_scan pubkey-after-done 2 'HARNESS_ERROR done *' "$t/case"
finish_check

check=8
message='WPISNIK-CHECK 4 OK ssh-hostkey-mismatch: x'
run_body 4 "$message" >"$t/case"
expect_scan malformed-check 2 "HARNESS_ERROR malformed $message" "$t/case"
for message in 'WPISNIK-UNKNOWN x' 'WPISNIK-TRACE 1' 'WPISNIK-DONE 17/17 trailing' \
    'WPISNIK-PUBKEY ssh-ed25519 YWJjZA=== synthetic-comment'; do
    { run_body; record "$message"; } >"$t/case"
    expect_scan "$message" 2 "HARNESS_ERROR malformed $message" "$t/case"
done
{ run_body 7 ''; record 'WPISNIK-DONE 16/17'; } >"$t/case"
expect_scan missing-check 2 'HARNESS_ERROR checks *' "$t/case"
{ run_body; record 'WPISNIK-CHECK 7 PASS http-no-filter: twice'; record 'WPISNIK-DONE 18/18'; } >"$t/case"
expect_scan duplicate-check 2 'HARNESS_ERROR checks *' "$t/case"
{ run_body 7 'WPISNIK-CHECK 7 PASS stale: wrong name'; record 'WPISNIK-DONE 17/17'; } >"$t/case"
expect_scan misnamed-check 2 'HARNESS_ERROR checks *' "$t/case"
{ run_body; record 'WPISNIK-CHECK 18 PASS no-non-sdk-api: out of range'; record 'WPISNIK-DONE 18/18'; } >"$t/case"
expect_scan out-of-range-check 2 'HARNESS_ERROR checks *' "$t/case"
expect_scan keygen-as-run 2 'HARNESS_ERROR start' "$t/keygen"
finish_check

check=9
record 'no phase record' Runtime >"$t/case"
expect_scan missing-start 2 'HARNESS_ERROR start' "$t/case"
start run 4242 r0-debug-run1 >"$t/case"
expect_scan wrong-nonce 2 'HARNESS_ERROR start' "$t/case"
start keygen >"$t/case"
expect_scan wrong-phase 2 'HARNESS_ERROR start' "$t/case"
start run 4243 >"$t/case"
expect_scan pid-mismatch 2 'HARNESS_ERROR start' "$t/case"
{ start run; start run 4242 r0-debug-run1; } >"$t/case"
expect_scan second-start 2 'HARNESS_ERROR start' "$t/case"
{ start run; record "WPISNIK-START run pid=4242 nonce=$nonce" Runtime; } >"$t/case"
expect_scan second-start-other-tag 2 'HARNESS_ERROR start' "$t/case"
{ record 'WPISNIK-CHECK 1 PASS key-after-restart: x'; start run; } >"$t/case"
expect_scan check-before-start 2 'HARNESS_ERROR start' "$t/case"
{ start run; record 'unexpected line' WpisnikCheck 4243; } >"$t/case"
expect_scan foreign-pid 2 'HARNESS_ERROR foreign-pid 4243' "$t/case"
{ start run; record 'FATAL EXCEPTION: main' AndroidRuntime 4243 E; } >"$t/case"
expect_scan foreign-crash 2 'HARNESS_ERROR foreign-pid 4243' "$t/case"
: >"$t/empty"
expect_scan empty 2 'HARNESS_ERROR no-log' "$t/empty"
printf '%s\n' '--------- beginning of main' 'FATAL EXCEPTION: not a threadtime record' >"$t/no-records"
expect_scan no-records 2 'HARNESS_ERROR no-log' "$t/no-records"
expect_scan missing-log 2 'HARNESS_ERROR no-log' "$t/missing-log"
cp "$t/run" "$t/unreadable"
chmod 000 "$t/unreadable"
# A privileged caller may still have read access.
if [[ ! -r $t/unreadable ]]; then
    expect_scan unreadable-log 2 'HARNESS_ERROR read' "$t/unreadable"
    expect_result helper-unreadable 1 '' pubkey_from_log "$t/unreadable"
fi
finish_check

check=10
expect_result pass-exit 0 '' outcome_exit PASS
expect_result failed-exit 1 '' outcome_exit 'CHECK_FAILED x'
expect_result harness-exit 2 '' outcome_exit 'HARNESS_ERROR y'
# The driver can inherit the library flag when it launches a separate scanner.
expect_result inherited-pass 0 PASS env WPISNIK_SCAN_LIB=1 "$scanner" "$t/run" run "$nonce"
expect_result inherited-fail 1 'CHECK_FAILED check 7 http-no-filter' env WPISNIK_SCAN_LIB=1 "$scanner" "$t/fail" run "$nonce"
expect_result inherited-no-log 2 'HARNESS_ERROR no-log' env WPISNIK_SCAN_LIB=1 "$scanner" "$t/missing-log" run "$nonce"
# shellcheck disable=SC2329 # expect_result invokes its command argument.
with_broken_parser() (
    awk() { return 73; }
    scan_log "$@"
)
expect_result broken-parser 2 'HARNESS_ERROR parser' with_broken_parser "$t/run" run "$nonce"
# shellcheck disable=SC2016 # the child shell expands its own variables
source_test='
    before=$(set -o)
    traps=$(trap -p)
    cwd=$PWD home=$HOME
    # Nonempty positional args: sourcing must not dispatch the CLI or exit.
    WPISNIK_SCAN_LIB=1 source "${1:-$0}" missing run nonce
    [[ $(set -o) == "$before" && $(trap -p) == "$traps" && $PWD == "$cwd" && $HOME == "$home" ]] &&
        declare -F pubkey_from_log outcome_exit >/dev/null && printf "sourced\n"
'
expect_result source-only 0 sourced bash -c "$source_test" bash "$scanner"
expect_result source-as-zero 0 sourced bash -c "$source_test" "$scanner"
finish_check

exit "$failed"
