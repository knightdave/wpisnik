# shellcheck shell=bash
if ! declare -F gate_selftest_ready >/dev/null || ! gate_selftest_ready; then
    printf '%s\n' 'Use run-device-gate-selftest.sh to run the gate tests.' >&2
    if (return 0 2>/dev/null); then return 2; fi
    exit 2
fi

# Driver checks use a separate fake remote home per case. SSH executes only
# locally, and every Android/fixture executable is synthetic. Emulator fakes
# get no test variables through env -i: their paths supply the fixture root.
cat >"$fakes/ssh" <<'FAKE_SSH'
#!/usr/bin/env bash
set -euo pipefail
source "$GATE_TEST_ROOT/fake-lib.sh"
while [[ ${1-} == -o ]]; do shift 2; done
[[ $# -ge 2 && $1 == wpisnik-emulator ]] || exit 99
export HOME=$GATE_TEST_REMOTE
export NIX_CONFIG='warn-dirty = false' GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=color.ui GIT_CONFIG_VALUE_0=never
export XDG_CONFIG_HOME=$HOME/login-config XDG_CACHE_HOME=$HOME/login-cache
cd -- "$HOME"
write_fake_helpers ssh "$PWD" "$@"
shift
if [[ ${GATE_FAULT-} == truncated-export && $* == *' --launch '* ]]; then
    bash -c "$*" >"$GATE_TEST_ROOT/launcher.reply" || :
    # The host gets the prefix through EXPORT if transmitted, then loses SSH.
    awk '/^$/ || /^HARNESS_ERROR workers$/ { exit } { print } /^EXPORT / { exit }' "$GATE_TEST_ROOT/launcher.reply"
    exit 255
fi
exec bash -c "$*"
FAKE_SSH
cat >"$fakes/rsync" <<'FAKE_RSYNC'
#!/usr/bin/env bash
set -euo pipefail
source "$GATE_TEST_ROOT/fake-lib.sh"
write_fake_helpers rsync "$@"
[[ ${GATE_FAULT-} != export ]] || exit 1
args=("$@")
source_path=${args[-2]}
destination=${args[-1]}
[[ $source_path =~ ^wpisnik-emulator:tmp/wpisnik-gate/runs/[0-9]{8}-[0-9]{6}-[0-9a-z]{4}/out/export/$ &&
   $destination == "$GATE_TEST_ROOT/"* ]] || exit 99
cp -PR -- "$GATE_TEST_REMOTE/${source_path#wpisnik-emulator:}." "$destination"
FAKE_RSYNC
cat >"$fakes/avdmanager" <<'FAKE_AVD'
#!/usr/bin/env bash
set -euo pipefail
source "$GATE_TEST_ROOT/fake-lib.sh"
write_fake_helpers avdmanager "$@"
[[ ${ANDROID_AVD_HOME-} == "$GATE_TEST_REMOTE/tmp/wpisnik-gate/runs/"*/avd &&
   $2 == avd && $3 == -n && $4 == wpisnik-gate-* ]] || exit 99
case $1 in
    create) mkdir -- "$ANDROID_AVD_HOME/$4.avd"; touch -- "$ANDROID_AVD_HOME/$4.ini" ;;
    delete)
        if [[ ${GATE_FAULT-} != avd ]]; then
            rm -f -- "$ANDROID_AVD_HOME/$4.ini"
            rmdir -- "$ANDROID_AVD_HOME/$4.avd"
        fi
        ;;
    *) exit 99 ;;
esac
FAKE_AVD
cp -- "$here/tests/fixtures/worker.py" "$t/worker.py"
cat >"$fakes/emulator" <<'FAKE_EMULATOR'
#!/usr/bin/env bash
set -euo pipefail
root=$(cd -P -- "$(dirname -- "$0")/.." && pwd -P)
printf '%s\n' "$@" '---' >>"$root/emulator.calls"
if [[ $* == -accel-check ]]; then exit 0; fi
[[ $# -ge 4 && $1 == -avd && $2 == wpisnik-gate-* && $3 == -port && $4 == 5554 &&
   $HOME == "$root/"*/tmp/wpisnik-gate/runs/"${2#wpisnik-gate-}"/home ]] || exit 99
source "$root/phase-fixtures.sh"
RUN_ID=${2#wpisnik-gate-}
if [[ $(<"$root/driver-fault") == fail || $(<"$root/driver-fault") == truncated-export ]]; then make_build fail; else make_build; fi
make_build good release
trap 'rm -f -- "$root/emulator.ready"; exit 0' TERM
printf '%s\n' "$2" >"$root/emulator.name"
if [[ $(<"$root/driver-fault") == foreign-listener ]]; then
    # The test owner, not the emulator's subtree, will bind the two ports.
    : >"$root/foreign-launch"
else
    python3 "$root/worker.py" emulator-sockets &
fi
while :; do sleep .1; done
FAKE_EMULATOR
export GATE_TEST_PGREP
GATE_TEST_PGREP=$(type -P pgrep)
cat >"$fakes/pgrep" <<'FAKE_PGREP'
#!/usr/bin/env bash
set -euo pipefail
if [[ -z ${GATE_TEST_REMOTE-} ]]; then exec "$GATE_TEST_PGREP" "$@"; fi
pattern=${*: -1}
case $pattern in
    *'wpisnik-gate-'*) [[ -e $GATE_TEST_ROOT/emulator.ready || ${GATE_FAULT-} == emulator ]] ;;
    *'nodaemon'*) [[ -e $GATE_TEST_ROOT/adb.ready ]] ;;
    *'servers/supervise'*) [[ ${GATE_FAULT-} == servers ]] ;;
    *'run-device-gate'*) exit 1 ;;
    *) exit 99 ;;
esac
FAKE_PGREP
chmod +x "$fakes/"*
{
    declare -p run_names key app dev
    declare -f record make_phase make_probe make_build
} >"$t/phase-fixtures.sh"
export ANDROID_HOME=$t/sdk WPISNIK_EVIDENCE GATE_TEST_REMOTE GATE_FAULT
mkdir "$ANDROID_HOME"
driver=$repo/tools/emulator/run-device-gate.sh
commit=$("${fixture_git[@]}" rev-parse HEAD)
tree=$("${fixture_git[@]}" rev-parse 'HEAD^{tree}')
other=$t/other
other_git=("${fixture_git[@]:0:${#fixture_git[@]}-1}" "$other")
mkdir -- "$other"
"${other_git[@]}" init -q --template=
"${other_git[@]}" -c user.name=Gate -c user.email=gate@example.invalid commit -qm 'Other synthetic checkout' --allow-empty
driver_steps=(debug-install debug-protected debug-keygen1 debug-run1 debug-reset debug-keygen2 debug-run2
    release-install release-keygen1 release-run1 release-compile release-keygen2 release-run2)

driver_case() {
    GATE_FAULT=$1
    GATE_TEST_REMOTE=$(mktemp -d -- "$t/remote.XXXXXX")
    WPISNIK_EVIDENCE=$GATE_TEST_REMOTE/evidence
    remote_gate=$GATE_TEST_REMOTE/tmp/wpisnik-gate
    mkdir -p -- "$remote_gate/runs"
    rm -f -- "$t/ssh.calls" "$t/rsync.calls" "$t/gradlew.calls" "$t/gradle-src.txt" "$t/ss.after" \
        "$t/installed.calls" "$t/nix-stage.txt" "$t/emulator.calls" "$t/emulator.ready" "$t/hold-emulator" "$t/adb.ready" \
        "$t/adb-lost" "$t/adb-replacement-bound" "$t/"*.worker "$t/service.stopped" "$t/foreign-launch" \
        "$t/nix-release" "$t/teardown.ready"
    printf '%s\n' "$1" >"$t/driver-fault"
    declare -px GATE_TEST_ROOT GATE_TEST_REMOTE GATE_FAULT ANDROID_HOME GATE_TEST_PGREP GATE_TEST_SS >"$t/fake-dev-shell"
    rm -f -- "$t/java-home-set" "$t/nix-env.txt"
    fresh_device
}

driver_run() {
    local want=$1 rc=0
    shift
    "$driver" "$@" >"$t/driver.log" 2>&1 || rc=$?
    driver_result "$want" "$rc"
}

driver_result() {
    local first
    [[ $1 == "$2" ]] || fail_case "$GATE_FAULT driver exit $2, expected $1"
    IFS= read -r first <"$t/driver.log" || first=''
    run=${first#RUN }
    if [[ $first != "RUN $run" || ! $run =~ ^[0-9]{8}-[0-9]{6}-[0-9a-z]{4}$ ]]; then run=; fi
    rundir=$remote_gate/runs/$run
    evidence=$WPISNIK_EVIDENCE/$run
}

no_contact() {
    absent_path "$t/ssh.calls"
    absent_path "$t/rsync.calls"
    absent_path "$t/gradlew.calls"
}

line_is() { grep -Fxq -- "$1" "$2" || fail_case "missing $1"; }
not_matching() {
    local rc=0
    grep -Eq -- "$1" "$2" || rc=$?
    [[ $rc == 1 ]] || fail_case "unexpected match or read failure: $1"
}

cleaned() {
    [[ -n $run ]] || { fail_case missing-run; return; }
    printf '%s\n' EMULATOR=absent ADB=absent SERVERS=absent AVD=absent PORTS=closed RUNDIR=absent LOCK=released \
        "EVIDENCE $evidence" | cmp -s -- - <(tail -n 8 "$t/driver.log") || fail_case clean-postcheck
    absent_path "$rundir"
    absent_path "$remote_gate/.state/lock.d"
}

kept() {
    [[ -n $run && -d $rundir ]] || { fail_case missing-kept-run; return; }
    line_is "$1" "$t/driver.log"
    line_is RUNDIR=kept "$t/driver.log"
    line_is LOCK=held "$t/driver.log"
    line_is "$run" "$remote_gate/.state/lock.d/owner"
    [[ -f $rundir/servers/.wpisnik-servers ]] || fail_case missing-kept-server-state
}

provenance_is() {
    local entry count
    for entry; do
        line_is "$entry" "$evidence/provenance.txt"
        count=$(grep -c "^${entry%%=*}=" "$evidence/provenance.txt") || count=0
        [[ $count == 1 ]] || fail_case "provenance count for ${entry%%=*}: $count"
    done
}

short_evidence() {
    printf '%s\n' SHA256SUMS provenance.txt | cmp -s -- - <(find "$evidence" -mindepth 1 -maxdepth 1 -printf '%f\n' | sort) ||
        fail_case short-evidence-contents
}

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
stale=20001201-010203-dead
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
    printf '%s\n' "$rundir/src" develop .#emulator --command bash tools/emulator/run-device-gate.sh --remote "$run" newest "$commit" "$tree" |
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

check=20
# A failed stage runs its port check from an EXIT trap.
ports_after_failure() (
    local listing=$1
    bounded() {
        [[ $* == '10 ss -Hltn' && $listing != unreadable ]] || return 1
        if [[ $listing == occupied ]]; then echo 'LISTEN 0 1 127.0.0.1:18700 0.0.0.0:*'; fi
    }
    trap 'ports_state "18700 18739" none 18700 18701' EXIT
    exit 2
)
expect_result empty-ports-after-failure 2 closed ports_after_failure empty
expect_result occupied-port-after-failure 2 open ports_after_failure occupied
expect_result unreadable-ports-after-failure 2 open ports_after_failure unreadable

driver_case truncated-export
driver_run 3 --image newest
[[ -f $t/linger.ready && ! -e $t/linger.done ]] || fail_case missing-live-nix-descendant
: >"$t/linger.release"
for _ in {1..100}; do [[ -f $t/linger.done ]] && break; sleep .05; done
[[ -f $t/linger.done ]] || fail_case lingering-test-worker
line_is 'HARNESS_ERROR workers' "$t/launcher.reply"
not_matching '^EXPORT ' "$t/launcher.reply"
line_is "CLEANUP $run EMULATOR=absent ADB=absent SERVERS=absent AVD=absent PORTS=closed" "$t/launcher.reply"
kept RUNDIR=kept
short_evidence
absent_path "$t/rsync.calls"
grep -Eq '^OUTCOME=CHECK_FAILED ' "$rundir/out/export/provenance.txt" || fail_case missing-completed-stage-export
grep -Eq "^EXPORT $run [0-9a-f]{64}$" "$rundir/home/.launch/stdout" || fail_case missing-private-export-record

driver_case interrupted
: >"$t/hold-emulator"
python3 - "$driver" "$t" "$remote_gate" "$commit" "$tree" <<'PY_INTERRUPT' || fail_case interrupt-exercise
from pathlib import Path
import os
import re
import shutil
import signal
import subprocess as sp
import sys
import time

driver, root, gate, commit, tree = sys.argv[1:]
root, gate = Path(root), Path(gate)
# With a foreground subprocess the driver can trap SIGINT; a noninteractive
# Bash async list would start it with SIGINT ignored.
signal.signal(signal.SIGINT, signal.default_int_handler)
env = dict(os.environ, HOME=os.environ['GATE_TEST_REMOTE'])
with (root / 'driver.log').open('wb') as log:
    owner = sp.Popen([driver, '--image', 'newest'], stdout=log, stderr=sp.STDOUT)
    try:
        for _ in range(300):
            if (root / 'emulator.ready').exists():
                break
            assert owner.poll() is None
            time.sleep(.1)
        else:
            raise AssertionError('no emulator start')
        run = (gate / '.state/lock.d/owner').read_text().strip()
        assert re.fullmatch(r'[0-9]{8}-[0-9]{6}-[0-9a-z]{4}', run)
        active = gate / 'runs' / run
        foreign = gate / 'runs/20001201-010203-beef'
        shutil.copytree(active / 'src/tools', foreign / 'src/tools')
        (foreign / '.wpisnik-run').write_text(f'{foreign.name}\n')
        server = active / 'servers/.wpisnik-servers'
        before = server.stat().st_ino
        out_before = (active / 'out').stat().st_ino
        for path in (active, foreign):
            result = sp.run(['bash', str(path / 'src/tools/emulator/run-device-gate.sh'), '--remote', path.name,
                             'newest', commit, tree], cwd=path / 'src', env=dict(env, HOME=str(path / 'home'), WPISNIK_GATE_ROOT=str(gate)),
                            stdout=sp.PIPE, stderr=sp.STDOUT, text=True, timeout=10)
            assert (result.returncode, result.stdout.strip()) == (2, 'HARNESS_ERROR remote-entry'), result
        assert (gate / '.state/lock.d/owner').read_text().strip() == run
        assert (active / '.wpisnik-run').read_text().strip() == run
        assert server.stat().st_ino == before and (active / 'out').stat().st_ino == out_before
        assert not (foreign / 'out').exists()
        owner.send_signal(signal.SIGINT)
        assert owner.wait(timeout=45) == 2
    finally:
        if owner.poll() is None:
            owner.terminate()
            owner.wait(timeout=45)
PY_INTERRUPT
driver_result 2 2
cleaned
provenance_is 'OUTCOME=HARNESS_ERROR interrupted'

# Cancellation after the remote stage begins its final cleanup is too late to
# change its accepted result. The host status and imported outcome must agree.
# The SSH child exits while Bash runs the interrupt trap, before wait returns.
# Real child statuses, including a signal-shaped status, must survive that trap.
# The sourced run_remote uses the local state and shell fakes below.
# shellcheck disable=SC2034,SC2154,SC2329
for remote_rc in 0 1 2 143; do
    (
        LOCAL_TMP=$(mktemp -d -- "$t/wait-exit.XXXXXX")
        CONTROL_OUT='' INTERRUPTED=no STAGE_SENT=no SOURCE=$commit TREE=$tree
        host_pid=$BASHPID
        wait() { : >"$LOCAL_TMP/waiting"; builtin wait "$@"; }
        rsh() {
            local deadline=$((SECONDS + 5))
            until [[ -f $LOCAL_TMP/waiting ]]; do
                (( SECONDS < deadline )) || return 99
                sleep .01
            done
            kill -TERM "$host_pid" || return 99
            IFS= read -r -t 5 request && [[ $request == STOP ]] || return 99
            return "$remote_rc"
        }
        # The child has a recorded exit by the time the interrupted wait resumes.
        trap 'driver_interrupt; wait_gone 5 alive "$child" || exit 99' TERM
        rc=0
        run_remote >"$LOCAL_TMP/host.log" || rc=$?
        [[ $rc == "$remote_rc" && $INTERRUPTED == yes ]]
    ) || fail_case "remote-exit-during-trap-$remote_rc"
done

driver_case late-interrupt
python3 - "$driver" "$t" <<'PY_LATE' || fail_case late-interrupt-verdict
from pathlib import Path
import signal
import subprocess
import sys
import time

driver, root = sys.argv[1], Path(sys.argv[2])
ready = root / 'teardown.ready'
with (root / 'driver.log').open('wb') as log:
    with subprocess.Popen([driver, '--image', 'newest'], stdout=log, stderr=subprocess.STDOUT) as proc:
        try:
            for _ in range(1200):
                if ready.exists():
                    break
                assert proc.poll() is None
                time.sleep(.1)
            else:
                raise AssertionError('no teardown barrier')
            proc.send_signal(signal.SIGINT)
            for _ in range(100):
                if b'Cancellation requested\n' in (root / 'driver.log').read_bytes():
                    break
                assert proc.poll() is None
                time.sleep(.05)
            else:
                raise AssertionError('no cancellation acknowledgement during teardown')
        finally:
            ready.unlink(missing_ok=True)
        assert proc.wait(timeout=45) == 0
PY_LATE
driver_result 0 0
cleaned
provenance_is OUTCOME=PASS

for fault in build install stale fail; do
    driver_case "$fault"
    case $fault in
        build) want=2 ;;
        install) : >"$dev/install-fail"; want=2 ;;
        stale)
            mkdir -p -- "$remote_gate/runs/$stale/avd/wpisnik-gate-$stale.avd"
            printf '%s\n' "$stale" >"$remote_gate/runs/$stale/.wpisnik-run"
            : >"$remote_gate/runs/$stale/avd/wpisnik-gate-$stale.ini"
            want=0 ;;
        fail) want=1 ;;
    esac
    driver_run "$want" --image newest
    cleaned
    case $fault in
        build)
            line_is '[wpisnik-emulator] HARNESS_ERROR build' "$t/driver.log"
            absent_path "$t/emulator.calls"
            absent_path "$t/emulator.ready"
            not_matching '^(-P|devices|-s)$' "$t/adb.calls"
            short_evidence
            provenance_is 'OUTCOME=HARNESS_ERROR build' SHA256_debug=- SHA256_release=- SHA256_probe=- \
                SHA256_app=- SHA256_mapping=- INSTALLED_debug=- INSTALLED_release=- INSTALLED_probe=- ;;
        install) provenance_is 'OUTCOME=HARNESS_ERROR install' ;;
        stale)
            line_is "STALE-RUN $stale" "$t/driver.log"
            line_is "$stale" "$remote_gate/runs/$stale/.wpisnik-run"
            [[ -d $remote_gate/runs/$stale/avd/wpisnik-gate-$stale.avd &&
                -f $remote_gate/runs/$stale/avd/wpisnik-gate-$stale.ini ]] || fail_case stale-avd-changed ;;
        fail) grep -q '^OUTCOME=CHECK_FAILED ' "$evidence/provenance.txt" || fail_case fail-provenance ;;
    esac
done

# Only the throwaway Git object for the stalled teardown has a short command
# deadline. Use a private index; leave the checked-out files and refs alone.
short_git=("${fixture_git[@]:0:${#fixture_git[@]}-3}" "GIT_INDEX_FILE=$t/short.index" "${fixture_git[@]: -3}")
"${short_git[@]}" read-tree "$commit"
short_driver=$(awk '{
    sub(/stage_command fixture-stop 240 /, "stage_command fixture-stop 1 ")
    sub(/cancel_deadline=\$\(\(SECONDS \+ 600\)\)/, "cancel_deadline=$((SECONDS + 2))")
    print
}' "$driver" |
    "${short_git[@]}" hash-object -w --stdin)
"${short_git[@]}" update-index --cacheinfo "100755,$short_driver,tools/emulator/run-device-gate.sh"
short_tree=$("${short_git[@]}" write-tree)
[[ $short_tree != "$tree" ]] || fail_case short-teardown-bound-not-installed
short_commit=$("${short_git[@]}" -c user.name=Gate -c user.email=gate@example.invalid commit-tree "$short_tree" -m 'Short synthetic teardown deadline')

for fault in stalled-stop interrupted-nix lost-emulator-proof stalled-stage; do
    driver_case "$fault"
    # Reach final teardown without waiting for the synthetic check phases.
    if [[ $fault == stalled-stop ]]; then : >"$dev/install-fail"; fi
    python3 - "$driver" "$t" "$remote_gate" "$fault" "$short_commit" <<'PY_STARTUP_WORKERS' || fail_case "$fault lifetime"
import ctypes
import os
from pathlib import Path
import signal
import subprocess as sp
import sys
import time

cmd, root, gate, fault, short_commit = sys.argv[1:]
root, gate = Path(root), Path(gate)
assert ctypes.CDLL(None).prctl(36, 1, 0, 0, 0) == 0  # Adopt any leaked test process.
signal.signal(signal.SIGINT, signal.default_int_handler)


def current(path):
    try:
        pid, start = path.read_text().split()
        fields = Path(f'/proc/{pid}/stat').read_text().rsplit(') ', 1)[1].split()
    except (FileNotFoundError, ValueError):
        return None
    if fields[19] == start:
        return int(pid)
    return None


def pin(path):
    pid = current(path)
    assert pid is not None, path
    fd = os.pidfd_open(pid)
    assert current(path) == pid, path
    return fd


args = [cmd, '--image', 'newest']
if fault in ('stalled-stop', 'stalled-stage'):
    args += ['--commit', short_commit]
if fault in ('lost-emulator-proof', 'stalled-stage'):
    (root / 'hold-emulator').touch()
with (root / 'driver.log').open('wb') as log:
    owner = sp.Popen(args, stdout=log, stderr=sp.STDOUT)
    stalled = None
    try:
        ready = root / {'stalled-stop': 'teardown.ready', 'interrupted-nix': 'nix.worker',
                        'lost-emulator-proof': 'emulator.ready', 'stalled-stage': 'emulator.ready'}[fault]
        for _ in range(1200):
            if ready.is_file() and (fault != 'interrupted-nix' or ready.read_text().endswith('\n')):
                break
            assert owner.poll() is None
            time.sleep(.05)
        else:
            raise AssertionError(f'no {ready.name} barrier')
        run = (gate / '.state/lock.d/owner').read_text().strip()
        out = gate / 'runs' / run / 'out'
        if fault == 'stalled-stop':
            prefix = out / '.scopes/fixture-stop'
            stalled = pin(prefix.with_suffix('.owner'))
            # Keep the actual supervisor live, and unable to reap or issue
            # its witness, even after its command/TERM/KILL deadline passes.
            signal.pidfd_send_signal(stalled, signal.SIGSTOP)
            assert owner.wait(timeout=46) == 3
            pid = current(prefix.with_suffix('.owner'))
            assert pid is not None
            assert Path(f'/proc/{pid}/stat').read_text().rsplit(') ', 1)[1].split()[0] in ('T', 't')
            assert not prefix.with_suffix('.reaped').exists()
        elif fault == 'stalled-stage':
            launch = out.parent / 'home/.launch'
            assert os.readlink(launch / 'handoff') == 'stage'
            # The fake nix execs the real stage in its original process.
            stalled = pin(launch / 'nix.child')
            signal.pidfd_send_signal(stalled, signal.SIGSTOP)
            owner.send_signal(signal.SIGINT)
            assert owner.wait(timeout=12) == 3
            assert not (launch / 'nix.reaped').exists()
            assert (launch / 'cancel').exists()
        elif fault == 'interrupted-nix':
            assert not out.exists()
            owner.send_signal(signal.SIGINT)
            assert owner.wait(timeout=18) == 2
            assert current(ready) is None, 'detached realization worker was not reaped'
            assert not (root / 'nix-stage.txt').exists()
        else:
            (out / '.scopes/emulator.reaped').mkdir()
            owner.send_signal(signal.SIGINT)
            assert owner.wait(timeout=40) == 3
        assert not (out / 'export').exists()
    finally:
        if stalled is not None:
            try:
                signal.pidfd_send_signal(stalled, signal.SIGCONT)
            except ProcessLookupError:
                pass
            finally:
                os.close(stalled)
        # Unblock the red driver and reap only identities created by this test.
        (root / 'nix-release').touch()
        (root / 'hold-emulator').unlink(missing_ok=True)
        for path in root.glob('*.worker'):
            if current(path) is not None:
                with os.fdopen(pin(path), 'rb') as fd:
                    signal.pidfd_send_signal(fd.fileno(), signal.SIGKILL)
        if owner.poll() is None:
            owner.wait(timeout=45)
        deadline = time.monotonic() + 15
        while True:
            try:
                if os.waitpid(-1, os.WNOHANG)[0] == 0:
                    assert time.monotonic() < deadline, 'unreaped test process'
                    time.sleep(.05)
            except ChildProcessError:
                break
PY_STARTUP_WORKERS
    case $fault in
        interrupted-nix)
            driver_result 2 2
            cleaned
            short_evidence
            provenance_is 'OUTCOME=HARNESS_ERROR interrupted' DIRTY=clean
            absent_path "$t/gradlew.calls"
            absent_path "$t/emulator.calls" ;;
        lost-emulator-proof)
            driver_result 3 3
            kept EMULATOR=present
            absent_path "$t/emulator.ready"
            short_evidence ;;
        stalled-stage)
            driver_result 3 3
            line_is 'RUNDIR=kept' "$t/driver.log"
            line_is 'LOCK=held' "$t/driver.log"
            line_is '[wpisnik-emulator] HARNESS_ERROR workers' "$t/driver.log"
            short_evidence ;;
        stalled-stop)
            driver_result 3 3
            kept SERVERS=present
            line_is '[wpisnik-emulator] HARNESS_ERROR workers' "$t/driver.log"
            short_evidence ;;
    esac
done

for fault in interrupted-build interrupted-fixture interrupted-phase lost-worker-proof; do
    driver_case "$fault"
    python3 - "$driver" "$t" "$remote_gate" "$fault" <<'PY_WORKERS' || fail_case "$fault detached worker survived or service bypassed stop"
import ctypes
import os
from pathlib import Path
import signal
import subprocess
import sys
import time

cmd, root, gate, fault = sys.argv[1:]
root, gate = Path(root), Path(gate)
name = 'build' if fault == 'lost-worker-proof' else fault.removeprefix('interrupted-')
# Adopt a regressing driver's leaked fake workers so that the test can reap them.
assert ctypes.CDLL(None).prctl(36, 1, 0, 0, 0) == 0
signal.signal(signal.SIGINT, signal.default_int_handler)

def current(path):
    pid, start = path.read_text().split()
    try:
        fields = Path(f'/proc/{pid}/stat').read_text().rsplit(') ', 1)[1].split()
    except FileNotFoundError:
        return None
    if fields[19] == start:
        return int(pid)
    return None

with (root / 'driver.log').open('wb') as log:
    owner = subprocess.Popen([cmd, '--image', 'newest'], stdout=log, stderr=subprocess.STDOUT)
    try:
        ready = [root / f'{name}.worker']
        if name == 'fixture':
            ready += [root / 'service.worker']
        for _ in range(300):
            if all(p.is_file() and p.read_text().endswith('\n') for p in ready):
                break
            assert owner.poll() is None
            time.sleep(.1)
        else:
            raise AssertionError('fake worker never started')
        if fault == 'lost-worker-proof':
            run = (gate / '.state/lock.d/owner').read_text().strip()
            (gate / 'runs' / run / 'out/.scopes/build.reaped').mkdir()
        owner.send_signal(signal.SIGINT)
        assert owner.wait(timeout=45) == (3 if fault == 'lost-worker-proof' else 2)
        assert all(current(p) is None for p in ready), 'driver returned without reaping a detached worker'
        if name == 'fixture':
            assert (root / 'service.stopped').is_file(), 'persistent service did not reach fixture stop alive'
    finally:
        if owner.poll() is None:
            owner.terminate()
            owner.wait(timeout=45)
        for path in root.glob('*.worker'):
            if (pid := current(path)) is not None:
                fd = os.pidfd_open(pid)
                try:
                    if current(path) == pid:
                        signal.pidfd_send_signal(fd, signal.SIGKILL)
                finally:
                    os.close(fd)
        while True:
            try:
                os.waitpid(-1, 0)
            except ChildProcessError:
                break
PY_WORKERS
    if [[ $fault == lost-worker-proof ]]; then
        driver_result 3 3
        line_is '[wpisnik-emulator] HARNESS_ERROR workers' "$t/driver.log"
        line_is RUNDIR=kept "$t/driver.log"
        line_is LOCK=held "$t/driver.log"
        line_is "$run" "$remote_gate/.state/lock.d/owner"
        short_evidence
        absent_path "$rundir/out/export"
    else
        driver_result 2 2
        cleaned
        provenance_is 'OUTCOME=HARNESS_ERROR interrupted'
    fi
done
python3 - "$repo/tools/emulator/gate-process.py" <<'PY_STALE' || fail_case stale-owned-signal
from pathlib import Path
import subprocess as sp
import sys

# A live, benign process with an intentionally stale start-time record. The
# same production signal primitive reaches it only with its current identity.
with sp.Popen(['sleep', '120']) as victim:
    try:
        start = Path(f'/proc/{victim.pid}/stat').read_text().rsplit(') ', 1)[1].split()[19]
        cmd = [sys.executable, '-IB', sys.argv[1], 'term', str(victim.pid)]
        assert sp.run([*cmd, str(int(start) + 1)], timeout=5).returncode == 1
        assert victim.poll() is None
        assert sp.run([*cmd, start], timeout=5).returncode == 0
        assert victim.wait(timeout=5) == -15
    finally:
        if victim.poll() is None:
            victim.terminate()
PY_STALE
for fault in foreign-avd foreign-guest adb-replaced; do
    driver_case "$fault"
    driver_run 2 --image newest
    cleaned
    provenance_is 'OUTCOME=HARNESS_ERROR adb'
    not_matching '^(install|setprop log.tag.adbd S|-G)$' "$t/adb.calls"
    absent_path "$t/adb-replacement-bound"
    if [[ $fault == adb-replaced ]]; then [[ -f $t/adb-lost ]] || fail_case adb-did-not-exit; fi
done

driver_case foreign-listener
python3 - "$driver" "$t" "$remote_gate" <<'PY_FOREIGN' || fail_case foreign-listener-ownership
from pathlib import Path
import socket
import subprocess as sp
import sys
import time

cmd, root, gate = sys.argv[1:]
root, gate = Path(root), Path(gate)
with (root / 'driver.log').open('wb') as log:
    owner = sp.Popen([cmd, '--image', 'newest'], stdout=log, stderr=sp.STDOUT)
    try:
        for _ in range(300):
            if (root / 'foreign-launch').exists():
                break
            assert owner.poll() is None
            time.sleep(.1)
        else:
            raise AssertionError('no fake emulator launch')
        run = (gate / '.state/lock.d/owner').read_text().strip()
        lease = gate / 'runs' / run / 'out/.scopes/adb.lease'
        if lease.is_file():
            # Even a same-UID program that knows the abstract socket name is
            # outside the stage's process tree and must not receive the fd.
            with socket.socket(socket.AF_UNIX) as control:
                control.settimeout(4)
                control.connect('\0' + lease.read_text().split()[2])
                assert control.recv(1) == b''
        with sp.Popen([sys.executable, root / 'worker.py', 'emulator-sockets']) as foreign:
            try:
                assert owner.wait(timeout=45) == 3
                assert foreign.poll() is None, 'driver signalled a foreign listener owner'
                assert 'setprop log.tag.adbd S' not in (root / 'adb.calls').read_text()
                assert '\ninstall\n' not in (root / 'adb.calls').read_text()
            finally:
                if foreign.poll() is None:
                    foreign.terminate()
    finally:
        if owner.poll() is None:
            owner.terminate()
            owner.wait(timeout=45)
PY_FOREIGN
driver_result 3 3
kept PORTS=open
provenance_is 'OUTCOME=HARNESS_ERROR adb'
finish_check

check=21
driver_case bad-commit
"${fixture_git[@]}" -c user.name=Gate -c user.email=gate@example.invalid tag -am 'Synthetic tag' v0 "$commit"
tag=$("${fixture_git[@]}" rev-parse v0)
driver_run 2 --image newest --commit
line_is 'refused: --commit needs a full commit id' "$t/driver.log"
no_contact
driver_run 2 --image newest --commit "$commit" --commit "$commit"
line_is 'refused: --commit needs a full commit id' "$t/driver.log"
no_contact
for revision in "${commit:0:7}" HEAD "${commit^^}" "$tree" "$tag" "$(printf '%040d' 0)"; do
    driver_run 2 --image newest --commit "$revision"
    line_is 'refused: --commit needs a full commit id' "$t/driver.log"
    no_contact
done
finish_check

check=22
# Give each selected commit its own fixture tree; return to C before any run.
original_branch=$("${fixture_git[@]}" symbolic-ref --short HEAD)
fixture_commit() { "${fixture_git[@]}" -c user.name=Gate -c user.email=gate@example.invalid commit -qm "$1"; }
"${fixture_git[@]}" switch -qc fixture-ignored "$commit"
printf 'ignored.txt\n' >"$repo/.gitignore"
: >"$repo/ignored.txt"
"${fixture_git[@]}" add .gitignore
"${fixture_git[@]}" add -f ignored.txt
fixture_commit 'Tracked ignored file'
d=$("${fixture_git[@]}" rev-parse HEAD)
"${fixture_git[@]}" switch -qc fixture-export-ignore "$commit"
printf 'README.md export-ignore\n' >"$repo/.gitattributes"
"${fixture_git[@]}" add .gitattributes
fixture_commit 'Export ignored file'
e=$("${fixture_git[@]}" rev-parse HEAD)
"${fixture_git[@]}" switch -qc fixture-replace "$commit"
printf 'replacement README\n' >"$repo/README.md"
"${fixture_git[@]}" add README.md
fixture_commit 'Replacement tree'
f=$("${fixture_git[@]}" rev-parse HEAD)
"${fixture_git[@]}" switch -q "$original_branch"
readme_sha=$("${fixture_git[@]}" show "$commit:README.md" | sha256sum)

source_is_c() {
    cleaned
    provenance_is "SOURCE=$commit" "TREE=$tree" DIRTY=clean
    line_is "${readme_sha%% *}  ./README.md" "$t/gradle-src.txt"
}

driver_case dirty-explicit
printf 'modified in checkout\n' >"$repo/README.md"
printf 'untracked in checkout\n' >"$repo/extra.txt"
driver_run 0 --image newest --commit "$commit"
source_is_c
not_matching '^\./extra\.txt$' "$t/gradle-files.txt"
line_is 'modified in checkout' "$repo/README.md"
line_is 'untracked in checkout' "$repo/extra.txt"
"${fixture_git[@]}" restore -- README.md
rm -f -- "$repo/extra.txt"

for revision in "$d" "$e"; do
    driver_case tree-mismatch
    driver_run 2 --image newest --commit "$revision"
    if written=$(grep -E '^HARNESS_ERROR source-tree [0-9a-f]{40}$' "$t/driver.log"); then
        provenance_is "OUTCOME=$written" "SOURCE=$revision" "TREE=$("${fixture_git[@]}" rev-parse "$revision^{tree}")" DIRTY=-
    else fail_case source-tree-diagnostic; fi
    cleaned
    short_evidence
    absent_path "$t/gradlew.calls"
    absent_path "$t/nix-stage.txt"
done

driver_case replacement
"${fixture_git[@]}" replace "$commit" "$f"
driver_run 0 --image newest --commit "$commit"
source_is_c
"${fixture_git[@]}" replace -d "$commit" >/dev/null

driver_case selector
GIT_DIR=$other/.git GIT_WORK_TREE=$other driver_run 0 --image newest
source_is_c
finish_check
