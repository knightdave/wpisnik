# shellcheck shell=bash
if ! declare -F gate_selftest_ready >/dev/null || ! gate_selftest_ready; then
    printf '%s\n' 'Use run-device-gate-selftest.sh to run the gate tests.' >&2
    if (return 0 2>/dev/null); then return 2; fi
    exit 2
fi

check=33
# Full synthetic driver runs of the write-send scenario on the fake device.
# Groups 28, 29 and 32 (sourced before this one) provide the signing fakes,
# scenario_tasks and write_send_log.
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
    local variant=${1:-good} n=0 phase
    touch "$dev/scenario-fixture"
    printf '%s\n' 'key read send queued delivered' >"$dev/scenario-phases"
    printf '%s\n' "${2:-good}" >"$dev/site-variant"
    for phase in key read send queued delivered; do
        n=$((n + 1))
        write_send_log "$phase" synthetic-nonce | sed "s/^12-03 14:15:16/01-01 00:20:$((n - 1))1/" >"$dev/$phase.log"
        printf '%s\n' 'OK (1 test)' 'INSTRUMENTATION_CODE: -1' >"$dev/$phase.instrument"
    done
    case $variant in
        capture-fail) touch "$dev/frame-capture-fail" ;;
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
        no-done-queued) sed -i '/WPISNIK-DONE 3\/3/d' newest-scenario-queued.txt ;;
    esac
    sha256sum -- ./*.txt ./*.log ./*.png | sed 's@  \./@  @' >SHA256SUMS
    bundle_ok "$copy" newest "$commit" "$write_send_driver_steps" "$write_send_driver_labels"
)
for fault in empty-frame not-png no-frame no-done-queued; do
    expect_result "write-send-bundle-$fault" 1 'BUNDLE BAD 5: '* mutate_write_send_bundle "$fault"
done

# A frame that cannot be captured, read back or decoded is a harness error of
# the frame step: the later steps do not run, airplane mode is not touched and
# nothing stays on the device.
for fault in capture-fail read-fail not-png; do
    case $fault in
        capture-fail) result='frame HARNESS_ERROR frame capture' ;;
        read-fail) result='frame HARNESS_ERROR frame read 2' ;;
        not-png) result='frame HARNESS_ERROR frame decode 4' ;;
    esac
    driver_case "write-send-$fault"
    write_send_device "$fault"
    run_write_send 2
    printf 'newest-scenario-%s PASS\n' install compile | cat - <(printf 'newest-scenario-%s\n' "$result") |
        cmp -s -- - "$evidence/summary.txt" || fail_case "$fault summary: $(cat -- "$evidence/summary.txt" 2>&1)"
    provenance_is "OUTCOME=HARNESS_ERROR ${result#frame HARNESS_ERROR }"
    not_matching 'SetupAndReadScenario#key ' "$t/adb.calls"
    not_matching 'airplane-mode' "$t/adb.calls"
    no_frames_left "$fault"
done

# Precedence: an early check failure, then a harness error. The run reports the harness error.
driver_case write-send-precedence
write_send_device late-harness wrong-body
run_write_send 2
line_is 'newest-scenario-send CHECK_FAILED server-post' "$evidence/summary.txt"
line_is 'newest-scenario-delivered HARNESS_ERROR reverse' "$evidence/summary.txt"
provenance_is 'OUTCOME=HARNESS_ERROR reverse'
finish_check
