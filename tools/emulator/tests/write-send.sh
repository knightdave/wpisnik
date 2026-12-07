# shellcheck shell=bash
if ! declare -F gate_selftest_ready >/dev/null || ! gate_selftest_ready; then
    printf '%s\n' 'Use run-device-gate-selftest.sh to run the gate tests.' >&2
    if (return 0 2>/dev/null); then return 2; fi
    exit 2
fi

check=32
# Run the real write and send steps against the fake device and the fixture's
# phase-driven site.git. Only the synthetic app's pushes are scripted.
write_send_run=20261207-080000-a1b2
write_send_phases='key read send queued delivered'
write_send_steps_list='scenario-install scenario-compile scenario-key scenario-read scenario-send scenario-queued scenario-delivered'

write_send_log() {
    local phase=$1 phase_nonce=$2 variant=${3:-good} i
    local -a phase_names
    case $phase in
        key) phase_names=(add-site-shown key-card trust-dialog key-not-known) ;;
        read) phase_names=(no-second-dialog folders preview home-list search home-after-restart) ;;
        send) phase_names=(composer-open author-asked queued-with-undo sent-row) ;;
        queued) phase_names=(composer-offline waiting-snackbar waiting-chip) ;;
        delivered) phase_names=(sent-after-reconnect both-rows) ;;
    esac
    record 'process starting' AndroidRuntime 4300
    start "scenario-$phase" 4242 "$phase_nonce"
    if [[ $phase == key || $variant == extra-key ]]; then record "$key_record"; fi
    for i in "${!phase_names[@]}"; do record "WPISNIK-CHECK $((i + 1)) PASS ${phase_names[i]}: synthetic"; done
    record "WPISNIK-DONE ${#phase_names[@]}/${#phase_names[@]}"
}

# Variables that would redirect or reconfigure a Git command that inherits them.
write_send_hostile_git() {
    mkdir -p -- "$1/home"
    printf '[core\n' >"$1/home/.gitconfig"
    printf '[core\n' >"$1/system-gitconfig"
    export HOME=$1/home GIT_DIR=$1/nowhere GIT_OBJECT_DIRECTORY=$1/nowhere GIT_CONFIG_SYSTEM=$1/system-gitconfig
}

write_send_case() (
    local variant=$1 base=$t/write-send/$1 n=0 phase artifact
    unset GATE_TEST_REMOTE GATE_TEST_PIXEL
    OUT=$base/out S=$base/servers APKS=$base/apks RUN_ID=$write_send_run
    IMAGE=newest WANT_SDK=37 SERIAL=fake-serial HOSTADDR=10.0.2.2
    fresh_device
    mkdir -p -- "$APKS"
    scenario_setup_read
    for artifact in "${ARTIFACTS[@]}"; do printf 'synthetic %s\n' "${artifact#*=}" >"$APKS/${artifact#*=}"; done
    touch "$dev/scenario-fixture"
    printf '%s\n' "$write_send_phases" >"$dev/scenario-phases"
    printf '%s\n' "$variant" >"$dev/site-variant"
    case $variant in
        good) printf '1\n' >"$dev/network-settle" ;;
        network-kept) touch "$dev/network-kept" ;;
    esac
    for phase in $write_send_phases; do
        n=$((n + 1))
        write_send_log "$phase" synthetic-nonce | sed "s/^12-03 14:15:16/01-01 00:20:$((n - 1))1/" >"$dev/$phase.log"
        printf '%s\n' 'OK (1 test)' 'INSTRUMENTATION_CODE: -1' >"$dev/$phase.instrument"
    done
    "$repo/tools/emulator/git-servers.sh" start "$S" 18700 18701 >/dev/null || return 99
    write_send_hostile_git "$base"
    # Record every Git command on the server and keep the real bound. The
    # steps' own locals are dynamically scoped, so use a name they never declare.
    write_send_git_calls=$base/git.calls
    bounded() {
        if [[ $2 == env && $3 == -i ]]; then printf '%s\n' "$@" '---' >>"$write_send_git_calls"; fi
        local seconds=$1
        shift
        timeout -k 5 "$seconds" "$@"
    }
    if [[ $variant == network-kept ]]; then _write_send_network_limit() { printf '2\n'; }; fi
    # Diagnostics, such as Git's on a broken repository, stay with the case.
    write_send_steps 2>"$base/steps.err"
)

# What the fixture's own Git sees, outside the steps under test.
write_send_server() {
    env -i PATH="$PATH" HOME="$t/write-send/$1/servers/site-home" LC_ALL=C GIT_CONFIG_NOSYSTEM=1 \
        GIT_CONFIG_GLOBAL=/dev/null GIT_NO_REPLACE_OBJECTS=1 \
        git --git-dir="$t/write-send/$1/servers/srv/site.git" "${@:2}"
}

write_send_summary() { cat -- "$t/write-send/$1/out/summary.txt" 2>/dev/null || :; }

expect_result write-send-good 0 '' write_send_case good
for step in $write_send_steps_list; do printf 'newest-%s PASS\n' "$step"; done |
    cmp -s -- - "$t/write-send/good/out/summary.txt" || fail_case "good summary: $(write_send_summary good)"
# The good case's device calls stay until the next case starts.
python3 - "$t" "$write_send_run" <<'PY_WRITE_SEND' || fail_case write-send-call-sequence
from pathlib import Path
import sys
root = Path(sys.argv[1])
run = sys.argv[2]
base = root / 'write-send/good'
def calls(path):
    return [chunk.splitlines() for chunk in path.read_text().split('\n---\n') if chunk]
device = [c[2:] for c in calls(root / 'adb.calls') if c[:2] == ['-s', 'fake-serial']]
app = 'pl.rycerz.wpisnik'
def at(call):
    found = [i for i, c in enumerate(device) if c == call]
    assert len(found) == 1, (call, found)
    return found[0]
def instrument(phase):
    found = [i for i, c in enumerate(device) if c[0] == 'shell' and
             f'.WriteAndSendScenario#{phase} -e nonce {run}-scenario-{phase} ' in c[1]]
    assert len(found) == 1, (phase, found)
    return found[0]
send, queued, delivered = instrument('send'), instrument('queued'), instrument('delivered')
read = [i for i, c in enumerate(device) if c[0] == 'shell' and '.SetupAndReadScenario#read ' in c[1]]
assert len(read) == 1 and read[0] < send, read
enable = at(['shell', 'cmd connectivity airplane-mode enable'])
disable = at(['shell', 'cmd connectivity airplane-mode disable'])
assert send < enable < queued < disable < delivered, (send, enable, queued, disable, delivered)
polls = [i for i, c in enumerate(device) if c == ['shell', 'dumpsys connectivity']]
# The network settles one read late, so each wait polls twice.
assert [i for i in polls if enable < i < queued] == polls[:2] and len(polls) == 4, polls
assert [i for i in polls if disable < i < delivered] == polls[2:], polls
reverses = [c[2] for c in device if c[:2] == ['reverse', '--no-rebind']]
assert len(reverses) == 2, reverses
dexopt = [['shell', f'pm path {app}'], ['shell', 'getprop ro.product.cpu.abi'], ['shell', f'dumpsys package {app}']]
tail = device[delivered + 1:]
assert tail == [['shell', f'am force-stop {app}'], tail[1], tail[2],
                *[['reverse', '--remove', p] for p in reverses], ['reverse', '--list'], *dexopt], tail
assert all(c[:2] != ['reverse', '--remove'] for c in device[:delivered]), device
assert not list((root / 'device').glob('reverse-tcp:*'))
# The synthetic app pushed during its phases, each after its instrumentation started.
sequence = calls(root / 'sequence.calls')
sites = [i for i, c in enumerate(sequence) if c[:1] == ['site']]
assert [sequence[i][2] for i in sites] == ['send', 'queued', 'delivered'], sites
starts = [i for i, c in enumerate(sequence) if 'WriteAndSendScenario#' in c[-1]]
assert all(s < i for s, i in zip(starts, sites)), (starts, sites)
# Every server read runs bounded, with a cleared environment and its own empty HOME.
servers = str(base / 'servers')
git = calls(base / 'git.calls')
assert len(git) >= 20, len(git)
for c in git:
    assert c[0] == '30' and c[1:4] == ['env', '-i', c[3]] and c[3].startswith('PATH='), c
    assert c[4].startswith(f'HOME={base}/home/tmp/wpisnik-server-git.'), c
    assert c[5:11] == ['LC_ALL=C', 'GIT_CONFIG_NOSYSTEM=1', 'GIT_CONFIG_GLOBAL=/dev/null', 'GIT_TERMINAL_PROMPT=0',
                       'GIT_NO_REPLACE_OBJECTS=1', 'git'], c
    assert c[11] == f'--git-dir={servers}/srv/site.git', c
assert len({c[4] for c in git}) == len(git)
assert not list((base / 'home/tmp').glob('wpisnik-server-git.*'))
PY_WRITE_SEND
[[ $(write_send_server good log --format=%s main) == $'post: Rain on the pier\npost: Ferry at dawn\nCreate site' ]] ||
    fail_case write-send-server-history

for variant in wrong-body wrong-subject already-present git-error git-error-start git-error-queued \
    early-push extra-path duplicate-commit network-kept; do
    status=1
    case $variant in
        wrong-body|wrong-subject|extra-path|duplicate-commit) line='send CHECK_FAILED server-post' ;;
        already-present) status=2 line='send HARNESS_ERROR server-start' ;;
        git-error|git-error-start) status=2 line='send HARNESS_ERROR server-read' ;;
        git-error-queued) status=2 line='queued HARNESS_ERROR server-read' ;;
        early-push) line='queued CHECK_FAILED sent-offline' ;;
        network-kept) status=2 line='queued HARNESS_ERROR offline' ;;
    esac
    expect_result "write-send-$variant" "$status" '' write_send_case "$variant"
    summary=$t/write-send/$variant/out/summary.txt
    if [[ ! -s $summary ]]; then fail_case "$variant summary missing"; continue; fi
    line_is "newest-scenario-$line" "$summary"
    not_matching "^newest-scenario-${line%% *} PASS$" "$summary"
    if (( status == 2 )); then
        [[ $(tail -n 1 -- "$summary") == "newest-scenario-$line" ]] || fail_case "$variant did not stop at its harness error"
    fi
    # A start that cannot be established, or a network that stays, never reaches the app.
    case $variant in
        already-present|git-error-start) not_matching 'WriteAndSendScenario#send ' "$t/adb.calls" ;;
        network-kept)
            not_matching 'WriteAndSendScenario#queued ' "$t/adb.calls"
            line_is 'cmd connectivity airplane-mode enable' "$t/adb.calls" ;;
    esac
done

# The server oracle alone, on one fixture repository per variant: each check
# sees its own mismatch, and a failed Git command is never a failed check.
write_send_oracle() (
    local variant=$1 s=$t/write-send-oracle/$1 start
    unset GATE_TEST_REMOTE GATE_TEST_PIXEL
    printf '%s\n' "$variant" >"$dev/site-variant"
    SRV=$s/srv OUT=$s/out
    mkdir -p -- "$OUT"
    "$repo/tools/emulator/git-servers.sh" start "$s" 18700 18701 >/dev/null || return 99
    start=$(_gate_server_tip) || return 98
    "$repo/tools/emulator/git-servers.sh" site "$s" send || return 97
    _gate_server_post "$start" "$start" 1 src/content/post/ferry-at-dawn.md 'post: Ferry at dawn' \
        'Ferry at dawn. The harbour was quiet.' 2>/dev/null
)
for variant in good with-body wrong-body wrong-subject extra-path duplicate-commit executable trailing-newline \
    no-blank-line git-error; do
    case $variant in
        good|with-body) expect_result "oracle-$variant" 0 '' write_send_oracle "$variant" ;;
        git-error) expect_result "oracle-$variant" 2 'HARNESS_ERROR server-read' write_send_oracle "$variant" ;;
        *) expect_result "oracle-$variant" 1 'CHECK_FAILED server-post' write_send_oracle "$variant" ;;
    esac
done
expect_result network-limit 0 20 _write_send_network_limit

# The scanner knows the three new phases and refuses a key record in them.
for phase in send queued delivered; do
    write_send_log "$phase" "$nonce" >"$t/write-send.log"
    expect_scan "scan-$phase" 0 PASS "$t/write-send.log" "scenario-$phase"
    write_send_log "$phase" "$nonce" extra-key >"$t/write-send.log"
    expect_scan "scan-$phase-key" 2 'HARNESS_ERROR pubkey' "$t/write-send.log" "scenario-$phase"
done

# A complete bundle from the good case's evidence, then one fault at a time.
write_send_bundle() (
    local fault=${1:-} out=$t/write-send/good/out bundle=$t/write-send-bundle/${1:-good}/$write_send_run entry file
    mkdir -p -- "$bundle"
    cp -- "$out/summary.txt" "$out"/newest-scenario-*.txt "$bundle/"
    cp -- "$t/write-send/good/servers/sshd/sshd.log" "$t/write-send/good/servers/http.log" "$bundle/"
    {
        printf '%s\n' "RUN_ID=$write_send_run" "IMAGE=$(image_for newest)" SERIAL=emulator-5554 "SDK=$(sdk_for newest)" \
            FINGERPRINT=synthetic MODEL=synthetic "SOURCE=$commit" "TREE=$tree" DIRTY=clean
        for entry in app=app-scenario.apk devicetest=devicetest-debug.apk instr=devicetest-debug-androidTest.apk; do
            file=$t/write-send/good/apks/${entry#*=}
            printf 'SHA256_%s=%s\n' "${entry%%=*}" "$(sha256sum <"$file" | cut -d' ' -f1)"
            printf 'BYTES_%s=%s\n' "${entry%%=*}" "$(stat -c %s -- "$file")"
        done
        cat -- "$out/.measured"
        printf '%s\n' OUTCOME=PASS EMULATOR=absent ADB=absent SERVERS=absent AVD=absent PORTS=closed
    } >"$bundle/provenance.txt"
    cd -- "$bundle" || return 1
    case $fault in
        no-done) sed -i '/WPISNIK-DONE 3\/3/d' newest-scenario-queued.txt ;;
        wrong-count) sed -i 's/WPISNIK-DONE 4\/4/WPISNIK-DONE 3\/3/' newest-scenario-send.txt ;;
        no-full) rm -f -- newest-scenario-send.full.txt ;;
        no-output) rm -f -- newest-scenario-delivered.instrument.txt ;;
        empty-full) : >newest-scenario-queued.full.txt ;;
    esac
    sha256sum -- ./*.txt ./*.log | sed 's@  \./@  @' >SHA256SUMS
    bundle_ok "$bundle" newest "$commit" "$write_send_steps_list" 'app devicetest instr'
)
expect_result write-send-bundle 0 "BUNDLE OK $write_send_run" write_send_bundle
for fault in no-done wrong-count no-full no-output empty-full; do
    expect_result "write-send-bundle-$fault" 1 'BUNDLE BAD 5: '* write_send_bundle "$fault"
done
finish_check
