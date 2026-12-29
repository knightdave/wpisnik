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
unset PYTHONOPTIMIZE GATE_TEST_REMOTE GATE_FAULT GATE_TEST_PIXEL
cp "$here/run-device-gate.sh" "$scanner" "$here/supervise.py" "$repo/tools/emulator/"
cp "$here/gate-process.py" "$here/check-photos.py" "$here/check-delivery.py" "$here/check-access.py" "$repo/tools/emulator/"
mkdir "$repo/tools/emulator/lib"
cp "$here/lib/device.sh" "$here/lib/delivery.sh" "$here/lib/evidence.sh" "$repo/tools/emulator/lib/"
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
    if [[ ${GATE_FAULT-} == build ]]; then echo 'synthetic build failure'; exit 1; fi
    if [[ ${GATE_FAULT-} == interrupted-build || ${GATE_FAULT-} == lost-worker-proof ]]; then
        python3 "$GATE_TEST_ROOT/worker.py" build &
        while :; do sleep .1; done
    fi
fi
for path in devicetest/build/outputs/apk/debug/devicetest-debug.apk \
    devicetest/build/outputs/apk/release/devicetest-release.apk \
    devicetest/build/outputs/apk/androidTest/debug/devicetest-debug-androidTest.apk \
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
# shellcheck source=/dev/null
source "$repo/tools/emulator/run-device-gate.sh"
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
