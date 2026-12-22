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
write_send_steps_list='scenario-install scenario-compile scenario-frame scenario-key scenario-read scenario-send scenario-queued scenario-delivered'

# Variables that would redirect or reconfigure a Git command that inherits them.
write_send_hostile_git() {
    mkdir -p -- "$1/home"
    printf '[core\n' >"$1/home/.gitconfig"
    printf '[core\n' >"$1/system-gitconfig"
    export HOME=$1/home GIT_DIR=$1/nowhere GIT_OBJECT_DIRECTORY=$1/nowhere GIT_CONFIG_SYSTEM=$1/system-gitconfig
}

write_send_case() (
    local variant=$1 base=$t/write-send/$1 artifact
    unset GATE_TEST_REMOTE GATE_TEST_PIXEL
    OUT=$base/out S=$base/servers APKS=$base/apks RUN_ID=$write_send_run
    IMAGE=newest WANT_SDK=37 SERIAL=fake-serial HOSTADDR=10.0.2.2
    fresh_device
    mkdir -p -- "$APKS"
    scenario_setup_read
    for artifact in "${ARTIFACTS[@]}"; do printf 'synthetic %s\n' "${artifact#*=}" >"$APKS/${artifact#*=}"; done
    write_send_phase_files
    printf '%s\n' "$variant" >"$dev/site-variant"
    case $variant in
        good) printf '1\n' >"$dev/network-settle" ;;
        network-kept) touch "$dev/network-kept" ;;
        delivery-check)
            # A named failure also fails the instrumentation test. The summary should retain the check name.
            sed -i 's/PASS sent-after-reconnect/FAIL sent-after-reconnect/; s/DONE 2\/2/DONE 1\/2/' "$dev/delivered.log"
            printf '%s\n' 'FAILURES!!!' 'INSTRUMENTATION_CODE: -1' >"$dev/delivered.instrument" ;;
    esac
    "$repo/tools/emulator/git-servers.sh" start "$S" 18700 18701 >/dev/null || return 99
    write_send_hostile_git "$base"
    # Record every Git command on the server and keep the real bound. The
    # steps' own locals are dynamically scoped, so use a name they never declare.
    write_send_git_calls=$base/git.calls write_send_state=$S write_send_variant=$variant
    write_send_interrupted=$base/interrupted write_send_home=$HOME write_send_pid=$base/steps.pid
    bounded() {
        if [[ $2 == env && $3 == -i ]]; then
            printf '%s\n' "$@" '---' >>"$write_send_git_calls"
            # Interrupt the steps at the first server read after airplane mode was armed.
            if [[ $write_send_variant == interrupted && ! -e $write_send_interrupted ]] &&
                [[ -n $(find "$write_send_home/tmp" -path '*/wpisnik-write-send.*/airplane' -print -quit) ]]; then
                touch "$write_send_interrupted" && kill -TERM "$(<"$write_send_pid")" || return 99
            fi
        fi
        local seconds=$1
        shift
        timeout -k 5 "$seconds" "$@"
    }
    if [[ $variant == network-kept ]]; then _write_send_network_limit() { printf '2\n'; }; fi
    # Diagnostics, such as Git's on a broken repository, stay with the case.
    case $variant in
        interrupted|sibling-before-queued|sibling-before-delivered|lost-pin|forged-pin|forged-verdict)
            # Faults at a step's entry or end. Each step runs in a child of the
            # scenario's subshell: note that parent for the interrupt.
            eval "_write_send_real_step() $(declare -f _write_send_step | tail -n +2)"
            _write_send_step() {
                local -a stat
                local sibling file step_rc=0
                read -r -a stat <"/proc/$BASHPID/stat" && printf '%s\n' "${stat[3]}" >"$write_send_pid" || return 99
                case $write_send_variant:$1 in
                    # A sibling of the ferry commit (a child of the start without
                    # the ferry file) replaces it before queued or before delivered.
                    sibling-before-queued:queued|sibling-before-delivered:delivered|forged-verdict:queued|forged-pin:delivered)
                        "$repo/tools/emulator/git-servers.sh" site "$write_send_state" sibling >/dev/null || return 99 ;;
                esac
                case $write_send_variant:$1 in
                    # The saved pin now names the sibling, on which the second post will land.
                    forged-pin:delivered)
                        sibling=$("$repo/tools/emulator/git-servers.sh" git "$write_send_state" rev-parse --verify main) || return 99
                        for file in verified pin; do
                            if [[ -e $scenario_dir/$file ]]; then printf '%s\n' "$sibling" >"$scenario_dir/$file" || return 99; fi
                        done ;;
                    # The saved verdict of the passed send now says failed.
                    forged-verdict:queued) printf 'failed\n' >"$scenario_dir/send" || return 99 ;;
                esac
                _write_send_real_step "$@" || step_rc=$?
                # The verified commit is lost before the scenario's runner reads it.
                if [[ $write_send_variant:$1 == lost-pin:send ]]; then rm -f -- "$scenario_dir/verified" || return 99; fi
                return "$step_rc"
            }
            ;;
    esac
    write_send_steps 2>"$base/steps.err"
)

# What the fixture's repository holds, read through the fixture's own bounded Git.
write_send_server() { "$repo/tools/emulator/git-servers.sh" git "$t/write-send/$1/servers" "${@:2}"; }

# The scenario leaves no scratch files: not in its output, not in its HOME.
write_send_clean() {
    local leftovers
    leftovers=$(find "$t/write-send/$1/out" "$t/write-send/$1/home/tmp" -mindepth 1 -maxdepth 1 \
        \( -name '.scenario*' -o -name 'wpisnik-*' \) -print 2>&1) || leftovers="find failed: $leftovers"
    [[ -z $leftovers ]] || fail_case "$1 left scratch files: $leftovers"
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
logcat = ['logcat', '-d', '-v', 'threadtime', '-T', '1241.000']
assert tail == [['shell', f'am force-stop {app}'], [*logcat, '--uid=10125,10123'], logcat,
                *[['reverse', '--remove', p] for p in reverses], ['reverse', '--list'], *dexopt], tail
assert all(c[:2] != ['reverse', '--remove'] for c in device[:delivered]), device
assert not list((root / 'device').glob('reverse-tcp:*'))
# The synthetic app pushed during its phases, each after its instrumentation started.
sequence = calls(root / 'sequence.calls')
sites = [i for i, c in enumerate(sequence) if c[:1] == ['site']]
assert [sequence[i][2] for i in sites] == ['send', 'queued', 'delivered'], sites
starts = [i for i, c in enumerate(sequence) if 'WriteAndSendScenario#' in c[-1]]
assert len(starts) == 3 and all(s < i for s, i in zip(starts, sites)), (starts, sites)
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
if ! history=$(write_send_server good log --format=%s main); then
    fail_case write-send-server-read
elif [[ $history != $'post: Rain on the pier\npost: Ferry at dawn\nCreate site' ]]; then
    fail_case "write-send-server-history: $history"
fi
write_send_clean good

for variant in wrong-body wrong-subject already-present git-error git-error-start git-error-queued \
    early-push extra-path duplicate-commit network-kept sibling-before-queued sibling-before-delivered lost-pin \
    forged-pin forged-verdict delivery-check; do
    status=1
    case $variant in
        lost-pin) status=2 line='send HARNESS_ERROR server-read' ;;
        forged-pin) line='delivered CHECK_FAILED server-post' ;;
        forged-verdict) line='queued CHECK_FAILED server-post' ;;
        delivery-check) line='delivered CHECK_FAILED check 1 sent-after-reconnect' ;;
        sibling-before-queued) line='queued CHECK_FAILED server-post' ;;
        sibling-before-delivered) line='delivered CHECK_FAILED server-post' ;;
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
    # Every step before the first failure passed.
    failing=${line%% *} prefix=''
    for step in $write_send_steps_list; do
        [[ $step != "scenario-$failing" ]] || break
        prefix+="newest-$step PASS"$'\n'
    done
    [[ $(head -n "$(grep -c . <<<"$prefix")" -- "$summary")$'\n' == "$prefix" &&
        $(sed -n "$(( $(grep -c . <<<"$prefix") + 1 ))p" -- "$summary") == "newest-scenario-$line" ]] ||
        fail_case "$variant passing prefix: $(write_send_summary "$variant")"
    write_send_clean "$variant"
    if (( status == 2 )); then
        [[ $(tail -n 1 -- "$summary") == "newest-scenario-$line" ]] || fail_case "$variant did not stop at its harness error"
    fi
    # A start that cannot be established, or a network that stays, never reaches the app.
    case $variant in
        already-present|git-error-start) not_matching 'WriteAndSendScenario#send ' "$t/adb.calls" ;;
        network-kept) not_matching 'WriteAndSendScenario#queued ' "$t/adb.calls" ;;
    esac
    # Airplane mode, once enabled, is always switched off again; the first failure stays the verdict.
    case $variant in
        network-kept|git-error-queued)
            python3 - "$t/adb.calls" <<'PY_RESTORED' || fail_case "$variant left airplane mode on"
from pathlib import Path
import sys
calls = [c.splitlines() for c in Path(sys.argv[1]).read_text().split('\n---\n') if c]
modes = [c[-1] for c in calls if c[-1].startswith('cmd connectivity airplane-mode ')]
assert modes == ['cmd connectivity airplane-mode enable', 'cmd connectivity airplane-mode disable'], modes
PY_RESTORED
            [[ $(<"$dev/airplane") == disable ]] || fail_case "$variant airplane state" ;;
    esac
done

# The second post landed on a sibling of the first: the history the delivered
# check refused, against the ids the fixture saved when it made the commits.
# Every Git exit status is tested before its output is read.
write_send_history() {
    local state=$t/write-send/sibling-before-delivered/servers start ferry sibling tip answer
    if ! start=$(awk '$1 == "start" { print $2 }' "$state/site-ids") ||
        ! ferry=$(awk '$1 == "ferry" { print $2 }' "$state/site-ids") ||
        ! sibling=$(awk '$1 == "sibling" { print $2 }' "$state/site-ids"); then
        fail_case 'history: saved ids unreadable'
        return
    fi
    [[ $start =~ ^[0-9a-f]{40}$ && $ferry =~ ^[0-9a-f]{40}$ && $sibling =~ ^[0-9a-f]{40}$ && $sibling != "$ferry" ]] ||
        { fail_case "history: saved ids start=$start ferry=$ferry sibling=$sibling"; return; }
    answer=$(write_send_server sibling-before-delivered rev-list --parents -n 1 main) ||
        { fail_case 'history: git rev-list of the tip failed'; return; }
    tip=${answer%% *}
    [[ $answer == "$tip $sibling" ]] || fail_case "history: the tip's parents are not only the sibling: $answer"
    answer=$(write_send_server sibling-before-delivered rev-list --parents -n 1 "$sibling") ||
        { fail_case 'history: git rev-list of the sibling failed'; return; }
    [[ $answer == "$sibling $start" ]] || fail_case "history: the sibling's parents are not only the start: $answer"
    answer=$(write_send_server sibling-before-delivered ls-tree "$sibling" src/content/post/ferry-at-dawn.md) ||
        { fail_case 'history: git ls-tree of the sibling failed'; return; }
    [[ -z $answer ]] || fail_case "history: the sibling holds the first post: $answer"
    answer=$(write_send_server sibling-before-delivered ls-tree "$tip" src/content/post/rain-on-the-pier.md) ||
        { fail_case 'history: git ls-tree of the tip failed'; return; }
    [[ $answer == *$'\t'src/content/post/rain-on-the-pier.md ]] || fail_case "history: the tip lacks the second post: $answer"
    answer=$(write_send_server sibling-before-delivered ls-tree "$tip" src/content/post/ferry-at-dawn.md) ||
        { fail_case 'history: git ls-tree of the tip for the first post failed'; return; }
    [[ -z $answer ]] || fail_case "history: the tip holds the first post: $answer"
    answer=$(write_send_server sibling-before-delivered log -1 --format=%s "$tip") ||
        { fail_case 'history: git log of the tip failed'; return; }
    [[ $answer == 'post: Rain on the pier' ]] || fail_case "history: the tip's subject is not the second post's: $answer"
}
write_send_history

# An interrupt after the enable still switches airplane mode off and removes the scratch files.
expect_result write-send-interrupted 143 '' write_send_case interrupted
printf 'newest-scenario-%s PASS\n' install compile frame key read send | cmp -s -- - "$t/write-send/interrupted/out/summary.txt" ||
    fail_case "interrupted summary: $(write_send_summary interrupted)"
python3 - "$t/adb.calls" <<'PY_INTERRUPTED' || fail_case 'interrupted left airplane mode on'
from pathlib import Path
import sys
calls = [c.splitlines() for c in Path(sys.argv[1]).read_text().split('\n---\n') if c]
modes = [c[-1] for c in calls if c[-1].startswith('cmd connectivity airplane-mode ')]
assert modes == ['cmd connectivity airplane-mode enable', 'cmd connectivity airplane-mode disable'], modes
assert not any('WriteAndSendScenario#delivered' in c[-1] for c in calls)
PY_INTERRUPTED
[[ $(<"$dev/airplane") == disable ]] || fail_case 'interrupted airplane state'
write_send_clean interrupted

# The server oracle alone, on one fixture repository per variant: each check
# sees its own mismatch, and a failed Git command is never a failed check.
write_send_oracle() (
    local variant=$1 s=$t/write-send-oracle/$1 start
    unset GATE_TEST_REMOTE GATE_TEST_PIXEL
    printf '%s\n' "$variant" >"$dev/site-variant"
    SRV=$s/srv OUT=$s/out scenario_dir=$s/scratch
    mkdir -p -- "$OUT" "$scenario_dir"
    "$repo/tools/emulator/git-servers.sh" start "$s" 18700 18701 >/dev/null || return 99
    start=$(_gate_server_tip) || return 98
    "$repo/tools/emulator/git-servers.sh" site "$s" send || return 97
    _gate_server_post "$start" "$start" 1 src/content/post/ferry-at-dawn.md 'post: Ferry at dawn' \
        'Ferry at dawn. The harbour was quiet.' 2>/dev/null
)
for variant in good with-body wrong-body wrong-subject extra-path duplicate-commit executable trailing-newline \
    no-blank-line crlf-header open-quote unknown-escape escape-title separator-title extra-field swapped-lines \
    nul-subject git-error; do
    case $variant in
        good|with-body) expect_result "oracle-$variant" 0 '' write_send_oracle "$variant" ;;
        git-error) expect_result "oracle-$variant" 2 'HARNESS_ERROR server-read' write_send_oracle "$variant" ;;
        *) expect_result "oracle-$variant" 1 'CHECK_FAILED server-post' write_send_oracle "$variant" ;;
    esac
done
expect_result network-limit 0 20 _write_send_network_limit

# Fabricate VP8 headers, not decodable pictures. This exercises the server
# checks for paths, file modes, metadata and frame sizes without an emulator.
photo_oracle() (
    local variant=$1 base=$t/photo-oracle/$1 before
    unset GATE_TEST_REMOTE GATE_TEST_PIXEL
    OUT=$base/out IMAGE=newest scenario_dir=$base/check
    mkdir -p -- "$OUT" "$scenario_dir" "$base/work/public/images" "$base/work/src/content/post"
    cd "$base/work" || return 98
    local -a g=(git -c user.name=Gate -c user.email=gate@example.invalid -c commit.gpgsign=false)
    "${g[@]}" init -q --template= -b main || return 98
    "${g[@]}" commit --allow-empty -qm Start || return 98
    before=$("${g[@]}" rev-parse HEAD) || return 98
    SRV=$base
    cat >src/content/post/quiet-bay.md <<'POST'
---
title: "Quiet bay"
description: "Quiet bay. Two small boats."
publishDate: 2026-01-02T03:04:05Z
tags: []
---

Quiet bay. Two small boats.

![A blue tile](/images/quiet-bay-1.webp)
![](/images/quiet-bay-2.webp)
![](/images/quiet-bay-3.webp)
![](/images/quiet-bay-4.webp)
POST
    python3 -IB - "$variant" <<'PY' || return 98
import struct
import sys
from pathlib import Path
for n, (w, h) in enumerate([(400,800), (96,64), (128,80), (2048,1024)], 1):
    if n == 1 and sys.argv[1] == "orientation":
        w, h = h, w
    frame = b"\x10\x00\x00\x9d\x01\x2a" + struct.pack("<HH", w, h)
    riff = b"WEBPVP8 " + struct.pack("<I", len(frame)) + frame
    if n == 2 and sys.argv[1] == "metadata":
        riff += b"EXIF\x04\x00\x00\x00test"
    Path(f"public/images/quiet-bay-{n}.webp").write_bytes(b"RIFF" + struct.pack("<I", len(riff)) + riff)
PY
    case $variant in
        body) echo 'extra text' >>src/content/post/quiet-bay.md ;;
        executable) chmod +x public/images/quiet-bay-1.webp ;;
        absent) rm public/images/quiet-bay-3.webp ;;
        extra) touch public/images/another.jpg ;;
        parent) "${g[@]}" commit --allow-empty -qm Other || return 98 ;;
    esac
    "${g[@]}" add . && "${g[@]}" commit -qm 'post: Quiet bay' || return 98
    mv .git "$base/site.git" || return 98
    _gate_server_photos "$before" 2>/dev/null
)
expect_result photos-good 0 '' photo_oracle good
for variant in orientation metadata executable absent extra body parent; do
    case $variant in
        orientation|metadata) reason=bytes ;;
        absent|extra) reason=paths ;;
        executable) reason=mode ;;
        *) reason=$variant ;;
    esac
    expect_result "photos-$variant" 1 "CHECK_FAILED photo-$reason" photo_oracle "$variant"
done

# Exercise branch movement, exact post bytes, duplicate commits and photo retention.
python3 -IB "$here/tests/edit-fixture.py" || fail_case 'edit fixture controls'
# Replay the instrumented phases and require the test certificate only for the two recovery steps.
publishing_history() (
    local prefix=$t/linked phase file
    HERE=$here
    python3 -IB "$here/tests/publishing.py" "$prefix" || return 1
    for phase in untrusted missing uploaded paused finished; do
        file=$prefix-$phase
        write_send_log "$phase" "$write_send_run-scenario-$phase" >"$file.txt"
        case $phase in
            missing|uploaded)
                record "Photo TLS pid=4242 nonce=$write_send_run-scenario-$phase" WpisnikFixture >>"$file.txt" ;;
        esac
        printf '%s\n' 'OK (1 test)' 'INSTRUMENTATION_CODE: -1' >"$file.instrument.txt"
    done
    _gate_publishing_history "$prefix" "$write_send_run" || return 1
    record "Photo TLS pid=4242 nonce=$write_send_run-scenario-paused" WpisnikFixture >>"$prefix-paused.txt"
    if _gate_publishing_history "$prefix" "$write_send_run"; then return 1; fi
    sed -i '/Photo TLS/d' "$prefix-paused.txt" || return 1
    sed -i '/Photo TLS/d' "$prefix-missing.txt" || return 1
    if _gate_publishing_history "$prefix" "$write_send_run"; then return 1; fi
    record "Photo TLS pid=4242 nonce=$write_send_run-scenario-missing" WpisnikFixture >>"$prefix-missing.txt"
    cp "$prefix-paused-server.txt" "$prefix-finished-server.txt" || return 1
    local message status=0
    message=$(_gate_publishing_history "$prefix" "$write_send_run") || status=$?
    [[ $status == 1 && $message == 'CHECK_FAILED publishing-parent-change' ]]
)
publishing_history || fail_case 'publishing fixture controls'

# A small binary in place of the pointer is an app failure, even before decoding its bytes.
publishing_binary() (
    HERE=$here OUT=$t IMAGE=min SRV=$t/linked-site
    bash "$here/mkrepo.sh" "$SRV" || return 99
    local site=$SRV/site.git blob post tip
    local -a g=(env -i "PATH=$PATH" "HOME=$t" "GIT_INDEX_FILE=$SRV/index" GIT_CONFIG_NOSYSTEM=1
                GIT_CONFIG_GLOBAL=/dev/null git -C "$site" -c user.name=Fixture -c user.email=test@example.invalid)
    "${g[@]}" read-tree main || return 99
    blob=$(printf '\377\330' | "${g[@]}" hash-object -w --stdin) || return 99
    "${g[@]}" update-index --add --cacheinfo 100644 "$blob" public/images/quiet-bay-1.webp || return 99
    post=$("${g[@]}" rev-parse main:src/content/post/post-12.md) || return 99
    "${g[@]}" update-index --add --cacheinfo 100644 "$post" src/content/post/quiet-bay.md || return 99
    tip=$("${g[@]}" commit-tree "$("${g[@]}" write-tree)" -p main -m raw) || return 99
    "${g[@]}" update-ref refs/heads/main "$tip" || return 99
    _publishing_server uploaded
)
expect_result binary-photo 1 'CHECK_FAILED publishing-encoding' publishing_binary
python3 -IB "$here/tests/delivery-fixture.py" "$t/delivery-history" || fail_case 'delivery fixture controls'

# Run the shipping scheduler driver with a deterministic clock. The real server
# history and sealed bundle checks above are independent of this step-order test.
delivery_case() (
    local variant=$1 base=$t/delivery-$1 driver_log=$t/delivery-$1.trace
    unset GATE_TEST_REMOTE GATE_TEST_PIXEL
    HOME=$base/home S=$base/state OUT=$base/out IMAGE=min HERE=$here
    mkdir -p "$HOME" "$S" "$OUT" || return 99
    printf 'SRV=%q\n' "$base/repo" >"$S/env"
    _setup_read_install() { :; }
    _setup_read_key() { printf 'PASS\n'; }
    compile_speed() { :; }
    _write_send_send() {
        printf '%040d\n' 1 >"$scenario_dir/start"
        printf '%040d\n' 2 >"$scenario_dir/verified"
        printf 'PASS\n'
    }
    _scenario_unreverse() { printf 'disconnected\n' >>"$driver_log"; }
    _write_send_network() { printf '%s\n' "$1" >>"$driver_log"; }
    _delivery_server() {
        printf '%s\n' "$*" >>"$driver_log"
        printf '%s\n' "$*" >"$OUT/min-scenario-$1-server.txt"
    }
    printf '1800000000\n' >"$base/time"
    date() { printf '%s\n' "$(<"$base/time")"; }
    sleep() {
        SECONDS=$((SECONDS + $1))
        printf '%s\n' "$(( $(date) + $1 ))" >"$base/time"
    }
    local delivered=1800001200
    if [[ $variant == batched ]]; then delivered=$((delivered + 420)); fi
    _gate_server_tip() {
        if (( $(date) == 1800000000 )); then printf '%040d\n' 2
        elif [[ $variant == late ]]; then printf '%040d\n' 5
        elif [[ $variant == changed ]] && (( $(date) >= 1800000320 )); then printf '%040d\n' 6
        elif (( $(date) >= delivered )); then printf '%040d\n' 6
        else printf '%040d\n' 5; fi
    }
    dadb() {
        case $2 in
            'date +%%s') if [[ $variant == skew ]]; then echo 1800000000; else date; fi ;;
            -b) printf 'process start log\n' ;;
            'pidof %s') printf '123\n' ;;
            'pidof %s || echo absent')
                if [[ $variant == cached ]]; then printf '123\n'
                elif [[ $variant == early ]] && (( $(date) >= 1800000320 )); then printf '456\n'
                elif (( $(date) >= delivered )); then printf '234\n'
                else printf 'absent\n'; fi ;;
            'dumpsys alarm') printf 'unrelated alarm\n*job.delay*\nwindow for jobs\n' ;;
            'dumpsys jobscheduler %s')
                [[ $3 == pl.rycerz.wpisnik ]] || return 2
                printf 'timer state at %s\n' "$(date)" ;;
            'am kill %s') printf 'kill\n' >>"$driver_log" ;;
            'cmd connectivity airplane-mode enable') printf 'offline\n' >>"$driver_log" ;;
            'cmd connectivity airplane-mode disable') printf 'online-again\n' >>"$driver_log" ;;
            'settings put '*) : ;;
            *) return 2 ;;
        esac
    }
    setup_read_phase() {
        printf 'phase %s\n' "$1" >>"$driver_log"
        case $1 in
            schedule)
                printf '%s\n' 'WPISNIK-CHECK 1 PASS later-first: later=1800000300' \
                    'WPISNIK-CHECK 2 PASS earlier-second: earlier=1800000240' >"$OUT/min-scenario-schedule.txt" ;;
            resume)
                if [[ $variant == failed ]]; then printf 'CHECK_FAILED crash\n'; return 1; fi ;;
            natural)
                local time=1800001200
                if [[ $variant == short ]]; then time=1800000420; fi
                printf 'WPISNIK-CHECK 1 PASS timed-wake: wake=%s\n' "$time" >"$OUT/min-scenario-natural.txt" ;;
        esac
        printf 'PASS\n'
    }
    delivery_steps
)
expect_result delivery-driver 0 '' delivery_case good
[[ $(wc -l <"$t/delivery-good/out/summary.txt") == 13 ]] || fail_case 'delivery step count'
delivery_sequence=$'phase read\nphase keyboard\narm\nphase withdraw\noffline\nnone\nphase schedule\nnone\nnone\nphase resume\nnone\nonline-again\nonline\nphase immediate\nimmediate 1800000300 1800000240\noffline\nnone\nnone\nonline-again\nonline\nphase together\ndue 1800000300 1800000240\nphase natural\nkill\nnatural 1800000300 1800000240 1800001200\nphase arrived\ndisconnected\nnatural 1800000300 1800000240 1800001200'
[[ $(<"$t/delivery-good.trace") == "$delivery_sequence" ]] || fail_case 'delivery timing and phase order'
expect_result delivery-batched 0 '' delivery_case batched
expect_result delivery-server-early 1 '' delivery_case early
grep -qx 'min-scenario-natural CHECK_FAILED wake-process' "$t/delivery-early/out/summary.txt" ||
    fail_case 'early wake process'
for variant in changed cached skew short late; do
    case $variant in
        changed) reason='CHECK_FAILED early' status=1 ;;
        cached) reason='HARNESS_ERROR wake-cached' status=2 ;;
        skew) reason='HARNESS_ERROR clock-skew' status=2 ;;
        short) reason='HARNESS_ERROR wake-lead' status=2 ;;
        late) reason='CHECK_FAILED wake-timeout' status=1 ;;
    esac
    expect_result "delivery-$variant" "$status" '' delivery_case "$variant"
    grep -qx "min-scenario-natural $reason" "$t/delivery-$variant/out/summary.txt" ||
        fail_case "wrong delivery result for $variant"
done
# A scheduler dump can evaluate the delay itself. Take just one while
# the process is absent and the job is still well before its due time.
for variant in good batched late; do
    jobs="$t/delivery-$variant/out/min-scenario-jobs.txt"
    [[ $(grep '^timer state at ' "$jobs") == 'timer state at 1800000303' ]] ||
        fail_case "unexpected scheduler inspection during $variant delivery"
done
grep -qx 'window for jobs' "$t/delivery-late/out/min-scenario-jobs.txt" &&
    ! grep -q 'unrelated alarm' "$t/delivery-late/out/min-scenario-jobs.txt" ||
    fail_case 'missing or unrelated alarm state'
expect_result delivery-resume-failed 1 '' delivery_case failed
[[ $(tail -1 "$t/delivery-failed.trace") == online-again ]] &&
    [[ $(tail -1 "$t/delivery-failed/out/summary.txt") == 'min-scenario-resume CHECK_FAILED crash' ]] ||
    fail_case 'resume result and network cleanup'

# A disposable server and the real stage runner. Only the device and its pushes
# are simulated. No dependent phase can run on a missing or unverified parent.
edit_scenario_case() (
    local edit_variant=$1 base=$t/edit-case-$1 trace=$t/edit-case-$1.trace
    unset GATE_TEST_REMOTE GATE_TEST_PIXEL
    HOME=$base/home S=$base/state OUT=$base/out IMAGE=min HERE=$here
    mkdir -p "$HOME" "$S" "$OUT" || return 99
    bash "$here/mkrepo.sh" "$base/repo" || return 99
    printf 'SRV=%q\n' "$base/repo" >"$S/env"
    _setup_read_install() { :; }
    _setup_read_key() { printf 'PASS\n'; }
    compile_speed() { :; }
    dadb() { printf '%s\n' "$2" >>"$trace"; }
    _scenario_unreverse() { printf 'disconnected\n' >>"$trace"; }
    _write_send_network() { printf '%s\n' "$1" >>"$trace"; }
    setup_read_phase() {
        printf '%s\n' "$1" >>"$trace"
        case $edit_variant:$1 in
            bad-send:send|bad-edit:edit)
                printf 'CHECK_FAILED crash\n'; return 1 ;;
            bad-tip:reopen)
                _gate_server_git update-ref refs/heads/main "$scenario_start" || return 2 ;;
            bad-fixture:read|broken-site:edit)
                mv "$SRV/site.git" "$SRV/broken" || return 2 ;;
            *:send|*:overwrite|*:delete)
                python3 -IB "$here/tests/edit-fixture.py" "$1" "$SRV/site.git" || return 2 ;;
        esac
        printf 'PASS\n'
    }
    edit_post_steps
)
expect_result edit-scenario 0 '' edit_scenario_case good
edit_prefix=$t/edit-case-good/out/min-scenario
_gate_edit_history "$edit_prefix" || fail_case 'complete edit history'
[[ $(wc -l <"$t/edit-case-good/out/summary.txt") == 10 ]] || fail_case 'edit stage count'
edit_trace=$'read\nsend\ncmd connectivity airplane-mode enable\nnone\nedit\nnone\nnone\nreopen\nnone\ncmd connectivity airplane-mode disable\nonline\nconflict\noverwrite\ndelete\ndisconnected'
[[ $(<"$t/edit-case-good.trace") == "$edit_trace" ]] || fail_case 'edit network and stage order'
sed -i '1s/ [a-f0-9]\{40\} / 0000000000000000000000000000000000000000 /' "$edit_prefix-reopen-server.txt"
if _gate_edit_history "$edit_prefix"; then fail_case 'accepted broken parent'; fi
for variant in bad-edit bad-send bad-tip bad-fixture broken-site; do
    case $variant in
        bad-edit) reason='edit CHECK_FAILED crash' status=1 ;;
        bad-send) reason='send CHECK_FAILED crash' status=1 ;;
        bad-tip) reason='reopen CHECK_FAILED edit-premature' status=1 ;;
        bad-fixture) reason='send HARNESS_ERROR server-read' status=2 ;;
        broken-site) reason='edit HARNESS_ERROR edit-fixture' status=2 ;;
    esac
    expect_result "edit-$variant" "$status" '' edit_scenario_case "$variant" 2>"$t/$variant.err"
    [[ $(tail -n1 "$t/edit-case-$variant/out/summary.txt") == "min-scenario-$reason" ]] || fail_case "edit-$variant outcome"
done
for variant in bad-edit broken-site; do
    [[ $(tail -n1 "$t/edit-case-$variant.trace") == 'cmd connectivity airplane-mode disable' ]] || fail_case "$variant cleanup"
done

# The final read must follow the disconnect. A failed UI check keeps its verdict.
publishing_finish() (
    local outcome=$1 trace=$t/publishing-$1
    setup_read_phase() {
        if [[ $outcome == failed ]]; then printf 'CHECK_FAILED resume-site\n'; return 1; fi
        printf 'PASS\n'
    }
    _scenario_unreverse() { echo disconnected >>"$trace"; }
    _publishing_server() { echo "$1" >>"$trace"; }
    compile_speed() { echo "$*" >>"$trace"; }
    _publishing_phase finished
)
expect_result published-link 0 PASS publishing_finish ok
[[ $(<"$t/publishing-ok") == $'disconnected\nfinished\nscenario 2 pl.rycerz.wpisnik' ]] ||
    fail_case 'final site read and compilation check'
expect_result failed-link 1 'CHECK_FAILED resume-site' publishing_finish failed
[[ ! -e $t/publishing-failed ]] || fail_case 'replaced a failed site update'

# The scanner checks each scenario phase and refuses unexpected key records.
for phase in send queued delivered photos restart published edit reopen conflict overwrite delete; do
    write_send_log "$phase" "$nonce" >"$t/write-send.log"
    expect_scan "scan-$phase" 0 PASS "$t/write-send.log" "scenario-$phase"
    write_send_log "$phase" "$nonce" extra-key >"$t/write-send.log"
    expect_scan "scan-$phase-key" 2 'HARNESS_ERROR pubkey' "$t/write-send.log" "scenario-$phase"
done

# A complete bundle from the good case's evidence, then one fault at a time.
write_send_bundle() (
    local fault=${1:-} out=$t/write-send/good/out bundle=$t/write-send-bundle/${1:-good}/$write_send_run entry file
    mkdir -p -- "$bundle"
    cp -- "$out/summary.txt" "$out"/newest-scenario-*.txt "$out"/newest-scenario-frame-*.png "$bundle/"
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
    sha256sum -- ./*.txt ./*.log ./*.png | sed 's@  \./@  @' >SHA256SUMS
    bundle_ok "$bundle" newest "$commit" "$write_send_steps_list" 'app devicetest instr'
)
expect_result write-send-bundle 0 "BUNDLE OK $write_send_run" write_send_bundle
for fault in no-done wrong-count no-full no-output empty-full; do
    expect_result "write-send-bundle-$fault" 1 'BUNDLE BAD 5: '* write_send_bundle "$fault"
done
# Reuse the synthetic install and first three instrumented phases. Seal the
# independent delivery history with them, including the system process record.
scheduled_bundle() (
    local fault=${1:-good} src=$t/write-send-bundle/good/$write_send_run
    local bundle=$t/scheduled-bundle/$fault/$write_send_run phase count file
    local steps='scenario-install scenario-compile scenario-key scenario-read scenario-send'
    mkdir -p -- "$bundle" || return 99
    cd -- "$bundle" || return 99
    cp -- "$src"/{provenance.txt,http.log,sshd.log,newest-scenario-{dexopt,key,read,send}*.txt} . || return 99
    for file in "$t"/delivery-history/*.txt; do
        cp -- "$file" "newest-${file##*/}" || return 99
    done
    for phase in keyboard withdraw schedule resume immediate together natural arrived; do
        steps+=" scenario-$phase"
        case $phase in
            keyboard) count=8 ;;
            withdraw) count=3 ;;
            *) count=2 ;;
        esac
        file=newest-scenario-$phase
        printf '12-20 10:00:00.001  331  331 I WpisnikCheck: WPISNIK-DONE %d/%d\n' "$count" "$count" >>"$file.txt"
        cp -- "$file.txt" "$file.full.txt"
        printf 'OK (1 test)\n' >"$file.instrument.txt"
    done
    for phase in $steps; do printf 'newest-%s PASS\n' "$phase"; done >summary.txt
    case $fault in
        no-start) : >newest-scenario-processes.txt ;;
        wrong-start) sed -i 's/,service,/,activity,/' newest-scenario-processes.txt ;;
        no-arrival) : >newest-scenario-arrived.instrument.txt ;;
    esac
    sha256sum -- ./*.txt ./*.log | sed 's@  \./@  @' >SHA256SUMS
    bundle_ok "$bundle" newest "$commit" "$steps" 'app devicetest instr'
)
expect_result scheduled-bundle 0 "BUNDLE OK $write_send_run" scheduled_bundle
for fault in no-start wrong-start no-arrival; do
    expect_result "scheduled-bundle-$fault" 1 'BUNDLE BAD 5: '* scheduled_bundle "$fault"
done
finish_check
