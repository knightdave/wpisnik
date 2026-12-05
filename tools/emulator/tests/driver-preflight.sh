# shellcheck shell=bash
if ! declare -F gate_selftest_ready >/dev/null || ! gate_selftest_ready; then
    printf '%s\n' 'Use run-device-gate-selftest.sh to run the gate tests.' >&2
    if (return 0 2>/dev/null); then return 2; fi
    exit 2
fi

check=16
driver_case arguments
for opt in invalid missing; do
    args=()
    if [[ $opt == invalid ]]; then args=(--image 30); fi
    driver_run 2 "${args[@]}"
    grep -q '^refused:' "$t/driver.log" || fail_case "not an option refusal: $opt"
    no_contact
done
printf 'modified\n' >>"$repo/README.md"
driver_run 2 --image newest
no_contact
"${fixture_git[@]}" restore -- README.md
: >"$repo/extra.txt"
driver_run 2 --image newest
no_contact
GIT_DIR=$other/.git GIT_WORK_TREE=$other driver_run 2 --image newest
no_contact
rm -f -- "$repo/extra.txt"
finish_check
# The intended first red boundary is the missing driver, not a cascade of
# subsequent fixture failures due to the unimplemented CLI.
if [[ $failed != 0 ]]; then exit "$failed"; fi

check=17
driver_case locked
mkdir -p -- "$remote_gate/.state/lock.d"
printf '%s\n' "$stale" >"$remote_gate/.state/lock.d/owner"
driver_run 2 --image newest
[[ -n $run ]] || fail_case missing-lock-refusal-run
line_is "$stale" "$remote_gate/.state/lock.d/owner"
not_matching '(^|[[:space:]])tar([[:space:]]|$)' "$t/ssh.calls"
absent_path "$t/rsync.calls"
absent_path "$t/gradlew.calls"

# Foreign accounts must not be able to exchange path components under the run.
for component in home tmp root runs; do
    driver_case unsafe-directory
    case $component in
        home) path=$GATE_TEST_REMOTE ;;
        tmp) path=$GATE_TEST_REMOTE/tmp ;;
        root) path=$remote_gate ;;
        runs) path=$remote_gate/runs ;;
    esac
    chmod g+w "$path"
    old_mode=$(stat -c %a "$path")
    rc=0
    "$driver" --image newest >"$t/driver.log" 2>&1 || rc=$?
    [[ $rc == 2 || $rc == 3 ]] || fail_case "accepted writable $component"
    [[ $(stat -c %a "$path") == "$old_mode" ]] || fail_case "changed writable $component"
    absent_path "$t/gradlew.calls"
    chmod g-w "$path"
done
finish_check

check=18
for fault in good duplicate; do
    driver_case "$fault"
    driver_run 0 --image newest
    cleaned
    provenance_is "SOURCE=$commit" "TREE=$tree" DIRTY=clean OUTCOME=PASS \
        EMULATOR=absent ADB=absent SERVERS=absent AVD=absent PORTS=closed
    while IFS= read -r installed; do
        [[ $installed == --- ]] || provenance_is "$installed"
    done <"$t/installed.calls"
    [[ $(grep -c '^INSTALLED_' "$t/installed.calls") == 3 ]] || fail_case install-measurement-count
    if [[ $fault == good ]]; then
        [[ -f $t/service.stopped ]] || fail_case fixture-service-did-not-reach-stop
        printf 'STOPPED fixture\n' | cmp -s -- - "$evidence/servers-stop.txt" || fail_case teardown-scope
        printf 'fixture teardown diagnostic\n' | cmp -s -- - "$evidence/servers-stop.err" || fail_case teardown-diagnostic
        home="$rundir/home"
        printf '%s\n' "$home" "$home/xdg/config" "$home/xdg/cache" "$home/xdg/data" "$home/xdg/state" \
            "$home/tmp" /dev/null 1 unset unset | cmp -s -- - "$t/nix-env.txt" || fail_case nix-launch-environment
        [[ -f $t/java-home-set ]] || fail_case jvm-user-home
        expect_result driver-bundle 0 "BUNDLE OK $run" bundle_ok "$evidence" newest "$commit" "${driver_steps[*]}" 'debug release probe'
    else
        expect_result driver-duplicate 1 'BUNDLE BAD 2: debug and release have the same artifact hash' \
            bundle_ok "$evidence" newest "$commit" "${driver_steps[*]}" 'debug release probe'
    fi
    printf 'newest-%s PASS\n' "${driver_steps[@]}" | cmp -s -- - "$evidence/summary.txt" || fail_case driver-summary
    printf '%s\n' :devicetest:assembleDebug :devicetest:assembleRelease :gateprobe:assembleDebug :app:assembleRelease --- |
        cmp -s -- - "$t/gradlew.calls" || fail_case driver-gradle-args
    printf '%s\n' "$rundir/src" "$rundir/home" "$t/sdk" | cmp -s -- - "$t/gradle-env.txt" || fail_case driver-gradle-env
    printf '%s\n' "$rundir/src" develop .#emulator --command bash tools/emulator/run-device-gate.sh --remote "$run" newest "$commit" "$tree" gate |
        cmp -s -- - "$t/nix-stage.txt" || fail_case driver-archived-command
    [[ -f $evidence/newest-debug-extra\ line.txt ]] || fail_case evidence-path-with-space
    python3 - "$t" "$evidence" <<'PY_DRIVER' || fail_case driver-transcript
import base64
import re
import sys
from pathlib import Path
root, evidence = map(Path, sys.argv[1:])
def calls(name):
    return [block.splitlines() for block in (root / f'{name}.calls').read_text().split('\n---\n') if block]
ssh = calls('ssh')
assert ssh and all(call[1] == 'wpisnik-emulator' for call in ssh)
starts = [call for call in ssh if 'tools/emulator/run-device-gate.sh --launch' in ' '.join(call)]
assert len(starts) == 1
for call in ssh[ssh.index(starts[0]) + 1:]:
    assert call[2:] == ['bash', '-s'], call
adb = calls('adb')
assert len([c for c in adb if len(c) == 4 and c[0] == '-L' and c[1].startswith('acceptfd:')
            and c[2:] == ['nodaemon', 'server']]) == 1, adb
client = ['-H', '127.0.0.1', '-P', '5037']
selected = [*client, '-t', '73']
assert all(c[:4] == client for c in adb[1:]), adb
console = adb.index([*client, '-s', 'emulator-5554', 'emu', 'avd', 'name'])
quiet = adb.index([*selected, 'shell', 'setprop log.tag.adbd S'])
identity = adb.index([*selected, 'shell', 'getprop ro.boot.qemu.avd_name'])
assert console < identity < quiet < min(i for i, c in enumerate(adb) if c[6:7] == ['install'])
assert all(c[:6] == selected for c in adb[quiet:]), adb
compile_call = [*selected, 'shell', 'cmd package compile -m speed -f pl.rycerz.wpisnik.devicetest']
release_install = next(i for i, c in enumerate(adb) if c[6:7] == ['install'] and c[-1].endswith('/devicetest-release.apk'))
assert adb.count(compile_call) == 1 and adb.index(compile_call) > release_install
assert not list(evidence.glob('newest-debug-dexopt-*.txt'))
for n in (1, 2):
    dexopt = (evidence / f'newest-release-dexopt-{n}.txt').read_text()
    assert 'org.example.foreign' not in dexopt and '[status=speed]' in dexopt
fixed = {'SHA256SUMS', 'provenance.txt', 'summary.txt', 'status.txt', 'release-mapping.txt', 'sshd.log', 'http.log', 'servers-stop.txt', 'servers-stop.err'}
assert fixed <= {p.name for p in evidence.iterdir()}
for p in evidence.iterdir():
    assert p.name in fixed or re.fullmatch(r'newest-(debug|release)-.*\.txt', p.name), p
    for secret in (b'synthetic password !', base64.b64encode(b'synthetic password !'), b'c3ludGhldGljCg=='):
        assert secret not in p.read_bytes(), p
PY_DRIVER
done
finish_check

check=19
for fault in emulator avd servers bad-stop-record ports export newline linked-log partial; do
    driver_case "$fault"
    driver_run 3 --image newest
    case $fault in
        emulator) kept EMULATOR=present ;;
        avd) kept AVD=present ;;
        servers|bad-stop-record) kept SERVERS=present ;;
        ports)
            kept PORTS=open
            [[ -f $evidence/summary.txt ]] || fail_case ports-import
            provenance_is PORTS=closed
            ;;
        export) kept 'RUNDIR=kept'; short_evidence; [[ -d $rundir/out/export ]] || fail_case lost-export ;;
        newline|linked-log|partial)
            kept 'RUNDIR=kept'; short_evidence
            absent_path "$rundir/out/export"
            ;;
    esac
    kept_id=$run
    driver_run 2 --image newest
    line_is "$kept_id" "$remote_gate/.state/lock.d/owner"
done
finish_check
