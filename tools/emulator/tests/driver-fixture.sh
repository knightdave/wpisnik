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
    declare -px GATE_TEST_ROOT GATE_TEST_REMOTE GATE_FAULT ANDROID_HOME GATE_TEST_PGREP GATE_TEST_SS REAL_TIMEOUT >"$t/fake-dev-shell"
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
    printf '%s\n' SHA256SUMS "$@" provenance.txt | cmp -s -- - <(find "$evidence" -mindepth 1 -maxdepth 1 -printf '%f\n' | sort) ||
        fail_case short-evidence-contents
}

stale=20001201-010203-dead
