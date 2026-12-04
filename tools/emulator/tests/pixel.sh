# shellcheck shell=bash
if ! declare -F gate_selftest_ready >/dev/null || ! gate_selftest_ready; then
    printf '%s\n' 'Use run-device-gate-selftest.sh to run the gate tests.' >&2
    if (return 0 2>/dev/null); then return 2; fi
    exit 2
fi

check=23
if [[ ! -x $here/pixel-gate.sh ]]; then
    fail_case 'Pixel driver missing or not executable'
    exit "$failed"
fi
unset GATE_TEST_REMOTE GATE_FAULT
export GATE_TEST_PIXEL=1
export ANDROID_HOME="$t/pixel-sdk"
build_tools=$(sed -n 's/^buildTools = "\([0-9.]*\)"$/\1/p' "$here/../../gradle/libs.versions.toml")
mkdir -p "$ANDROID_HOME/build-tools/$build_tools"
cat >"$ANDROID_HOME/build-tools/$build_tools/aapt2" <<'FAKE_AAPT'
#!/usr/bin/env bash
[[ $# == 3 && $1 == dump && $2 == packagename ]] || exit 99
if [[ ${GATE_FAULT-} == pixel-term-prepare && $3 == */devicetest-release.apk ]]; then
    kill -TERM "$GATE_TEST_PIXEL_DRIVER" || exit 99
fi
sed -n 's/^package=//p' "$3"
FAKE_AAPT
chmod +x "$ANDROID_HOME/build-tools/$build_tools/aapt2"
pixel=$repo/tools/emulator/pixel-gate.sh
cp -- "$here/pixel-gate.sh" "$pixel"
printf 'build/\n' >"$repo/.gitignore"
"${fixture_git[@]}" add -- .gitignore tools/emulator/pixel-gate.sh
fixture_commit 'Synthetic Pixel gate checkout'
{
    declare -p run_names key app dev
    declare -f record make_phase
    # shellcheck disable=SC2016 # Expanded when the fake adb starts a phase.
    printf '%s\n' 'RUN_ID=$1; make_phase "$2" "$3" "$4" good "$5"'
} >"$t/pixel-phase.sh"

pixel_reset() {
    fresh_device
    : >"$t/gradlew.calls"
    printf 'List of devices attached\nPX1\tdevice\n\n' >"$dev/devices"
    printf 'arm64-v8a\n' >"$dev/abi"
    WPISNIK_EVIDENCE=$(mktemp -d -- "$t/pixel-evidence.XXXXXX")
    pixel_evidence=''
}

pixel_run() {
    local expected=$1 message=$2 rc=0
    shift 2
    (cd -- "$t" && export GATE_TEST_PIXEL_DRIVER=$BASHPID && exec "$pixel" "$@") >"$t/pixel.out" 2>&1 || rc=$?
    [[ $rc == "$expected" ]] || fail_case "$message (exit $rc, expected $expected)"
    pixel_evidence=$(awk '/^EVIDENCE / { print substr($0, 10) }' "$t/pixel.out")
}

pixel_trace_absent() {
    local rc=0
    grep -Eq -- "$1" "$t/adb.calls" || rc=$?
    [[ $rc == 1 ]]
}

pixel_no_writes() {
    if ! pixel_trace_absent '^(install|uninstall|tcp:187[0-3][0-9]|--no-rebind|--remove|--remove-all)$' ||
        ! cmp -s -- /dev/null "$t/git-servers.calls" || ! cmp -s -- /dev/null "$t/gradlew.calls"; then
        fail_case "$1 changed state or the call trace is unavailable"
    fi
}

for fault in none two emulator offline unsafe-serial present query-offline query-empty reverse-present reverse-list-fail dirty; do
    pixel_reset
    case $fault in
        none) printf 'List of devices attached\n\n' >"$dev/devices" ;;
        two) printf 'PX2\toffline\n' >>"$dev/devices" ;;
        emulator) printf 'List of devices attached\nemulator-5554\tdevice\n' >"$dev/devices" ;;
        offline) printf 'List of devices attached\nPX1\toffline\n' >"$dev/devices" ;;
        unsafe-serial) printf 'List of devices attached\nPX/1\tdevice\n' >"$dev/devices" ;;
        present) printf '10\n' >"$dev/$app" ;;
        reverse-present) printf 'tcp:29999' >"$dev/reverse-tcp:18700" ;;
        dirty) touch "$repo/dirty-file" ;;
        *) touch "$dev/$fault" ;;
    esac
    pixel_run 2 "$fault"
    pixel_no_writes "$fault"
    if [[ $fault == dirty ]]; then
        GIT_DIR=$other/.git GIT_WORK_TREE=$other pixel_run 2 dirty-with-foreign-git
        pixel_no_writes dirty-with-foreign-git
        rm -f -- "$repo/dirty-file"
    fi
done
pixel_reset
mkdir -p "$HOME/.local/state/wpisnik-gate"
(
    flock -n 9 || exit 99
    touch "$t/pixel-lock-ready"
    lock_deadline=$((SECONDS + 30))
    while [[ ! -e $t/pixel-lock-release ]]; do
        (( SECONDS < lock_deadline )) || exit 99
        sleep .05
    done
) 9>>"$HOME/.local/state/wpisnik-gate/pixel-PX1.lock" &
pixel_lock_pid=$!
for ((i=0; i<100; i++)); do
    [[ ! -e $t/pixel-lock-ready ]] || break
    sleep .05
done
[[ -e $t/pixel-lock-ready ]] || fail_case lock-fixture
pixel_run 2 locked
pixel_no_writes locked
rc=0; grep -q '^dumpsys package ' "$t/adb.calls" || rc=$?
[[ $rc == 1 ]] || fail_case locked-package-query
touch "$t/pixel-lock-release"
wait "$pixel_lock_pid" || fail_case lock-fixture-exit
finish_check

check=24
pixel_reset
# An unrelated existing reverse must survive both setup and teardown.
printf 'tcp:19991' >"$dev/reverse-tcp:19990"
GATE_FAULT=pixel-scope pixel_run 0 full-pixel
full_pixel_evidence=$pixel_evidence
cp -- "$t/adb.calls" "$t/full-pixel-adb.calls"
cp -- "$t/pixel.out" "$t/full-pixel.out"
python3 - "$t" "$pixel_evidence" "$app" <<'PY_PIXEL_FULL' || fail_case full-pixel-sequence
from base64 import b64decode
from pathlib import Path
import shlex
import sys

root, evidence = map(Path, sys.argv[1:3])
app = sys.argv[3]
def calls(file):
    return [c.splitlines() for c in (root / file).read_text().split('---\n') if c]

adb = calls('adb.calls')
assert adb[0] == ['devices'] and all(c[:2] == ['-s', 'PX1'] for c in adb[1:])
adb = [c[2:] for c in adb[1:]]
start, *fixture, stop = calls('git-servers.calls')
assert len(start) == 4 and start[0] == 'start' and stop == ['stop', start[1]]
ssh, http = start[2:]
assert ssh != http and all(18700 <= int(p) <= 18739 for p in (ssh, http))
assert [c[0] for c in fixture] == ['authorize', 'reset', 'authorize', 'reset', 'reset',
                                    'authorize', 'reset', 'authorize', 'reset']
assert [c for c in adb if c[0] == 'reverse' and c[1] != '--list'] == [
    *[['reverse', '--no-rebind', f'tcp:{p}', f'tcp:{p}'] for p in (ssh, http)],
    *[['reverse', '--remove', f'tcp:{p}'] for p in (ssh, http)],
]
assert (root / 'device/reverse-tcp:19990').read_text() == 'tcp:19991'
installs = [c for c in adb if c[0] in ('install', 'uninstall')]
assert [c[0] for c in installs] == ['install', 'uninstall'] * 2
assert [Path(c[-1]).name for c in installs[::2]] == ['devicetest-debug.apk', 'devicetest-release.apk']
assert all(c == ['uninstall', app] for c in installs[1::2])
sequence = calls('sequence.calls')
compile_call, = [c for c in adb if c[0] == 'shell' and c[1].startswith('cmd package compile ')]
assert sequence.index(['-s', 'PX1', *compile_call]) > sequence.index(['-s', 'PX1', *installs[2]])
run_count = 0
for c in adb:
    if c[0] != 'shell' or ' --es sshUrl ' not in c[1]:
        continue
    tokens = shlex.split(c[1])
    urls = [b64decode(tokens[tokens.index(k) + 1]).decode() for k in ('sshUrl', 'httpUrl', 'noFilterUrl')]
    assert urls[0].startswith(f'ssh://fixture@127.0.0.1:{ssh}/') and urls[0].endswith('/site.git')
    assert urls[1:] == [f'https://127.0.0.1:{http}/{p}.git' for p in ('site', 'nofilter')]
    run_count += 1
assert run_count == 4
labels = ['install', 'keygen1', 'run1', '{between}', 'keygen2', 'run2']
assert (evidence / 'summary.txt').read_text().splitlines() == [
    f'pixel-{build}-{label.format(between=between)} PASS'
    for build, between in (('debug', 'reset'), ('release', 'compile')) for label in labels
]
assert (evidence / 'servers-stop.txt').read_text() == 'STOPPED fixture\n'
assert (evidence / 'servers-stop.err').read_text() == 'fixture teardown diagnostic\n'
http_log = (evidence / 'http.log').read_text()
assert http_log.splitlines() == ['synthetic http log', '<redacted>', '<redacted>', '<redacted>']
PY_PIXEL_FULL

for fault in reverse-second-fail install-partial install-fail handoff; do
    pixel_reset
    touch "$dev/$fault"
    expected=2
    if [[ $fault == handoff ]]; then expected=3; fi
    pixel_run "$expected" "$fault"
    python3 - "$t" "$fault" "$app" <<'PY_PIXEL_PARTIAL' || fail_case "partial-setup $fault"
from pathlib import Path
import sys
root = Path(sys.argv[1])
fault, app = sys.argv[2:]
calls = [c.splitlines()[2:] for c in (root / 'adb.calls').read_text().split('---\n') if c]
reverse = [c for c in calls if c[:1] == ['reverse'] and c[1] != '--list']
created = [c[2] for c in reverse if c[1] == '--no-rebind']
assert len(created) == 2 and created[0] != created[1]
removed = [c[2] for c in reverse if c[1] == '--remove']
assert removed == (created[:1] if fault == 'reverse-second-fail' else created)
assert not list((root / 'device').glob('reverse-tcp:*'))
installs = [c for c in calls if c and c[0] in ('install', 'uninstall')]
assert [c[0] for c in installs] == {'reverse-second-fail': [], 'install-fail': ['install'],
                                    'install-partial': ['install', 'uninstall'], 'handoff': ['install', 'uninstall']}[fault]
assert (root / 'device' / app).exists() == (fault == 'handoff')
PY_PIXEL_PARTIAL
    if [[ $fault == install-partial ]]; then
        # Query through the sourced Pixel library, not the fake state file.
        # shellcheck disable=SC2016 # The child Bash takes the script and package as parameters.
        expect_result partial-install-verified-absent 0 '' env WPISNIK_PIXEL_LIB=1 bash -c '
            source "$1" && SERIAL=PX1 package_absent "$2"
        ' _ "$pixel" "$app"
    fi
done
pixel_reset
GATE_FAULT=pixel-wrong-id pixel_run 2 wrong-release-id --only debug
cmp -s -- /dev/null "$t/git-servers.calls" || fail_case wrong-apk-started-fixture
pixel_trace_absent '^(install|--no-rebind)$' || fail_case wrong-apk-device-change
retained=$(sed -n 's/^RETAINED //p' "$t/pixel.out")
grep -Fxq 'release APK has an unexpected application ID' "$retained/prepare.log" || fail_case wrong-apk-reason
# The shared option is checked before any start or stop action.
rc=0
WPISNIK_GS_STOP_WAIT=0 "$here/git-servers.sh" start "$t/refused-state" 18700 18701 >"$t/option.out" 2>"$t/option.err" || rc=$?
[[ $rc == 1 ]] || fail_case invalid-start-option-status
printf 'START refused-before-state\n' | cmp -s -- - "$t/option.out" || fail_case invalid-start-option-receipt
rc=0
WPISNIK_GS_STOP_WAIT=0 "$here/git-servers.sh" stop "$t/refused-state" >"$t/option.out" 2>"$t/option.err" || rc=$?
if [[ $rc != 1 ]] || ! cmp -s -- /dev/null "$t/option.out"; then fail_case invalid-stop-option-protocol; fi

# Ask the same absence check that authorizes a receipt in the Pixel driver.
# shellcheck disable=SC2016 # Expanded by the child Bash.
pixel_lookup=(env WPISNIK_PIXEL_LIB=1 bash -c 'source "$1" && pixel_fixture_absent "$2"' _ "$pixel")
mkdir -- "$t/lookup"
expect_result missing-fixture-entry 0 '' "${pixel_lookup[@]}" "$t/lookup/servers"
expect_result missing-fixture-parent 1 '' "${pixel_lookup[@]}" "$t/uncreated/servers"
touch "$t/lookup/file"
expect_result invalid-fixture-parent 1 '' "${pixel_lookup[@]}" "$t/lookup/file/servers"
ln -s -- "$t/uncreated" "$t/lookup/servers"
expect_result dangling-fixture-entry 1 '' "${pixel_lookup[@]}" "$t/lookup/servers"

pixel_receipt_only() (
    cd -- "$1" && _gate_evidence_integrity "$PWD" &&
        sha256sum -- provenance.txt | cmp -s -- - SHA256SUMS
)

# Exercise the real fixture's refusal protocol using invalid ports before any service can start.
rc=0
"$here/git-servers.sh" start "$t/refused-state" 0 18701 >"$t/refused.out" 2>"$t/refused.err" || rc=$?
[[ $rc == 1 && ! -e $t/refused-state && ! -L $t/refused-state ]] || fail_case fixture-refusal-state
printf 'START refused-before-state\n' | cmp -s -- - "$t/refused.out" || fail_case fixture-refusal-record
pixel_reset
GATE_FAULT=pixel-start-refused pixel_run 2 refused-before-state
grep -Fxq 'PACKAGE=absent REVERSES=removed SERVERS=absent' "$t/pixel.out" || fail_case refused-before-state-cleanup
cmp -s -- <(printf 'start\n') <(grep -Ex 'start|stop' "$t/git-servers.calls") || fail_case refused-before-state-stop
if [[ -z $pixel_evidence || ! -f $pixel_evidence/SHA256SUMS || ! -s $pixel_evidence/provenance.txt ]] ||
    ! grep -Fxq 'OUTCOME=HARNESS_ERROR servers-start' "$pixel_evidence/provenance.txt" ||
    ! grep -Fxq 'SERVERS=absent' "$pixel_evidence/provenance.txt"; then
    fail_case refused-before-state-receipt
fi
if [[ -d $pixel_evidence ]]; then
    pixel_receipt_only "$pixel_evidence" || fail_case refused-before-state-private-logs
fi
pixel_reset
GATE_FAULT=pixel-partial-state pixel_run 2 partial-fixture
[[ -s $pixel_evidence/provenance.txt && -f $pixel_evidence/SHA256SUMS ]] || fail_case partial-fixture-receipt
if [[ -d $pixel_evidence ]]; then
    pixel_receipt_only "$pixel_evidence" || fail_case partial-fixture-private-log
fi
retained=$(sed -n 's/^RETAINED //p' "$t/pixel.out")
[[ -n $retained && -d $retained/servers ]] || fail_case partial-fixture-diagnostics
pixel_reset
touch "$dev/reverse-handoff"
pixel_run 3 reverse-handoff
[[ $(cat "$dev/reverse-tcp:18700" 2>/dev/null) == tcp:19991 ]] || fail_case replaced-mapping-removed
grep -Fq 'REVERSES=left' "$t/pixel.out" || fail_case replaced-mapping-cleanup
pixel_reset
GATE_FAULT=pixel-lost-state pixel_run 3 lost-fixture-state
grep -Fq 'SERVERS=present' "$t/pixel.out" || fail_case unproved-fixture-stop
retained=$(sed -n 's/^RETAINED //p' "$t/pixel.out")
[[ -n $retained && -d $retained/servers.moved && -z $pixel_evidence ]] || fail_case lost-state-retention
finish_check

check=25
python3 - "$t/full-pixel-adb.calls" "$full_pixel_evidence" <<'PY_PIXEL_LOGS' || fail_case phone-log-scope
from pathlib import Path
import sys
trace, evidence = map(Path, sys.argv[1:])
logs = [args[3:] for call in trace.read_text().split('---\n')
        if (args := call.splitlines())[2:3] == ['logcat']]
assert logs and any('-d' in args for args in logs)
for args in logs:
    assert '-c' not in args and '-G' not in args
    if '-d' in args:
        assert '-T' in args and (any(a.startswith(('--pid=', '--uid=')) for a in args)
                                 or args[-2:] == ['-s', 'WpisnikCheck:I'])
assert evidence.is_dir() and not list(evidence.glob('*.full.txt'))
PY_PIXEL_LOGS
finish_check

check=26
for fault in pixel-term-prepare pixel-term-ports; do
    pixel_reset
    GATE_FAULT=$fault pixel_run 2 "$fault" --only debug
    grep -Fxq 'HARNESS_ERROR interrupted' "$t/pixel.out" || fail_case "$fault signal"
    pixel_trace_absent '^(install|uninstall|--no-rebind|--remove|--remove-all)$' || fail_case "$fault device-mutation"
    if [[ $fault == pixel-term-prepare ]]; then
        cmp -s -- /dev/null "$t/git-servers.calls" || fail_case "$fault started-fixture"
    else
        cmp -s -- <(printf 'start\nstop\n') <(grep -Ex 'start|stop' "$t/git-servers.calls") ||
            fail_case "$fault fixture-cleanup"
    fi
done
pixel_reset
touch "$dev/hold-pixel-install"
"$pixel" --only debug >"$t/pixel-term.log" 2>&1 &
pixel_pid=$!
for ((i=0; i<500; i++)); do
    [[ ! -e $dev/install-in-flight ]] || break
    sleep .02
done
[[ -f $dev/install-in-flight ]] || fail_case install-barrier
kill -TERM "$pixel_pid" || fail_case driver-term
touch "$dev/release-pixel-install"
rc=0; wait "$pixel_pid" || rc=$?
# Let any wrongly orphaned driver finish before resetting the fake device.
flock -w 40 "$HOME/.local/state/wpisnik-gate/pixel-PX1.lock" true || fail_case term-lock
[[ $rc == 2 && ! -e $dev/$app ]] || fail_case term-cleanup
grep -Fxq 'HARNESS_ERROR interrupted' "$t/pixel-term.log" || fail_case term-verdict
pixel_trace_absent '^am start ' || fail_case post-interrupt-launch
for fault in pixel-missing-log pixel-wrong-steps pixel-missing-digest; do
    pixel_reset
    GATE_FAULT=$fault pixel_run 2 "$fault" --only debug
    grep -Fxq 'PIXEL GATE PARTIAL debug: FAILED' "$t/pixel.out" || fail_case "$fault verdict"
    [[ -z $pixel_evidence ]] || fail_case "$fault published incomplete evidence"
done
pixel_reset
GATE_FAULT=duplicate pixel_run 2 duplicate-apk --only release
cmp -s -- /dev/null "$t/git-servers.calls" || fail_case duplicate-apk-started-fixture
retained=$(sed -n 's/^RETAINED //p' "$t/pixel.out")
grep -Fxq 'debug and release APKs are identical' "$retained/prepare.log" || fail_case duplicate-apk-reason
pixel_reset
pixel_run 0 only-debug --only debug
grep -Fxq 'PIXEL GATE PARTIAL debug: PASSED' "$t/pixel.out" || fail_case debug-partial-line
rc=0; grep -q '^PIXEL GATE PASSED' "$t/pixel.out" || rc=$?
[[ $rc == 1 ]] || fail_case partial-is-not-full-pass
for key in INSTALLED_release INSTALLED_probe SHA256_probe BYTES_probe SHA256_app BYTES_app; do
    grep -Fxq "$key=-" "$pixel_evidence/provenance.txt" || fail_case "partial provenance $key"
done
pixel_build_tasks() {
    printf '%s\n' :devicetest:assembleDebug :devicetest:assembleRelease '---' | cmp -s -- - "$t/gradlew.calls"
}
pixel_build_tasks || fail_case debug-both-build-tasks
pixel_reset
[[ -f $repo/devicetest/build/outputs/apk/release/devicetest-release.apk ]] || fail_case no-existing-apks
pixel_run 0 only-release --only release
grep -Fxq 'PIXEL GATE PARTIAL release: PASSED' "$t/pixel.out" || fail_case release-partial-line
pixel_build_tasks || fail_case rebuild-existing-apks
awk '/PACKAGE=absent REVERSES=removed SERVERS=absent/ { clean=NR }
     /^PIXEL GATE PASSED$/ { pass=NR } END { exit !(clean && pass > clean) }' "$t/full-pixel.out" || fail_case full-pass-after-cleanup
printf '%s\n' PACKAGE=absent REVERSES=removed SERVERS=absent | cmp -s -- - <(tail -n 3 -- "$full_pixel_evidence/provenance.txt") || fail_case full-cleanup-provenance
for fault in uninstall-stays reverse-remove-fail pixel-servers-left; do
    pixel_reset
    token=SERVERS=present
    case $fault in
        uninstall-stays) touch "$dev/$fault"; token=PACKAGE=present ;;
        reverse-remove-fail) touch "$dev/$fault"; token=REVERSES=left ;;
    esac
    GATE_FAULT=$fault pixel_run 3 "$fault"
    grep -Fq "$token" "$t/pixel.out" || fail_case "$fault cleanup token"
    grep -Fxq 'PIXEL GATE FAILED cleanup' "$t/pixel.out" || fail_case "$fault failure line"
    rc=0; grep -q '^PIXEL GATE PASSED' "$t/pixel.out" || rc=$?
    [[ $rc == 1 ]] || fail_case "$fault falsely passed"
    grep -Fxq "$token" "$pixel_evidence/provenance.txt" || fail_case "$fault provenance"
done
finish_check
