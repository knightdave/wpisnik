# shellcheck shell=bash
if ! declare -F gate_selftest_ready >/dev/null || ! gate_selftest_ready; then
    printf '%s\n' 'Use run-device-gate-selftest.sh to run the gate tests.' >&2
    if (return 0 2>/dev/null); then return 2; fi
    exit 2
fi

check=11
S=$t/state
config=$(sshd_config_text "$S" 18700)
expect_result listen-address 0 'ListenAddress 127.0.0.1' grep '^ListenAddress' <<<"$config"
expect_result no-password-auth 0 'PasswordAuthentication no' grep '^PasswordAuthentication' <<<"$config"
expect_result disable-forwarding 0 'DisableForwarding yes' grep '^DisableForwarding' <<<"$config"
expect_result forced-command 0 "restrict,command=\"$S/sshd/git-ssh-gate\" ssh-ed25519 AAAA" authorize_line "$S" 'ssh-ed25519 AAAA'
fresh_device
"$repo/tools/emulator/git-servers.sh" start "$S" 18700 18701
expect_result min-image 0 'system-images;android-33;default;x86_64' image_for min
expect_result newest-image 0 'system-images;android-37.0;default;x86_64' image_for newest
expect_result min-sdk 0 33 sdk_for min
expect_result newest-sdk 0 37 sdk_for newest

extras=$(run_extras)
mapfile -t extras_lines <<<"$extras"
# Compare every emitted value including both PEM files' final newline bytes.
(
    # shellcheck source=/dev/null
    source "$S/env" || exit 1
    [[ ${#extras_lines[@]} == 11 ]] || exit 1
    decoded_equals() { printf '%s' "$1" | base64 -d | cmp -s -- - "$2"; }
    # shellcheck disable=SC2153 # These fixture variables are in the sourced file.
    decoded_equals "${extras_lines[0]}" <(printf 'ssh://%s@%s:%s%s/site.git' "$GIT_USER" "$HOSTADDR" "$SSH_PORT" "$SRV") &&
    decoded_equals "${extras_lines[1]}" <(printf 'https://%s:%s/site.git' "$HOSTADDR" "$HTTP_PORT") &&
    decoded_equals "${extras_lines[2]}" <(printf 'https://%s:%s/nofilter.git' "$HOSTADDR" "$HTTP_PORT") &&
    decoded_equals "${extras_lines[3]}" <(printf '%s' "$HTTP_USER") &&
    decoded_equals "${extras_lines[4]}" <(printf '%s' "$(<"$HTTP_PASSWORD_FILE")") &&
    [[ $HTTP_PASSWORD_FILE == "$S/password file" && $(<"$HTTP_PASSWORD_FILE") == 'synthetic password !' ]] &&
    decoded_equals "${extras_lines[5]}" <(printf '%s' "$HOST_FP") &&
    [[ ${extras_lines[6]} == "$POSTS" ]] &&
    decoded_equals "${extras_lines[7]}" "$CA_PEM" && decoded_equals "${extras_lines[8]}" "$OTHER_CA_PEM" &&
    [[ ${extras_lines[9]} == "$PP_KEY" && $PP_PUB == 'ssh-ed25519 AAAA' ]] &&
    decoded_equals "${extras_lines[10]}" <(printf '%s' "$PP_PUB")
) || fail_case fixture-extra-round-trip

measure K $'a\nb' || fail_case measure-control-character
printf 'K=invalid\n' | cmp -s -- - "$OUT/.measured" || fail_case measured-control-character

expect_result shell-space 2 'HARNESS_ERROR dadb-shell' dadb shell 'pidof %s' 'a b'
expect_result shell-quote 2 'HARNESS_ERROR dadb-shell' dadb shell 'pidof %s' "a'b"
expect_result shell-short 2 'HARNESS_ERROR dadb-shell' dadb shell 'pidof %s'
expect_result shell-short-two 2 'HARNESS_ERROR dadb-shell' dadb shell '%s %s' x
expect_result shell-directive 2 'HARNESS_ERROR dadb-shell' dadb shell '%d' 1
expect_result timeout-zero 2 'HARNESS_ERROR dadb-timeout' dadb --timeout 0 shell 'pidof %s' a
expect_result timeout-text 2 'HARNESS_ERROR dadb-timeout' dadb --timeout x shell 'pidof %s' a
expect_result timeout-missing 2 'HARNESS_ERROR dadb-timeout' dadb --timeout
cmp -s -- /dev/null "$t/adb.calls" || fail_case invalid-adb-call

export REAL_TIMEOUT
REAL_TIMEOUT=$(type -P timeout)
mkdir "$t/timeout-bin"
cat >"$t/timeout-bin/timeout" <<'FAKE_TIMEOUT'
#!/usr/bin/env python3
import os
import sys

# The live log reader and phase launch can record calls concurrently.
record = '\n'.join([*sys.argv[1:], '---', '']).encode()
with open(os.path.join(os.environ['GATE_TEST_ROOT'], 'timeout.calls'), 'ab', buffering=0) as calls:
    if calls.write(record) != len(record):
        sys.exit('incomplete timeout call record')
# Simulate a descheduled owner receiving an already completed pidof reply.
device = os.path.join(os.environ['GATE_TEST_ROOT'], 'device')
if ('pidof' in sys.argv[-1] and os.path.exists(os.path.join(device, 'pid-query-result'))
        and not os.path.exists(os.path.join(device, 'stopped'))):
    import subprocess
    import time
    status = subprocess.run([os.environ['REAL_TIMEOUT'], *sys.argv[1:]], check=False).returncode
    time.sleep(4)
    sys.exit(status)
os.execv(os.environ['REAL_TIMEOUT'], ['timeout', *sys.argv[1:]])
FAKE_TIMEOUT
chmod +x "$t/timeout-bin/timeout"
# Use the timeout stand-in only when a check inspects its argument records.
for bound in default 600 default; do
    if [[ $bound == default ]]; then
        PATH=$t/timeout-bin:$PATH expect_result default-bound 0 765 dadb shell 'pidof %s' a
    else
        PATH=$t/timeout-bin:$PATH expect_result override-bound 0 765 dadb --timeout "$bound" shell 'pidof %s' a
    fi
done
{
    for bound in 60 600 60; do printf '%s\n' -k 5 "$bound" env -u ANDROID_LOG_TAGS adb -s "$SERIAL" shell 'pidof a' ---; done
} | cmp -s -- - "$t/timeout.calls" || fail_case timeout-order
: >"$dev/slow-adb"
started=$SECONDS
rc=0
PATH=$t/timeout-bin:$PATH dadb --timeout 1 shell 'pidof %s' a >/dev/null || rc=$?
[[ $rc != 0 && $((SECONDS - started)) -lt 10 ]] || fail_case bounded-hang
fresh_device
expect_result release-fixture-baseline 0 PASS _gate_install_step release
awk '$0 == "reset" { resets++ } $0 == "install" { installs++; if (resets != 1) exit 1 }
     END { if (installs != 1 || resets != 1) exit 1 }' "$t/sequence.calls" || fail_case release-reset-before-install
fresh_device
: >"$dev/refuse-reset"
expect_result release-refuses-dirty-fixture 2 'HARNESS_ERROR reset' _gate_install_step release
awk '$0 == "install" { exit 1 }' "$t/adb.calls" || fail_case release-install-after-refused-reset
fresh_device
finish_check

seed_app() { printf '0\n' >"$dev/$app"; }
new_phase() {
    fresh_device
    seed_app
    make_phase run1 run 4242 "$1"
}

# shellcheck disable=SC2329 # Invoked by expect_result via expect_timedout or directly.
short_phase() (
    local test_phase_limit=$1 test_start_limit=$2
    shift 2
    _gate_phase_limits() { printf '%s %s\n' "$test_phase_limit" "$test_start_limit"; }
    phase "$@"
)

# shellcheck disable=SC2329 # Invoked by expect_result via expect_timedout.
paused_poll_phase() (
    # Pause the polling loop until the delayed DONE is already readable. The
    # fake's clock is independent and force-stop still verifies an empty pidof.
    sleep() { if [[ $1 == 1 ]]; then command sleep 5; else command sleep "$@"; fi; }
    short_phase "$@"
)

expect_timedout() {
    local scenario=$1 scan_rc=$2 scan_result=$3 command=${4:-short_phase}
    expect_result "$scenario" 2 'HARNESS_ERROR done' "$command" "${@:5}" debug run1 run
    grep -Eq "^newest-debug-run1 .* TIMEOUT=yes EXIT=2 LOGS=ok SCAN=$scan_rc\$" "$OUT/status.txt" || fail_case "$scenario-status"
    expect_result "$scenario-scan" "$scan_rc" "$scan_result" scan_log "$OUT/newest-debug-run1.txt" run "$RUN_ID-debug-run1"
}

check=12
new_phase old-done
started=$SECONDS
expect_result foreign-done 0 PASS phase debug run1 run
[[ $((SECONDS - started)) -ge 3 ]] || fail_case foreign-done-ended-wait
new_phase second-start
expect_result second-start 2 'HARNESS_ERROR start' phase debug run1 run
new_phase late-start
expect_result second-pid-start-during-stop 2 'HARNESS_ERROR start' phase debug run1 run
expect_result second-pid-outside-pid-dump 0 PASS scan_log "$OUT/newest-debug-run1.txt" run "$RUN_ID-debug-run1"
new_phase late-foreign-start
expect_result second-pid-different-nonce 0 PASS phase debug run1 run
new_phase good
: >"$dev/offline-tag-dump"
expect_result final-tag-unreadable 2 'HARNESS_ERROR adb' phase debug run1 run
new_phase good
: >"$dev/empty-tag-dump"
expect_result final-tag-missing-start 2 'HARNESS_ERROR start' phase debug run1 run
new_phase crash-before
crash_entry "$(crash_lines 1999)" 1999 >"$dev/old-crash"
crash_block 4242 >"$t/attributed-crash"
expect_result crash-before-start 1 'CHECK_FAILED crash-before-start' short_phase 10 3 debug run1 run
cmp -s -- "$t/attributed-crash" "$OUT/newest-debug-run1.crash.txt" || fail_case crash-before-evidence
new_phase crash-before
crash_entry "$(crash_lines 1999)" 1999 >"$dev/old-crash"
{
    crash_entry $'FATAL EXCEPTION: unrelated\nProcess: org.example.foreign, PID: 4242' 4242 AndroidRuntime E 4250
    crash_entry 'other PID and tag' 1999 Runtime
    crash_entry "$(crash_lines 4242)"
    # An independent entry with exactly the same timestamp, PID, TID, priority and tag.
    crash_entry 'same prefix, unrelated text after the crash'
    crash_entry 'same PID and time, different TID' 4242 AndroidRuntime E 4251
    crash_entry 'same PID and TID, different timestamp' 4242 AndroidRuntime E 4244 124
} >"$dev/fixtures/$RUN_ID-debug-run1/crash"
HOSTADDR=127.0.0.1 ANDROID_LOG_TAGS='WpisnikCheck:I *:S' expect_result same-prefix-after-crash 1 'CHECK_FAILED crash-before-start' short_phase 10 3 debug run1 run
cmp -s -- "$t/attributed-crash" "$OUT/newest-debug-run1.crash.txt" || fail_case same-prefix-after-crash-evidence
new_phase no-start
{
    crash_entry 'FATAL EXCEPTION: unrelated'
    crash_entry "Process: $app, PID: 4242"
    crash_entry "Process: $app, PID: 4242" 4242 AndroidRuntime E 4250
    crash_entry "Process: $app, PID: 4242" 4242 AndroidRuntime E 4244 124
} >"$dev/fixtures/$RUN_ID-debug-run1/crash"
HOSTADDR=127.0.0.1 expect_result process-from-another-record 2 'HARNESS_ERROR no-start' short_phase 10 3 debug run1 run
[[ ! -e $OUT/newest-debug-run1.crash.txt ]] || fail_case unrelated-process-exported
new_phase no-start
{
    crash_entry "$(crash_lines 4242)" 4242 Runtime
    crash_entry "$(crash_lines 4242)" 4242 AndroidRuntime W
    crash_entry "$(crash_lines 4242)" 4243
    crash_entry "FATAL EXCEPTION: main"$'\n'"Process: $app:other, PID: 4242"
} >"$dev/fixtures/$RUN_ID-debug-run1/crash"
HOSTADDR=127.0.0.1 expect_result wrong-crash-metadata 2 'HARNESS_ERROR no-start' short_phase 10 1 debug run1 run
[[ ! -e $OUT/newest-debug-run1.crash.txt ]] || fail_case wrong-crash-metadata-exported
new_phase no-start
expect_result no-start 2 'HARNESS_ERROR no-start' short_phase 10 3 debug run1 run
new_phase no-start
crash_entry "$(crash_lines 1999)" 1999 >"$dev/old-crash"
expect_result old-crash-same-second 2 'HARNESS_ERROR no-start' short_phase 10 3 debug run1 run
[[ ! -e $OUT/newest-debug-run1.crash.txt ]] || fail_case old-crash-evidence
new_phase good
printf header >"$dev/prelaunch-crash-fault"
expect_result malformed-prelaunch-crash 2 'HARNESS_ERROR adb' phase debug run1 run
[[ ! -e $dev/active ]] || fail_case malformed-prelaunch-crash-launched
for fault in header payload terminator uid buffer exit; do
    new_phase crash-before
    printf '%s' "$fault" >"$dev/fixtures/$RUN_ID-debug-run1/crash-fault"
    HOSTADDR=127.0.0.1 expect_result "bad-crash-$fault" 2 'HARNESS_ERROR adb' short_phase 10 1 debug run1 run
    [[ ! -e $OUT/newest-debug-run1.crash.txt ]] || fail_case "bad-crash-$fault-exported"
done
new_phase crash
expect_result process-died 1 'CHECK_FAILED crash' phase debug run1 run
new_phase no-done
expect_timedout timeout 2 'HARNESS_ERROR done count 0' short_phase 3 30
new_phase partial
expect_timedout partial-timeout 2 'HARNESS_ERROR checks missing 1' short_phase 3 30
new_phase fail-hang
expect_timedout fail-timeout 1 'CHECK_FAILED check 7 http-no-filter' short_phase 3 30
new_phase late-done
expect_timedout late-done-timeout 0 PASS paused_poll_phase 3 30
new_phase good
: >"$dev/late-first-start"
# Hold the next poll until the delayed START and DONE are both readable.
expect_result first-start-after-deadline 2 'HARNESS_ERROR no-start' paused_poll_phase 15 2 debug run1 run
expect_result late-start-raw-scan 0 PASS scan_log "$OUT/newest-debug-run1.txt" run "$RUN_ID-debug-run1"
# Log events can arrive while am start -W still owes its acknowledgement.
new_phase good
printf '5' >"$dev/launch-reply-delay"
expect_result timely-markers-before-launch-reply 0 PASS short_phase 4 3 debug run1 run
new_phase good
printf '5' >"$dev/launch-reply-delay"
: >"$dev/late-first-start"
expect_result late-start-before-launch-reply 2 'HARNESS_ERROR no-start' short_phase 12 2 debug run1 run
new_phase late-done
printf '6' >"$dev/launch-reply-delay"
expect_timedout late-done-before-launch-reply 0 PASS short_phase 3 30
new_phase partial
: >"$dev/slow-phase-pidof"
PATH=$t/timeout-bin:$PATH expect_timedout slow-phase-pid-query 2 'HARNESS_ERROR checks missing 1' short_phase 4 30
python3 - "$t/timeout.calls" "$app" <<'PY_PID_BOUND' || fail_case phase-pid-query-bounds
from pathlib import Path
import sys
calls = [block.splitlines() for block in Path(sys.argv[1]).read_text().split('\n---\n') if block]
bounds = [int(call[call.index('-k') + 2]) for call in calls if call[-1] == f'pidof {sys.argv[2]}; echo pidof-exit=$?']
assert len(bounds) == 2 and 1 <= bounds[0] <= 4 and bounds[1] == 60, bounds
PY_PID_BOUND
# Snapshot, cleanup and pidof results when a launch acknowledgement is outstanding.
new_phase good
: >"$dev/late-first-start"
printf '6' >"$dev/launch-reply-delay"
crash_entry "$(crash_lines 4242)" >"$dev/fixtures/$RUN_ID-debug-run1/late-crash"
expect_result crash-after-start-cutoff 2 'HARNESS_ERROR no-start' short_phase 12 2 debug run1 run
[[ ! -e $OUT/newest-debug-run1.crash.txt ]] || fail_case crash-past-cutoff-exported
new_phase crash-before
printf '5' >"$dev/launch-reply-delay"
printf 'error' >"$dev/launch-status"
expect_result crash-refused-launch 2 'HARNESS_ERROR launch' short_phase 12 2 debug run1 run
[[ ! -e $OUT/newest-debug-run1.crash.txt ]] || fail_case unconfirmed-crash-exported
for kind in refused disconnected; do
    for mode in good partial; do
        new_phase "$mode"
        printf '3' >"$dev/launch-reply-delay"
        reason=launch
        if [[ $kind == refused ]]; then printf 'timeout' >"$dev/launch-status"
        else : >"$dev/launch-exit-error"; reason=adb; fi
        expect_result "cleanup-$kind-$mode" 2 "HARNESS_ERROR $reason" short_phase 12 5 debug run1 run
        [[ -s $OUT/newest-debug-run1.txt && -f $dev/stopped ]] || fail_case "missing-stop-or-dump-$kind-$mode"
        grep -Fxq 'pidof-empty' "$t/sequence.calls" || fail_case "unverified-stop-$kind-$mode"
        scan=0
        if [[ $mode == partial ]]; then scan=2; fi
        grep -Eq " LAUNCH=failed PID=4242 TIMEOUT=no EXIT=2 LOGS=ok SCAN=$scan$" "$OUT/status.txt" ||
            fail_case "lost-launch-evidence-$kind-$mode"
    done
done
for reply in 1 124 malformed noisy; do
    new_phase partial
    printf '%s' "$reply" >"$dev/pid-query-result"
    PATH=$t/timeout-bin:$PATH expect_result "failed-pid-query-at-deadline-$reply" 2 'HARNESS_ERROR adb' short_phase 4 30 debug run1 run
    grep -Eq ' TIMEOUT=yes EXIT=2 LOGS=ok SCAN=2$' "$OUT/status.txt" || fail_case "pid-query-status-$reply"
done
new_phase good
: >"$dev/slow-final-dump"
expect_result completed-before-slow-dump 0 PASS short_phase 12 5 debug run1 run
new_phase partial
: >"$dev/slow-final-dump"
expect_timedout timed-out-before-slow-dump 2 'HARNESS_ERROR checks missing 1' short_phase 3 30
new_phase partial
: >"$dev/stream-error"
expect_result reader-died-during-poll 2 'HARNESS_ERROR adb' short_phase 10 5 debug run1 run
new_phase good
WPISNIK_PHASE_TIMEOUT=1 PATH=$t/timeout-bin:$PATH expect_result inherited-phase-limit 0 PASS phase debug run1 run
expect_result fixed-run-stream-bound 0 1 grep -xc 630 "$t/timeout.calls"
new_phase good
: >"$dev/offline-dump"
expect_result offline-dump 2 'HARNESS_ERROR adb' phase debug run1 run
new_phase good
: >"$dev/refuse-crash-uid"
expect_result refuse-crash-uid 2 'HARNESS_ERROR adb' phase debug run1 run
expect_result no-broadened-crash-read 0 1 grep -xc logcat "$t/adb.calls"
fresh_device
expect_result pidof-absent 0 '' proc_pids
: >"$dev/pid-offline"
expect_result pidof-offline 2 'HARNESS_ERROR adb' proc_pids
new_phase late
ANDROID_LOG_TAGS='WpisnikCheck:I Runtime:S AndroidRuntime:S *:S' expect_result late-linkage 1 'CHECK_FAILED linkage java.lang.NoSuchMethodError: x' phase debug run1 run
[[ ! -e $dev/inherited-log-tags ]] || fail_case logcat-inherited-host-filter
grep -Fq 'java.lang.NoSuchMethodError: x' "$OUT/newest-debug-run1.full.txt" || fail_case unfiltered-full-dump
python3 - "$t/sequence.calls" "$app" <<'PY_LATE' || fail_case late-capture-order
import sys
from pathlib import Path
calls = Path(sys.argv[1]).read_text().splitlines()
stop = calls.index(f'am force-stop {sys.argv[2]}')
empty = calls.index('pidof-empty', stop)
dump = calls.index('--pid=4242', empty)
assert stop < empty < dump
PY_LATE
finish_check

check=13
fresh_device
printf 'verify\n' >"$dev/dexopt"
make_build
rc=0
PATH=$t/timeout-bin:$PATH build_sequence debug || rc=$?
[[ $rc == 0 ]] || fail_case "good-emulator-status-$rc"
{
    printf 'newest-debug-%s PASS\n' install protected keygen1 run1 reset keygen2 run2
} | cmp -s -- - "$OUT/summary.txt" || fail_case emulator-summary
python3 - "$t" "$app" "$probe" <<'PY_SEQUENCE' || fail_case emulator-sequence
from collections import Counter
from pathlib import Path
import hashlib
import sys

root, app, probe = Path(sys.argv[1]), *sys.argv[2:]
def reads(file):
    return [block.splitlines() for block in (root / file).read_text().split('\n---\n') if block]

def shell(command):
    return ['-s', 'fake-serial', 'shell', command]

def adb(*args):
    return ['-s', 'fake-serial', *args]

def query(package):
    return shell(f'dumpsys package {package}; echo dumpsys-exit=$?')

def measure(package):
    return shell(f'p=$(pm path {package}) && sha256sum "${{p#package:}}"')

apks, out = root / 'apks', root / 'out'
qa, qp = query(app), query(probe)
installs = [adb('install', '-t', str(apks / name)) for name in ('devicetest-debug.apk', 'gateprobe-debug.apk')]
dump_at = '12-03 14:15:16.000'
phase_calls = [
    shell(f'am start -W -n {app}/.CheckActivity --es phase {kind} --es nonce r1-debug-{label}')
    for kind, label in [('keygen', 'keygen1'), ('run', 'run1'), ('keygen', 'keygen2'), ('run', 'run2')]
]
for launch in (phase_calls[1], phase_calls[3]):
    launch[3] = next(call[3] for call in reads('adb.calls') if call[:3] == launch[:3] and call[3].startswith(launch[3] + ' --es sshUrl '))
    assert launch[3].split()[12::3] == ['sshUrl', 'httpUrl', 'noFilterUrl', 'httpUser', 'httpPassword',
                                      'hostFp', 'posts', 'caPem', 'otherCaPem', 'ppKey', 'ppPub']
    assert '--ei posts 12' in launch[3]

def phase(i, label):
    return [phase_calls[i], ['tag-done', f'r1-debug-{label}'], shell(f'am force-stop {app}'),
            shell(f'pidof {app}; echo pidof-exit=$?'), ['pidof-empty', app],
            adb('logcat', '-d', '-v', 'threadtime', '-T', dump_at, f'--pid={4001+i}', '*:V'),
            adb('logcat', '-d', '-v', 'threadtime', '-T', dump_at, '-s', 'WpisnikCheck:I')]

def server(op, *args):
    return [op, str(root / 'state'), *args]

expected = [shell('getprop ro.build.version.sdk'), qa, ['absent', app], installs[0], measure(app),
            shell(f'pm grant {app} android.permission.ACCESS_LOCAL_NETWORK'), qp, ['absent', probe],
            installs[1], measure(probe), shell('pm list packages -U'), shell(f'dumpsys package {probe}'),
            shell(f'am start -W -n {probe}/.ProbeActivity --es nonce r1-debug-probe'), qp,
            adb('uninstall', probe), qp, ['absent', probe],
            *phase(0, 'keygen1'), server('authorize', 'ssh-ed25519 YWJjZA=='), *phase(1, 'run1'),
            server('reset'),
            *phase(2, 'keygen2'), server('authorize', 'ssh-ed25519 ZWZnaA=='), *phase(3, 'run2'),
            server('reset'), qa, adb('uninstall', app), qa, ['absent', app]]
sequence = reads('sequence.calls')
for want in expected:
    index = sequence.index(want)
    sequence = sequence[index + 1:]
assert not (out / '.owned').read_text()
assert (out / '.measured').read_text().splitlines() == [
    f'INSTALLED_{label}=' + hashlib.sha256(Path(call[-1]).read_bytes()).hexdigest()
    for label, call in zip(('debug', 'probe'), installs)
]
assert not list(out.glob('newest-debug-dexopt-*.txt'))
calls = reads('adb.calls')
assert not any(call[-1].startswith('cmd package compile ') for call in calls)
assert shell(f'dumpsys package {app}') not in calls
assert all(len(a) == 4 for a in calls if a[2] == 'shell')
assert not any('-c' in a or '-r' in a or any('run-as' in x for x in a) for a in calls)
expected_bounds = []
phase_bounds = iter((150, 630, 150, 630))
for call in calls:
    bound = 60
    if call[2] == 'install':
        bound = 180
    elif call[2:4] == ['logcat', '-v'] and call[-1] == 'WpisnikCheck:I' and 'WpisnikProbe:I' not in call:
        bound = next(phase_bounds)
    expected_bounds.append(('-k', '5', str(bound), 'env', '-u', 'ANDROID_LOG_TAGS', 'adb', *call))
assert next(phase_bounds, None) is None
bounds = reads('timeout.calls')
term = [c for c in bounds if c[3:5] == ['python3', '-IB']]
if (root / 'repo/tools/emulator/gate-process.py').is_file():
    assert len(term) == 5
    assert all(c[:3] == ['-k', '5', '5'] and c[5] == str(root / 'repo/tools/emulator/gate-process.py') and
               c[6] == 'term' and len(c) == 9 and all(v.isdecimal() for v in c[7:]) for c in term)
assert Counter(tuple(c) for c in bounds if c not in term) == Counter(expected_bounds)
status = (out / 'status.txt').read_text().splitlines()
assert len(status) == 7
assert all(line.split()[0] == step.split()[0] and
           [x.partition('=')[0] for x in line.split()[1:]] ==
           'INSTALL GRANT LAUNCH PID TIMEOUT EXIT LOGS SCAN'.split()
           for line, step in zip(status, (out / 'summary.txt').read_text().splitlines()))
PY_SEQUENCE
fresh_device
make_build
rc=0
HOSTADDR=127.0.0.1 WANT_SDK='' build_sequence debug || rc=$?
[[ $rc == 0 ]] || fail_case "good-pixel-status-$rc"
printf 'newest-debug-%s PASS\n' install keygen1 run1 reset keygen2 run2 | cmp -s -- - "$OUT/summary.txt" || fail_case pixel-summary
rc=0
grep -Eq 'gateprobe|pm grant|ro.build.version.sdk' "$t/adb.calls" || rc=$?
[[ $rc == 1 ]] || fail_case pixel-probe-grant-or-sdk
finish_check

check=14
build_result() {
    local label=$1 want=$2 status=$3 build=${4:-debug} rc=0
    build_sequence "$build" || rc=$?
    [[ $rc == "$status" ]] || fail_case "$label: build status $rc expected $status"
    if [[ $want == *' ' ]]; then
        grep -Fq -- "$IMAGE-$build-$want" "$OUT/summary.txt" || fail_case "$label: missing summary prefix [$want]"
    else
        grep -Fxq -- "$IMAGE-$build-$want" "$OUT/summary.txt" || fail_case "$label: missing summary [$want]"
    fi
}
no_install_or_uninstall() {
    local rc=0
    grep -Exq 'install|uninstall' "$t/adb.calls" || rc=$?
    [[ $rc == 1 ]] || fail_case "$1: unexpected install/uninstall"
}
count_uninstall() {
    local count rc=0
    count=$(grep -xc uninstall "$t/adb.calls") || rc=$?
    [[ $rc -le 1 && $count == "$2" ]] || fail_case "$1: uninstall count [$count], expected $2"
}
expect_phase_status() {
    local step="$IMAGE-debug-$1"
    LC_ALL=C awk -v step="$step" -v rc="$2" -v scan="$3" '
        $1 == step { count++; valid = ($7 == "EXIT=" rc && $9 == "SCAN=" scan) }
        END { exit !(count == 1 && valid) }
    ' "$OUT/status.txt" || fail_case "$step: expected EXIT=$2 SCAN=$3"
}

fresh_device
printf '10\n' >"$dev/$app"
build_result user-10 'install HARNESS_ERROR present' 2
no_install_or_uninstall user-10
for fault in query-offline query-empty query-unknown; do
    fresh_device
    : >"$dev/$fault"
    build_result "$fault" 'install HARNESS_ERROR package-query' 2
    no_install_or_uninstall "$fault"
done
fresh_device
make_build
: >"$dev/handoff"
HOSTADDR=127.0.0.1 expect_result handoff-debug 0 '' build_sequence debug
HOSTADDR=127.0.0.1 build_result handoff 'install HARNESS_ERROR present' 2 release
count_uninstall handoff 1
cmp -s -- /dev/null "$OUT/.owned" || fail_case stale-ownership
# shellcheck disable=SC2016 # awk's $0 is the recorded argument.
expect_result handoff-app-uninstall 0 1 awk -v p="$app" 'prev=="uninstall" && $0==p {n++} {prev=$0} END {print n+0}' "$t/adb.calls"

fresh_device
expect_result cleanup-install 0 '' install_measured debug
: >"$dev/query-offline"
expect_result cleanup-query 2 "HARNESS_ERROR uninstall $app" uninstall_owned "$app"
count_uninstall cleanup-query 0
expect_result cleanup-owned 0 "$app" grep -Fx "$app" "$OUT/.owned"

for fault in install-fail install-partial; do
    fresh_device
    : >"$dev/$fault"
    build_result "$fault" 'install HARNESS_ERROR install' 2
    expect_result "$fault-early-end" 0 "newest-debug-install HARNESS_ERROR install" grep . "$OUT/summary.txt"
    if [[ $fault == install-partial ]]; then
        count_uninstall "$fault" 1
        expect_result partial-absent 0 '' package_absent
    else
        count_uninstall "$fault" 0
    fi
    cmp -s -- /dev/null "$OUT/.owned" || fail_case "$fault: ownership retained"
done
fresh_device
printf '0\n' >"$dev/$probe"
build_result probe-present 'protected HARNESS_ERROR present' 2
count_uninstall probe-present 1
[[ -f $dev/$probe ]] || fail_case probe-not-owned
fresh_device
printf '34\n' >"$dev/sdk"
WANT_SDK=33 build_result wrong-sdk 'install HARNESS_ERROR sdk' 2
no_install_or_uninstall wrong-sdk
fresh_device
: >"$dev/wrong-sha"
build_result wrong-sha 'install HARNESS_ERROR installed-apk' 2
count_uninstall wrong-sha 1

# Later build faults do not need the protection step again.
HOSTADDR=127.0.0.1
for fault in verify wrong-path wrong-isa; do
    fresh_device
    make_build good release
    printf '%s\n' "$fault" >"$dev/dexopt"
    build_result "$fault" 'compile HARNESS_ERROR compile-status ' 2 release
done
fresh_device
seed_app
printf '0\n' >"$dev/$probe"
printf 'probe-only\n' >"$dev/dexopt"
expect_result package-compile 0 '' compile_speed release 1 "$probe"
{
    printf '%s\n' "cmd package compile -m speed -f $probe" "pm path $probe" "dumpsys package $probe"
} | cmp -s -- - <(grep -E '^(cmd package compile|pm path|dumpsys package)' "$t/adb.calls") || fail_case package-compile-target
expect_result default-compile 2 'HARNESS_ERROR compile-status *' compile_speed release 2

new_phase good
: >"$dev/survive-stop"
expect_result unverified-stop 2 'HARNESS_ERROR stop' phase debug run1 run
[[ -s $OUT/newest-debug-run1.txt ]] || fail_case unverified-stop-missing-log
for fault in same-process fail different-key; do
    fresh_device
    make_build "$fault"
    case $fault in
        same-process) build_result "$fault" 'run1 HARNESS_ERROR same-process' 2; expect_phase_status run1 2 0 ;;
        fail) build_result "$fault" 'run1 CHECK_FAILED check 7 http-no-filter' 1; expect_phase_status run1 1 1 ;;
        different-key) build_result "$fault" 'run1 CHECK_FAILED pubkey' 1; expect_phase_status run1 1 0 ;;
    esac
done
# A failed keygen can have a syntactically valid public key, but it is never used.
fresh_device
make_build
record 'WPISNIK-CHECK 1 FAIL keygen: synthetic' WpisnikCheck 4001 >>"$dev/fixtures/$RUN_ID-debug-keygen1/dump"
cp "$dev/fixtures/$RUN_ID-debug-keygen1/dump" "$dev/fixtures/$RUN_ID-debug-keygen1/tag"
record 'WPISNIK-DONE 0/1' WpisnikCheck 4001 >"$dev/fixtures/$RUN_ID-debug-keygen1/done"
build_result no-authorize-on-failed-scan 'keygen1 CHECK_FAILED check 1 keygen' 1
cmp -s -- /dev/null "$t/git-servers.calls" || fail_case authorized-key-from-failed-scan

# Preserve both the check failure and the cleanup error on the terminal step.
: >"$dev/uninstall-stays"
rm -- "$OUT/summary.txt" "$OUT/status.txt"
build_result failed-keygen-and-cleanup "keygen1 HARNESS_ERROR uninstall $app (after CHECK_FAILED check 1 keygen)" 2
expect_phase_status keygen1 2 1
fresh_device
make_build
: >"$dev/refuse-authorization"
build_result authorization-failure 'keygen1 HARNESS_ERROR authorize' 2
expect_phase_status keygen1 2 0

HOSTADDR=10.0.2.2
for fault in started unexpected-start probe-dump-permission same-uid; do
    fresh_device
    make_build "$fault"
    case $fault in
        started|unexpected-start) build_result "$fault" 'protected CHECK_FAILED activity-not-protected' 1 ;;
        *) : >"$dev/$fault"; build_result "$fault" 'protected HARNESS_ERROR probe' 2 ;;
    esac
done
fresh_device
make_build started
: >"$dev/probe-uninstall-stays"
build_result probe-failure-and-cleanup 'protected HARNESS_ERROR probe-uninstall (after CHECK_FAILED activity-not-protected)' 2
fresh_device
make_build
: >"$dev/uninstall-stays"
HOSTADDR=127.0.0.1 build_result retained-package "run2 HARNESS_ERROR uninstall $app" 2
expect_phase_status run2 2 0
[[ -f $dev/$app && -s $OUT/.owned ]] || fail_case unverified-uninstall-dropped-ownership
finish_check
