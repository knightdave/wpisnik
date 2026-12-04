# shellcheck shell=bash
if ! declare -F gate_selftest_ready >/dev/null || ! gate_selftest_ready; then
    printf '%s\n' 'Use run-device-gate-selftest.sh to run the gate tests.' >&2
    if (return 0 2>/dev/null); then return 2; fi
    exit 2
fi

# Device checks: put all executable fakes and the fixed-path repository under $t.
export GATE_TEST_ROOT=$t
fakes=$t/fakes
repo=$t/repo
mkdir -p "$fakes" "$repo/tools/emulator" "$repo/gradle"
# Model only the original root UID for those exact inodes. All other stat
# fields, including permission bits on every component, come from the kernel.
{
    printf '#!/usr/bin/env bash\nreal_stat=%q\nroot_dirs=%q\n' "$(type -P stat)" "$GATE_TEST_ROOT_DIRS"
    cat <<'FAKE_STAT'
if [[ $# == 4 && $1 == -c && $2 == %u && $3 == -- ]]; then
    inode=$("$real_stat" -c '%d:%i' -- "$4") || exit 1
    if [[ $root_dirs == *" $inode "* ]]; then printf '0\n'; exit 0; fi
fi
exec "$real_stat" "$@"
FAKE_STAT
} >"$fakes/stat"
chmod +x "$fakes/stat"
export PATH=$fakes:$PATH
# The fake adb and evidence readers use Python assertions.
unset PYTHONOPTIMIZE WPISNIK_PHASE_TIMEOUT GATE_TEST_REMOTE GATE_FAULT GATE_TEST_PIXEL
cp "$here/run-device-gate.sh" "$scanner" "$here/supervise.py" "$repo/tools/emulator/"
cp "$here/gate-process.py" "$repo/tools/emulator/"
mkdir "$repo/tools/emulator/lib"
cp "$here/lib/device.sh" "$here/lib/evidence.sh" "$repo/tools/emulator/lib/"
cp "$here/../../gradle/libs.versions.toml" "$repo/gradle/"
printf '# Synthetic gate checkout\n' >"$repo/README.md"

# shellcheck source=/dev/null
source /dev/stdin <<'FAKE_HELPERS'
write_fake_helpers() {
    local root=$1
    shift
    printf '%s\n' "$@" '---' >>"$GATE_TEST_ROOT/$root.calls"
    printf '%s\n' "$@" '---' >>"$GATE_TEST_ROOT/sequence.calls"
}
write_fixture_env() (
    umask 077
    local s=$1 ssh_port=$2 http_port=$3
    mkdir -p "$s/tls"
    printf 'synthetic password !\n' >"$s/password file"
    printf 'synthetic CA\nwith a second line\n' >"$s/tls/ca.pem"
    printf 'synthetic unrelated CA\n' >"$s/tls/other-ca.pem"
    printf '%s=%q\n' SSH_PORT "$ssh_port" HTTP_PORT "$http_port" HTTP_USER 'synthetic user' \
        HTTP_PASSWORD_FILE "$s/password file" HOST_FP 'SHA256:dGVzdA==' SRV "$s/srv" POSTS 12 GIT_USER fixture \
        CA_PEM "$s/tls/ca.pem" OTHER_CA_PEM "$s/tls/other-ca.pem" PP_KEY 'c3ludGhldGljCg==' \
        PP_PUB 'ssh-ed25519 AAAA' >"$s/env"
)
FAKE_HELPERS
declare -f write_fake_helpers write_fixture_env >"$t/fake-lib.sh"

cp -- "$here/tests/fixtures/git-servers.sh" "$repo/tools/emulator/git-servers.sh"
cat >"$repo/gradlew" <<'FAKE_GRADLE'
#!/usr/bin/env bash
set -euo pipefail
source "$GATE_TEST_ROOT/fake-lib.sh"
write_fake_helpers gradlew "$@"
if [[ -n ${GATE_TEST_REMOTE-} ]]; then
    printf '%s\n' "$PWD" "$HOME" "$ANDROID_HOME" >"$GATE_TEST_ROOT/gradle-env.txt"
    [[ " ${JAVA_TOOL_OPTIONS-} " == *" -Duser.home='$HOME' "* ]] && touch "$GATE_TEST_ROOT/java-home-set"
    find . -path ./.git -prune -o -type f -print | sort >"$GATE_TEST_ROOT/gradle-files.txt"
    while IFS= read -r path; do sha256sum -- "$path"; done <"$GATE_TEST_ROOT/gradle-files.txt" >"$GATE_TEST_ROOT/gradle-src.txt"
    [[ ${GATE_FAULT-} != build ]] || exit 1
    if [[ ${GATE_FAULT-} == interrupted-build || ${GATE_FAULT-} == lost-worker-proof ]]; then
        python3 "$GATE_TEST_ROOT/worker.py" build &
        while :; do sleep .1; done
    fi
fi
for path in devicetest/build/outputs/apk/debug/devicetest-debug.apk \
    devicetest/build/outputs/apk/release/devicetest-release.apk \
    gateprobe/build/outputs/apk/debug/gateprobe-debug.apk \
    app/build/outputs/apk/release/app-release-unsigned.apk \
    devicetest/build/outputs/mapping/release/mapping.txt; do
    mkdir -p "${path%/*}"
    name=${path##*/}
    if [[ ${GATE_FAULT-} == duplicate && $name == devicetest-release.apk ]]; then name=devicetest-debug.apk; fi
    printf 'synthetic %s\n' "$name" >"$path"
    if [[ -n ${GATE_TEST_PIXEL-} && $name == devicetest-*.apk ]]; then
        package=pl.rycerz.wpisnik.devicetest
        if [[ ${GATE_FAULT-} == pixel-wrong-id && $name == devicetest-release.apk ]]; then package=example.unexpected; fi
        printf 'package=%s\n' "$package" >>"$path"
    fi
done
FAKE_GRADLE
export GATE_TEST_SS
GATE_TEST_SS=$(type -P ss)
cat >"$fakes/ss" <<'FAKE_SS'
#!/usr/bin/env bash
set -euo pipefail
source "$GATE_TEST_ROOT/fake-lib.sh"
write_fake_helpers ss "$@"
if [[ -n ${GATE_TEST_REMOTE-} ]]; then
    if [[ $1 == -Htnpe || ${2-} == 'sport = :5554' || ${2-} == 'sport = :5555' ]]; then
        exec "$GATE_TEST_SS" "$@"
    fi
    if [[ $# == 1 ]]; then "$GATE_TEST_SS" "$@" || exit 99; fi
    if [[ -s $GATE_TEST_ROOT/adb.ready && ${2-} == 'sport = :5037' ]]; then
        if [[ $1 == -Hltnp ]]; then
            printf 'LISTEN 0 1 127.0.0.1:5037 0.0.0.0:* users:(("adb",pid=%s,fd=3))\n' "$(<"$GATE_TEST_ROOT/adb.ready")"
        else printf 'LISTEN 0 1 127.0.0.1:5037 0.0.0.0:*\n'; fi
    fi
    # The listener appears to the build host's postcheck, not the stage's
    # own cleanup snapshot. Checking only the latter would delete the run.
    if [[ $# == 1 && $HOME == "$GATE_TEST_REMOTE" && -f $GATE_TEST_ROOT/ss.after ]]; then
        cat "$GATE_TEST_ROOT/ss.after"
    fi
fi
cat "$GATE_TEST_ROOT/ss.answer"
FAKE_SS
cat >"$fakes/nix" <<'FAKE_NIX'
#!/usr/bin/env bash
set -euo pipefail
# Rebuild the synthetic dev shell after the real launcher cleared its environment.
root=$(cd -P -- "$(dirname "$0")/.." && pwd -P)
if [[ $PWD == "$root"/remote.*/tmp/wpisnik-gate/runs/*/src ]]; then
    printf '%s\n' "$HOME" "${XDG_CONFIG_HOME-}" "${XDG_CACHE_HOME-}" "${XDG_DATA_HOME-}" \
        "${XDG_STATE_HOME-}" "${TMPDIR-}" "${GIT_CONFIG_GLOBAL-}" "${GIT_NO_REPLACE_OBJECTS-}" \
        "${NIX_CONFIG-unset}" "${GIT_CONFIG_COUNT-unset}" >"$root/nix-env.txt"
    source "$root/fake-dev-shell"
fi
source "$GATE_TEST_ROOT/fake-lib.sh"
write_fake_helpers nix "$@"
if [[ ${GATE_FAULT-} == interrupted-nix ]]; then
    python3 "$GATE_TEST_ROOT/worker.py" nix &
    until [[ -e $GATE_TEST_ROOT/nix-release ]]; do sleep .05; done
fi
if [[ -n ${GATE_TEST_REMOTE-} ]]; then printf '%s\n' "$PWD" "$@" >"$GATE_TEST_ROOT/nix-stage.txt"; fi
[[ $# -ge 4 && $1 == develop && $3 == --command ]] || exit 99
shift 3
if [[ ${GATE_FAULT-} == truncated-export ]]; then
    rc=0
    "$@" || rc=$?
    [[ $rc == 1 ]] || exit 99
    # Keep one run-owned descendant alive after the stage completes.
    python3 - "$root" </dev/null >/dev/null 2>&1 <<'PY_LINGER' &
from pathlib import Path
import sys
import time

root = Path(sys.argv[1])
(root / 'linger.ready').touch()
deadline = time.monotonic() + 120
while not (root / 'linger.release').exists() and time.monotonic() < deadline:
    time.sleep(.05)
(root / 'linger.done').touch()
PY_LINGER
    exit "$rc"
fi
exec "$@"
FAKE_NIX
: >"$t/ss.answer"

cp -- "$here/tests/fixtures/adb.py" "$fakes/adb"
chmod +x "$fakes/"* "$repo/gradlew" "$repo/tools/emulator/git-servers.sh"
fixture_git=(env -i PATH="$PATH" HOME="$HOME" LC_ALL=C GIT_CONFIG_NOSYSTEM=1
    GIT_CONFIG_GLOBAL=/dev/null GIT_CEILING_DIRECTORIES="$t" GIT_TERMINAL_PROMPT=0
    GIT_NO_REPLACE_OBJECTS=1 git -C "$repo")
"${fixture_git[@]}" init -q --template=
"${fixture_git[@]}" add -- README.md tools/emulator gradlew gradle/libs.versions.toml
"${fixture_git[@]}" -c user.name=Gate -c user.email=gate@example.invalid commit -qm 'Synthetic gate checkout'

# Task 8's real script is sourced only for the two pure text helpers.
# shellcheck source=tools/emulator/git-servers.sh
WPISNIK_GIT_SERVERS_LIB=1 source "$here/git-servers.sh"
check=11
S=$t/state
config=$(sshd_config_text "$S" 18700)
expect_result listen-address 0 'ListenAddress 127.0.0.1' grep '^ListenAddress' <<<"$config"
expect_result no-password-auth 0 'PasswordAuthentication no' grep '^PasswordAuthentication' <<<"$config"
expect_result disable-forwarding 0 'DisableForwarding yes' grep '^DisableForwarding' <<<"$config"
expect_result forced-command 0 "restrict,command=\"$S/sshd/git-ssh-gate\" ssh-ed25519 AAAA" authorize_line "$S" 'ssh-ed25519 AAAA'
# shellcheck source=/dev/null
WPISNIK_GATE_LIB=1 source "$repo/tools/emulator/run-device-gate.sh"
ARTIFACTS=(debug=devicetest-debug.apk release=devicetest-release.apk probe=gateprobe-debug.apk app=app-release-unsigned.apk mapping=release-mapping.txt)
app=pl.rycerz.wpisnik.devicetest
probe=pl.rycerz.wpisnik.gateprobe
# shellcheck disable=SC2034 # Consumed by the library in the fake checkout.
INSTALLS=("debug=$app" "release=$app" "probe=$probe")
# shellcheck disable=SC2034
SERIAL=fake-serial RUN_ID=r1 OUT=$t/out APKS=$t/apks IMAGE=newest WANT_SDK=37 HOSTADDR=10.0.2.2
mkdir "$APKS"
for artifact in "${ARTIFACTS[@]}"; do printf 'synthetic %s\n' "${artifact#*=}" >"$APKS/${artifact#*=}"; done

dev=$t/device
fresh_device() {
    local path
    for path in "$dev" "$OUT"; do if [[ -d $path ]]; then find "$path" -depth -delete; fi; done
    mkdir -p "$dev/fixtures" "$OUT"
    : >"$t/adb.calls"
    : >"$t/sequence.calls"
    : >"$t/git-servers.calls"
    : >"$t/timeout.calls"
}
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

# Write records separately for the live tag stream, the final dump and DONE.
# DONE has its own delay. A late diagnostic is visible only after force-stop.
make_phase() {
    local label=$1 kind=$2 pid=$3 mode=${4:-good} build=${5:-debug} f n text total=17 pub=$key
    local nonce=$RUN_ID-$build-$label
    f=$dev/fixtures/$nonce
    mkdir "$f"
    if [[ $label == *2 || $mode == different-key ]]; then pub='ssh-ed25519 ZWZnaA=='; fi
    case $mode in
        crash-before|no-start)
            if [[ $mode == crash-before ]]; then crash_entry "$(crash_lines "$pid")" "$pid" >"$f/crash"; fi
            return 0
            ;;
        old-done) printf '3\n' >"$f/delay" ;;
        late-done) printf '4\n' >"$f/delay" ;;
    esac
    record "WPISNIK-START $kind pid=$pid nonce=$nonce" WpisnikCheck "$pid" >"$f/dump"
    if [[ $mode == second-start ]]; then record "WPISNIK-START $kind pid=$pid nonce=$nonce" WpisnikCheck "$pid" >>"$f/dump"; fi
    if [[ $mode == crash ]]; then
        cp "$f/dump" "$f/tag"
        crash_block "$pid" >>"$f/dump"
        return 0
    fi
    printf '%s\n' "$pid" >"$f/pid"
    record "WPISNIK-PUBKEY $pub synthetic-comment" WpisnikCheck "$pid" >>"$f/dump"
    if [[ $kind == keygen ]]; then
        total=1
        record 'WPISNIK-CHECK 1 PASS keygen: synthetic' WpisnikCheck "$pid" >>"$f/dump"
    else
        for n in "${!run_names[@]}"; do
            if [[ $mode == partial ]]; then break; fi
            text="$((n + 1)) PASS ${run_names[n]}"
            if [[ ( $mode == fail || $mode == fail-hang ) && $n == 6 ]]; then text="7 FAIL ${run_names[n]}"; fi
            record "WPISNIK-CHECK $text: synthetic" WpisnikCheck "$pid"
        done >>"$f/dump"
    fi
    {
        if [[ $mode == old-done ]]; then record 'WPISNIK-DONE 17/17' WpisnikCheck 1999; fi
        cat "$f/dump"
    } >"$f/tag"
    case $mode in
        no-done|partial|fail-hang) ;;
        *) record "WPISNIK-DONE $total/$total" WpisnikCheck "$pid" >"$f/done" ;;
    esac
    case $mode in
        late) record 'java.lang.NoSuchMethodError: x' Runtime "$pid" E >"$f/late" ;;
        late-start) record "WPISNIK-START $kind pid=4343 nonce=$nonce" WpisnikCheck 4343 >"$f/late" ;;
        late-foreign-start) record "WPISNIK-START $kind pid=4343 nonce=other-$nonce" WpisnikCheck 4343 >"$f/late" ;;
    esac
}

crash_lines() {
    printf '%s\n' 'FATAL EXCEPTION: main' "Process: $app, PID: $1" \
        'java.lang.IllegalStateException: synthetic' '    at synthetic.Example.run(Example.java:1)'
}

crash_block() {
    local line
    while IFS= read -r line; do record "$line" AndroidRuntime "$1" E; done < <(crash_lines "$1")
}

# One fixture line is one platform entry, even when its message spans lines.
crash_entry() {
    python3 -c 'import json, sys; print(json.dumps(sys.argv[1:]))' \
        "$1" "${2:-4242}" "${3:-AndroidRuntime}" "${4:-E}" "${5:-4244}" "${6:-123}"
}

make_probe() {
    local mode=${1:-denied} nonce=$RUN_ID-debug-probe f
    f=$dev/fixtures/$nonce
    mkdir "$f"
    {
        record "WPISNIK-PROBE start pid=3001 uid=10124 nonce=$nonce" WpisnikProbe 3001
        if [[ $mode == started ]]; then
            record 'WPISNIK-PROBE started' WpisnikProbe 3001
        else
            record "WPISNIK-PROBE denied Permission Denial: starting $app/.CheckActivity requires android.permission.DUMP" WpisnikProbe 3001
        fi
    } >"$f/tag"
    if [[ $mode == unexpected-start ]]; then
        printf '1\n' >"$f/delay"
        record "WPISNIK-START run pid=3011 nonce=$nonce" WpisnikCheck 3011 >"$f/done"
    fi
}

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

make_build() {
    local fault=${1:-good} p1=4001 p2=4002 fault1=good build=${2:-debug}
    if [[ $fault == same-process ]]; then p2=$p1; fi
    case $fault in fail|different-key) fault1=$fault ;; esac
    make_phase keygen1 keygen "$p1" good "$build"
    make_phase run1 run "$p2" "$fault1" "$build"
    make_phase keygen2 keygen 4003 good "$build"
    make_phase run2 run 4004 good "$build"
    if [[ $build == debug ]]; then
        case $fault in started|unexpected-start) make_probe "$fault" ;; *) make_probe ;; esac
    fi
}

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
