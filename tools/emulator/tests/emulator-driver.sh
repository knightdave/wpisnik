# shellcheck shell=bash
if ! declare -F gate_selftest_ready >/dev/null || ! gate_selftest_ready; then
    printf '%s\n' 'Use run-device-gate-selftest.sh to run the gate tests.' >&2
    if (return 0 2>/dev/null); then return 2; fi
    exit 2
fi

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
                             'newest', commit, tree, 'gate'], cwd=path / 'src', env=dict(env, HOME=str(path / 'home'), WPISNIK_GATE_ROOT=str(gate)),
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
            short_evidence gradle.log
            line_is 'synthetic build failure' "$evidence/gradle.log"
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
