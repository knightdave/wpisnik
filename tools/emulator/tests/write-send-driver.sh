# shellcheck shell=bash
if ! declare -F gate_selftest_ready >/dev/null || ! gate_selftest_ready; then
    printf '%s\n' 'Use run-device-gate-selftest.sh to run the gate tests.' >&2
    if (return 0 2>/dev/null); then return 2; fi
    exit 2
fi

check=33
# The write-send scenario in the driver: three full synthetic driver runs on
# the fake device, and the frame step's faults run directly through the steps.
# Group 28 (sourced before this one) provides the signing fakes and
# scenario_tasks; write-send-fixture.sh the fake instrumentation.
write_send_driver_steps='scenario-install scenario-compile scenario-frame scenario-key scenario-read scenario-send scenario-queued scenario-delivered'
write_send_driver_labels='app devicetest instr'

(
    scenario_write_send
    [[ $GRADLE_TASKS == "$scenario_tasks" && $PREPARE == setup_read_prepare && $STEPS == write_send_steps ]] &&
        [[ ${ARTIFACTS[*]} == 'app=app-scenario.apk devicetest=devicetest-debug.apk instr=devicetest-debug-androidTest.apk' ]] &&
        [[ ${INSTALLS[*]} == 'app=pl.rycerz.wpisnik devicetest=pl.rycerz.wpisnik.devicetest instr=pl.rycerz.wpisnik.devicetest.test' ]] &&
        [[ ${EVIDENCE[*]} == '*-scenario-*.txt *-scenario-frame-*.png' ]]
) || fail_case write-send-interface

refusal='refused: --scenario needs gate, setup-read or write-send and may appear once'
driver_case write-send-invalid
driver_run 2 --image newest --scenario write-send --scenario gate
no_contact
line_is "$refusal" "$t/driver.log"
driver_run 2 --image newest --scenario write-sent
no_contact
line_is "$refusal" "$t/driver.log"
driver_run 2 --image newest --frames
no_contact
line_is 'refused: expected --image min|newest [--scenario gate|setup-read|write-send] [--commit <sha>]' "$t/driver.log"

# The fake device for one run: the five instrumented phases and the fixture's
# phase-driven site. A variant names a site variant or a device fault.
write_send_device() {
    local variant=${1:-good}
    write_send_phase_files
    printf '%s\n' "${2:-good}" >"$dev/site-variant"
    case $variant in
        capture-fail) touch "$dev/frame-capture-fail" ;;
        launch-refused) touch "$dev/frame-launch-refused" ;;
        read-fail) printf '2\n' >"$dev/frame-read-fail" ;;
        not-png) printf '4\n' >"$dev/frame-not-png" ;;
        late-harness) touch "$dev/reverse-stays" ;;
    esac
}

run_write_send() {
    local cwd=$PWD
    cd -- "$repo" || return 1
    PATH=$t/timeout-bin:$PATH driver_run "$1" --image newest --scenario write-send --commit "$commit"
    cd -- "$cwd" || return 1
    cleaned
}

# Nothing of the frames stays on the fake device.
no_frames_left() {
    local left
    left=$(find "$dev" -maxdepth 1 -name 'frame-*.png' -print) || left='find failed'
    [[ -z $left ]] || fail_case "$1 left frames on the device: $left"
}

good_evidence='' good_run=missing
driver_case write-send-good
write_send_device good
run_write_send 0
if [[ ! -s $evidence/summary.txt ]]; then
    cat -- "$t/driver.log"
    fail_case write-send-evidence-unavailable
else
    for step in $write_send_driver_steps; do printf 'newest-%s PASS\n' "$step"; done | cmp -s -- - "$evidence/summary.txt" ||
        fail_case "write-send summary: $(<"$evidence/summary.txt")"
    provenance_is OUTCOME=PASS "SOURCE=$commit" "TREE=$tree"
    line_is "umask 077; cd ~/$REMOTE_DIR/runs/$run/src && exec bash tools/emulator/run-device-gate.sh --launch $run newest $commit $tree write-send" \
        "$t/ssh.calls"
    printf '%s\n' "$rundir/src" develop .#emulator --command bash tools/emulator/run-device-gate.sh \
        --remote "$run" newest "$commit" "$tree" write-send | cmp -s -- - "$t/nix-stage.txt" ||
        fail_case write-send-remote-arguments
    for n in 1 2 3 4 5 6; do
        printf '\x89PNG\r\n\x1a\nsynthetic frame %s' "$n" | cmp -s -- - "$evidence/newest-scenario-frame-$n.png" ||
            fail_case "frame $n not exported as captured"
    done
    no_frames_left good
    python3 - "$t" <<'PY_FRAME' || fail_case write-send-frame-sequence
from pathlib import Path
import sys
root = Path(sys.argv[1])
calls = [c.splitlines() for c in (root / 'adb.calls').read_text().split('\n---\n') if c]
prefix = ['-H', '127.0.0.1', '-P', '5037', '-t', '73']
device = [c[6:] for c in calls if c[:6] == prefix]
app = 'pl.rycerz.wpisnik'
burst = 'am start -n pl.rycerz.wpisnik/.MainActivity && ' + ' && '.join(
    f'screencap -p /data/local/tmp/wpisnik-frame-{n}.png' for n in range(1, 7))
def at(call):
    found = [i for i, c in enumerate(device) if c == call]
    assert len(found) == 1, (call, found)
    return found[0]
compile_call = at(['shell', f'cmd package compile -m speed -f {app}'])
night = at(['shell', 'cmd uimode night no'])
start = at(['shell', burst])
key = [i for i, c in enumerate(device) if c[0] == 'shell' and '.SetupAndReadScenario#key ' in c[1]]
assert len(key) == 1 and compile_call < night < start < key[0], (compile_call, night, start, key)
# Night mode off, a verified stop, then the burst; each file read back and removed in order.
assert device[night + 1:start] == [['shell', 'input keyevent KEYCODE_WAKEUP && wm dismiss-keyguard'],
                                   ['shell', f'am force-stop {app}']], device[night + 1:start]
reads = []
for n in range(1, 7):
    reads += [['shell', f'base64 -w0 /data/local/tmp/wpisnik-frame-{n}.png'],
              ['shell', f'rm -f /data/local/tmp/wpisnik-frame-{n}.png']]
assert device[start + 1:start + 13] == reads, device[start + 1:start + 13]
assert device[start + 13] == ['shell', f'am force-stop {app}'], device[start + 13]
PY_FRAME
    expect_result write-send-bundle 0 "BUNDLE OK $run" \
        bundle_ok "$evidence" newest "$commit" "$write_send_driver_steps" "$write_send_driver_labels"
    good_evidence=$evidence good_run=$run
fi

# The bundle refuses frames that are missing, empty or not PNG files.
mutate_write_send_bundle() (
    local mutation=$1 copy=$t/write-send-bundle-$1/$good_run
    mkdir -- "${copy%/*}"
    cp -a -- "$good_evidence" "$copy"
    cd -- "$copy" || return 1
    case $mutation in
        empty-frame) : >newest-scenario-frame-3.png ;;
        not-png) printf 'GIF89a synthetic\n' >newest-scenario-frame-5.png ;;
        no-frame) rm -f -- newest-scenario-frame-6.png ;;
    esac
    sha256sum -- ./*.txt ./*.log ./*.png | sed 's@  \./@  @' >SHA256SUMS
    bundle_ok "$copy" newest "$commit" "$write_send_driver_steps" "$write_send_driver_labels"
)
for fault in empty-frame not-png no-frame; do
    expect_result "write-send-bundle-$fault" 1 'BUNDLE BAD 5: '* mutate_write_send_bundle "$fault"
done

# A read-back that fails in the middle of the burst, end to end: a harness
# error of the frame step, no later step, airplane mode untouched and no
# capture left on the device.
driver_case write-send-read-fail
write_send_device read-fail
run_write_send 2
printf 'newest-scenario-%s\n' 'install PASS' 'compile PASS' 'frame HARNESS_ERROR frame read 2' |
    cmp -s -- - "$evidence/summary.txt" || fail_case "read-fail summary: $(cat -- "$evidence/summary.txt" 2>&1)"
provenance_is 'OUTCOME=HARNESS_ERROR frame read 2'
not_matching 'SetupAndReadScenario#key ' "$t/adb.calls"
not_matching 'airplane-mode' "$t/adb.calls"
no_frames_left read-fail

# The other frame faults run the real steps and reducer directly on the fake
# device. An interrupt stops the step at its second read-back with five
# captures still on the device.
frame_case() (
    local variant=$1 base=$t/frame/$1 artifact
    unset GATE_TEST_REMOTE GATE_TEST_PIXEL
    OUT=$base/out S=$base/servers APKS=$base/apks RUN_ID=20261207-090000-b2c3
    IMAGE=newest WANT_SDK=37 SERIAL=fake-serial HOSTADDR=10.0.2.2
    fresh_device
    mkdir -p -- "$APKS" "$base/home"
    scenario_write_send
    for artifact in "${ARTIFACTS[@]}"; do printf 'synthetic %s\n' "${artifact#*=}" >"$APKS/${artifact#*=}"; done
    write_send_device "$variant"
    "$repo/tools/emulator/git-servers.sh" start "$S" 18700 18701 >/dev/null || return 99
    export HOME=$base/home
    if [[ $variant == interrupted ]]; then
        frame_pids=$base/step.pids frame_hit=$base/interrupted
        # Each step runs in a child of the scenario's subshell: note both.
        eval "_write_send_real_step() $(declare -f _write_send_step | tail -n +2)"
        _write_send_step() {
            local -a stat
            read -r -a stat <"/proc/$BASHPID/stat" && printf '%s %s\n' "$BASHPID" "${stat[3]}" >"$frame_pids" || return 99
            _write_send_real_step "$@"
        }
        # TERM to the step and the scenario, as a stopped run's process group gets it.
        bounded() {
            local seconds step runner
            if [[ $* == *'base64 -w0 /data/local/tmp/wpisnik-frame-2.png'* && ! -e $frame_hit ]]; then
                touch "$frame_hit" && read -r step runner <"$frame_pids" && kill -TERM "$step" "$runner"
                exit 143
            fi
            seconds=$1
            shift
            timeout -k 5 "$seconds" "$@"
        }
    fi
    write_send_steps 2>"$base/steps.err"
)

# After a frame fault: nothing on the device, nothing in scratch, and in the
# output only complete pictures, each the capture it names.
frame_clean() {
    local base=$t/frame/$1 file n left
    no_frames_left "$1"
    left=$( { find "$base/home/tmp" -mindepth 1 -maxdepth 1 -name 'wpisnik-*' -print &&
        find "$base/out" -mindepth 1 -maxdepth 1 -name '*frame*' ! -name 'newest-scenario-frame-[1-6].png' -print; } 2>&1) ||
        left="find failed: $left"
    [[ -z $left ]] || fail_case "$1 left scratch files: $left"
    for file in "$base/out"/newest-scenario-frame-*.png; do
        [[ -e $file ]] || continue
        n=${file##*-frame-}
        n=${n%.png}
        printf '\x89PNG\r\n\x1a\nsynthetic frame %s' "$n" | cmp -s -- - "$file" || fail_case "$1 published a partial frame $n"
    done
}

for fault in capture-fail not-png launch-refused interrupted; do
    status=2
    case $fault in
        capture-fail) last='frame HARNESS_ERROR frame capture' ;;
        not-png) last='frame HARNESS_ERROR frame decode 4' ;;
        launch-refused) last='frame HARNESS_ERROR frame launch' ;;
        interrupted) status=143 last='' ;;
    esac
    expect_result "frame-$fault" "$status" '' frame_case "$fault"
    { printf 'newest-scenario-%s PASS\n' install compile; [[ -z $last ]] || printf 'newest-scenario-%s\n' "$last"; } |
        cmp -s -- - "$t/frame/$fault/out/summary.txt" ||
        fail_case "frame-$fault summary: $(cat -- "$t/frame/$fault/out/summary.txt" 2>&1)"
    not_matching 'SetupAndReadScenario#key ' "$t/adb.calls"
    not_matching 'airplane-mode' "$t/adb.calls"
    frame_clean "$fault"
done
# The interrupt really left captures for the exit hook: four were not yet read.
grep -c 'base64 -w0 /data/local/tmp/wpisnik-frame-' "$t/adb.calls" | grep -qx 1 ||
    fail_case 'frame-interrupted read more than the first capture'
line_is "rm -f $(printf '/data/local/tmp/wpisnik-frame-%s.png ' 1 2 3 4 5 6 | sed 's/ $//')" "$t/adb.calls"

# Precedence: an early check failure, then a harness error. The run reports the harness error.
driver_case write-send-precedence
write_send_device late-harness wrong-body
run_write_send 2
line_is 'newest-scenario-send CHECK_FAILED server-post' "$evidence/summary.txt"
line_is 'newest-scenario-delivered HARNESS_ERROR reverse' "$evidence/summary.txt"
provenance_is 'OUTCOME=HARNESS_ERROR reverse'
finish_check
