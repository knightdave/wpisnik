#!/usr/bin/env bash
# Synthetic device and fixture processes; their fixed ports exist only in this test netns.
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
if [[ ${1-} != --in-test-net ]]; then
    # Single-UID user namespaces display host root as the overflow UID.
    # Preserve the identity of root-owned ancestors for the synthetic remote.
    root_dirs=''
    ancestor=$(realpath -e -- "$HOME")
    while :; do
        if [[ $(stat -c '%u' -- "$ancestor") == 0 ]]; then
            root_dirs+=" $(stat -c '%d:%i' -- "$ancestor")"
        fi
        [[ $ancestor != / ]] || break
        ancestor=$(dirname -- "$ancestor")
    done
    export GATE_TEST_ROOT_DIRS="$root_dirs " GATE_TEST_PARENT_NET
    GATE_TEST_PARENT_NET=$(readlink /proc/self/ns/net)
    # shellcheck disable=SC2016 # Expanded inside the test namespace.
    exec unshare --user --map-current-user --keep-caps --net bash -c '
        [[ $(readlink /proc/self/ns/net) != "$2" ]] || exit 99
        ip link set lo up || exit 99
        exec bash "$1" --in-test-net
    ' bash "$here/run-device-gate-selftest.sh" "$(readlink /proc/self/ns/net)"
fi
[[ -n ${GATE_TEST_PARENT_NET-} && $(readlink /proc/self/ns/net) != "$GATE_TEST_PARENT_NET" ]] || exit 99
export LC_ALL=C
scanner=$here/scan-log.sh
mkdir -p "$HOME/tmp"
t=$(mktemp -d "$HOME/tmp/wpisnik-gate-selftest.XXXXXX")
trap 'find "$t" -depth -delete' EXIT
export HOME=$t/home
mkdir "$HOME"
# shellcheck source=tools/emulator/scan-log.sh
WPISNIK_SCAN_LIB=1 source "$scanner"

nonce=r1-debug-run1
# Not an actual SSH key: only its record syntax matters here.
key='ssh-ed25519 YWJjZA=='
key_record="WPISNIK-PUBKEY $key synthetic-comment"
literal=$(grep -E '^[[:space:]]+val RUN_NAMES: List<String> = listOf\("[a-z0-9-]+"(, "[a-z0-9-]+")*\)$' \
    "$here/../../devicetest/src/main/kotlin/pl/rycerz/wpisnik/devicetest/DeviceChecks.kt")
names=${literal#*listOf(}
names=${names%)}
names=${names//\"/}
names=${names//,/}
read -r -a run_names <<<"$names"

record() {
    local message=$1 tag=${2:-WpisnikCheck} pid=${3:-4242} level=${4:-I} tid=${5:-4244} millis=${6:-123}
    printf '12-03 14:15:16.%s %5s %5s %s %-12s: %s\n' "$millis" "$pid" "$tid" "$level" "$tag" "$message"
}

start() {
    record "WPISNIK-START $1 pid=${2:-4242} nonce=${3:-$nonce}"
}

# Replace one numbered check (or omit it with an empty replacement).
run_checks() {
    local substitute=${1:-0} n
    for n in "${!run_names[@]}"; do
        if ((n + 1 == substitute)); then
            if [[ -n $2 ]]; then record "$2"; fi
        else
            record "WPISNIK-CHECK $((n + 1)) PASS ${run_names[n]}: synthetic"
        fi
    done
}

run_body() {
    printf '%s\n' '--------- beginning of main'
    record 'process starting' AndroidRuntime
    start run
    record "$key_record"
    run_checks "$@"
}

failed=0
check_failed=0
fail_case() {
    printf 'FAIL %s %s\n' "$check" "$1"
    failed=1 check_failed=1
}

finish_check() {
    if [[ $check_failed == 0 ]]; then printf 'ok %s\n' "$check"; fi
    check_failed=0
}

expect_result() {
    local label=$1 status=$2 pattern=$3 actual rc=0
    shift 3
    actual=$("$@") || rc=$?
    # shellcheck disable=SC2053 # detail-bearing outcomes are checked by prefix
    if [[ $rc != "$status" || $actual != $pattern || $actual == *$'\n'* ]]; then
        fail_case "$label (expected $status [$pattern], got $rc [$actual])"
    fi
}

expect_scan() {
    expect_result "$1" "$2" "$3" "$scanner" "$4" "${5:-run}" "$nonce"
}

check=1
{ run_body; record 'WPISNIK-DONE 17/17'; record 'normal shutdown' Runtime
  printf '%s\n' 'FATAL EXCEPTION: not a threadtime record'; } >"$t/run"
expect_scan clean-run 0 PASS "$t/run"
expect_result run-names 0 "$names" scan_run_names
finish_check

check=2
{ start keygen; record "$key_record"; record 'WPISNIK-CHECK 1 PASS keygen: synthetic'; record 'WPISNIK-DONE 1/1'; } >"$t/keygen"
expect_scan clean-keygen 0 PASS "$t/keygen" keygen
expect_result public-key 0 "$key" pubkey_from_log "$t/keygen"
{ start keygen; record 'WPISNIK-CHECK 1 PASS keygen: synthetic'; record 'WPISNIK-DONE 1/1'; } >"$t/no-key"
{ start keygen; record "$key_record"; record "WPISNIK-PUBKEY $key"; record 'WPISNIK-CHECK 1 PASS keygen: synthetic'; record 'WPISNIK-DONE 1/1'; } >"$t/two-keys"
for fixture in no-key two-keys; do
    expect_scan "$fixture" 2 'HARNESS_ERROR pubkey' "$t/$fixture" keygen
    expect_result "helper-$fixture" 1 '' pubkey_from_log "$t/$fixture"
done
# An unparsed line and another tag cannot supply a public key.
{ printf '%s\n' "$key_record"; record "$key_record" OtherTag; } >"$t/not-a-key-record"
expect_result helper-record-scope 1 '' pubkey_from_log "$t/not-a-key-record"
{ record "$key_record"; record 'WPISNIK-PUBKEY invalid'; } >"$t/mixed-keys"
expect_result helper-mixed-keys 1 '' pubkey_from_log "$t/mixed-keys"
finish_check

check=3
{ run_body 7 'WPISNIK-CHECK 7 FAIL http-no-filter: synthetic'; record 'WPISNIK-DONE 16/17'; } >"$t/fail"
expect_scan failed-check 1 'CHECK_FAILED check 7 http-no-filter' "$t/fail"
# A phase configuration refusal is a well-formed failure despite check 0.
{ start run; record 'WPISNIK-CHECK 0 FAIL config: synthetic'; } >"$t/config-fail"
expect_scan configuration-refusal 1 'CHECK_FAILED check 0 config' "$t/config-fail"
finish_check

check=4
for message in \
    'WPISNIK-TRACE 16 java.lang.NoClassDefFoundError: javax/security/auth/login/FailedLoginException' \
    'java.lang.NoSuchMethodError: ByteArrayInputStream.readNBytes' \
    'java.lang.NoSuchFieldError: missing' \
    'java.lang.VerifyError: bad bytecode'; do
    { start run; record "$message"; } >"$t/case"
    expect_scan "$message" 1 "CHECK_FAILED linkage $message" "$t/case"
done
# A later diagnostic outranks a FAIL; order is by rule, not record position.
linkage='java.lang.NoSuchFieldError: missing'
{ start run; record 'WPISNIK-CHECK 7 FAIL http-no-filter: synthetic'; record "$linkage" Runtime; } >"$t/case"
expect_scan linkage-before-fail 1 "CHECK_FAILED linkage $linkage" "$t/case"
finish_check

check=5
for message in \
    'Accessing hidden method Ljava/nio/ByteBuffer;->flip()Ljava/nio/ByteBuffer; (unsupported, reflection, allowed)' \
    'hiddenapi: Accessing hidden method Ljava/nio/ByteBuffer;->flip()Ljava/nio/ByteBuffer; (runtime_flags=0, domain=core-platform, api=unsupported) from Lorg/eclipse/jgit/x; (domain=app) using reflection: allowed' \
    'unsupported hidden API call'; do
    { start run; record "$message" Runtime 4242 W; } >"$t/case"
    expect_scan "$message" 1 "CHECK_FAILED hidden-api $message" "$t/case"
done
message='WPISNIK-NONSDK synthetic violation'
{ start run; record 'WPISNIK-CHECK 7 FAIL http-no-filter: synthetic'; record "$message"; } >"$t/case"
expect_scan nonsdk-before-fail 1 "CHECK_FAILED nonsdk $message" "$t/case"
message='WPISNIK-NONSDK notification delivered after listener shutdown'
{ run_body; record 'WPISNIK-DONE 17/17'; record "$message"; } >"$t/case"
expect_scan late-nonsdk 1 "CHECK_FAILED nonsdk $message" "$t/case"
message='hiddenapi: synthetic diagnostic'
{ start run; record 'WPISNIK-NONSDK synthetic violation'; record "$message" Runtime; } >"$t/case"
expect_scan hidden-before-nonsdk 1 "CHECK_FAILED hidden-api $message" "$t/case"
record "$linkage" Runtime >>"$t/case"
expect_scan linkage-before-hidden 1 "CHECK_FAILED linkage $linkage" "$t/case"
finish_check

check=6
{ start run; record 'FATAL EXCEPTION: main' AndroidRuntime 4242 E
  record 'Process: pl.rycerz.wpisnik.devicetest, PID: 4242' AndroidRuntime 4242 E; } >"$t/crash"
expect_scan early-crash 1 'CHECK_FAILED crash' "$t/crash"
{ start run; record "$linkage" Runtime; record 'FATAL EXCEPTION: main' AndroidRuntime 4242 E; } >"$t/case"
expect_scan crash-before-linkage 1 'CHECK_FAILED crash' "$t/case"
finish_check

check=7
run_body >"$t/no-done"
expect_scan missing-done 2 'HARNESS_ERROR done *' "$t/no-done"
for done_line in 'WPISNIK-DONE 16/17' 'WPISNIK-DONE 17/18'; do
    { run_body; record "$done_line"; } >"$t/case"
    expect_scan "$done_line" 2 'HARNESS_ERROR done *' "$t/case"
done
{ run_body; record 'WPISNIK-DONE 17/17'; record 'WPISNIK-DONE 17/17'; } >"$t/case"
expect_scan two-done 2 'HARNESS_ERROR done *' "$t/case"
{ start run; run_checks; record 'WPISNIK-DONE 17/17'; record "$key_record"; } >"$t/case"
expect_scan pubkey-after-done 2 'HARNESS_ERROR done *' "$t/case"
finish_check

check=8
message='WPISNIK-CHECK 4 OK ssh-hostkey-mismatch: x'
run_body 4 "$message" >"$t/case"
expect_scan malformed-check 2 "HARNESS_ERROR malformed $message" "$t/case"
for message in 'WPISNIK-UNKNOWN x' 'WPISNIK-TRACE 1' 'WPISNIK-DONE 17/17 trailing' \
    'WPISNIK-PUBKEY ssh-ed25519 YWJjZA=== synthetic-comment'; do
    { run_body; record "$message"; } >"$t/case"
    expect_scan "$message" 2 "HARNESS_ERROR malformed $message" "$t/case"
done
{ run_body 7 ''; record 'WPISNIK-DONE 16/17'; } >"$t/case"
expect_scan missing-check 2 'HARNESS_ERROR checks *' "$t/case"
{ run_body; record 'WPISNIK-CHECK 7 PASS http-no-filter: twice'; record 'WPISNIK-DONE 18/18'; } >"$t/case"
expect_scan duplicate-check 2 'HARNESS_ERROR checks *' "$t/case"
{ run_body 7 'WPISNIK-CHECK 7 PASS stale: wrong name'; record 'WPISNIK-DONE 17/17'; } >"$t/case"
expect_scan misnamed-check 2 'HARNESS_ERROR checks *' "$t/case"
{ run_body; record 'WPISNIK-CHECK 18 PASS no-non-sdk-api: out of range'; record 'WPISNIK-DONE 18/18'; } >"$t/case"
expect_scan out-of-range-check 2 'HARNESS_ERROR checks *' "$t/case"
expect_scan keygen-as-run 2 'HARNESS_ERROR start' "$t/keygen"
finish_check

check=9
record 'no phase record' Runtime >"$t/case"
expect_scan missing-start 2 'HARNESS_ERROR start' "$t/case"
start run 4242 r0-debug-run1 >"$t/case"
expect_scan wrong-nonce 2 'HARNESS_ERROR start' "$t/case"
start keygen >"$t/case"
expect_scan wrong-phase 2 'HARNESS_ERROR start' "$t/case"
start run 4243 >"$t/case"
expect_scan pid-mismatch 2 'HARNESS_ERROR start' "$t/case"
{ start run; start run 4242 r0-debug-run1; } >"$t/case"
expect_scan second-start 2 'HARNESS_ERROR start' "$t/case"
{ start run; record "WPISNIK-START run pid=4242 nonce=$nonce" Runtime; } >"$t/case"
expect_scan second-start-other-tag 2 'HARNESS_ERROR start' "$t/case"
{ record 'WPISNIK-CHECK 1 PASS key-after-restart: x'; start run; } >"$t/case"
expect_scan check-before-start 2 'HARNESS_ERROR start' "$t/case"
{ start run; record 'unexpected line' WpisnikCheck 4243; } >"$t/case"
expect_scan foreign-pid 2 'HARNESS_ERROR foreign-pid 4243' "$t/case"
{ start run; record 'FATAL EXCEPTION: main' AndroidRuntime 4243 E; } >"$t/case"
expect_scan foreign-crash 2 'HARNESS_ERROR foreign-pid 4243' "$t/case"
: >"$t/empty"
expect_scan empty 2 'HARNESS_ERROR no-log' "$t/empty"
printf '%s\n' '--------- beginning of main' 'FATAL EXCEPTION: not a threadtime record' >"$t/no-records"
expect_scan no-records 2 'HARNESS_ERROR no-log' "$t/no-records"
expect_scan missing-log 2 'HARNESS_ERROR no-log' "$t/missing-log"
cp "$t/run" "$t/unreadable"
chmod 000 "$t/unreadable"
# A privileged caller may still have read access.
if [[ ! -r $t/unreadable ]]; then
    expect_scan unreadable-log 2 'HARNESS_ERROR read' "$t/unreadable"
    expect_result helper-unreadable 1 '' pubkey_from_log "$t/unreadable"
fi
finish_check

check=10
expect_result pass-exit 0 '' outcome_exit PASS
expect_result failed-exit 1 '' outcome_exit 'CHECK_FAILED x'
expect_result harness-exit 2 '' outcome_exit 'HARNESS_ERROR y'
# The driver can inherit the library flag when it launches a separate scanner.
expect_result inherited-pass 0 PASS env WPISNIK_SCAN_LIB=1 "$scanner" "$t/run" run "$nonce"
expect_result inherited-fail 1 'CHECK_FAILED check 7 http-no-filter' env WPISNIK_SCAN_LIB=1 "$scanner" "$t/fail" run "$nonce"
expect_result inherited-no-log 2 'HARNESS_ERROR no-log' env WPISNIK_SCAN_LIB=1 "$scanner" "$t/missing-log" run "$nonce"
# shellcheck disable=SC2329 # expect_result invokes its command argument.
with_broken_parser() (
    awk() { return 73; }
    scan_log "$@"
)
expect_result broken-parser 2 'HARNESS_ERROR parser' with_broken_parser "$t/run" run "$nonce"
# shellcheck disable=SC2016 # the child shell expands its own variables
source_test='
    before=$(set -o)
    traps=$(trap -p)
    cwd=$PWD home=$HOME
    # Nonempty positional args: sourcing must not dispatch the CLI or exit.
    WPISNIK_SCAN_LIB=1 source "${1:-$0}" missing run nonce
    [[ $(set -o) == "$before" && $(trap -p) == "$traps" && $PWD == "$cwd" && $HOME == "$home" ]] &&
        declare -F pubkey_from_log outcome_exit >/dev/null && printf "sourced\n"
'
expect_result source-only 0 sourced bash -c "$source_test" bash "$scanner"
expect_result source-as-zero 0 sourced bash -c "$source_test" "$scanner"
finish_check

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
if [[ -f $here/gate-process.py ]]; then cp "$here/gate-process.py" "$repo/tools/emulator/"; fi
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

cat >"$repo/tools/emulator/git-servers.sh" <<'FAKE_SERVERS'
#!/usr/bin/env bash
set -euo pipefail
source "$GATE_TEST_ROOT/fake-lib.sh"
write_fake_helpers git-servers "$@"
case ${1-} in
    start)
        [[ $# == 4 && $3 =~ ^187[0-3][0-9]$ && $4 =~ ^187[0-3][0-9]$ && $3 != "$4" ]] || exit 1
        if [[ ${GATE_FAULT-} == pixel-start-refused ]]; then
            printf '%s\n' 'START refused-before-state'
            exit 1
        fi
        write_fixture_env "$2" "$3" "$4"
        mkdir -p "$2/sshd"
        printf 'synthetic sshd log\n' >"$2/sshd/sshd.log"
        printf 'synthetic http log\n' >"$2/http.log"
        if [[ -n ${GATE_TEST_PIXEL-} ]]; then
            if [[ ${GATE_FAULT-} == pixel-term-ports ]]; then
                cat >>"$2/env" <<'ENV_SIGNAL'
if [[ ! -e $GATE_TEST_ROOT/ports-read ]]; then
    touch "$GATE_TEST_ROOT/ports-read" && kill -TERM "$GATE_TEST_PIXEL_DRIVER" || return 1
fi
ENV_SIGNAL
            fi
            if [[ ${GATE_FAULT-} == pixel-partial-state ]]; then
                rm -f -- "$2/env"
                exit 1
            fi
            if [[ ${GATE_FAULT-} == pixel-lost-state ]]; then
                mv -- "$2" "$2.moved"
                exit 1
            fi
            {
                printf '%s\n' 'synthetic password !' 'c3ludGhldGljCg=='
                printf '%s' 'synthetic password !' | base64
            } >>"$2/http.log"
        fi
        if [[ -n ${GATE_TEST_REMOTE-} ]]; then
            : >"$2/.wpisnik-servers"
            printf '%s\n' "$3" >"$2/ssh-port"
            {
                printf '%s\n' 'synthetic password !' 'c3ludGhldGljCg=='
                printf '%s' 'synthetic password !' | base64
            } >>"$2/http.log"
            # A complete filename must be passed as one argument; a newline
            # filename cannot be represented by evidence_files at all.
            printf 'synthetic evidence\n' >"$2/../out/newest-debug-extra line.txt"
            case ${GATE_FAULT-} in
                servers) : >"$2/left-sshd" ;;
                ports) printf 'LISTEN 0 1 127.0.0.1:%s 0.0.0.0:*\n' "$3" >"$GATE_TEST_ROOT/ss.after" ;;
                newline) touch -- "$2/../out/"$'newest-debug-bad\nname.txt' ;;
                linked-log)
                    mv -- "$2/sshd" "$GATE_TEST_ROOT/foreign-log"
                    ln -s -- "$GATE_TEST_ROOT/foreign-log" "$2/sshd" ;;
                partial) rm -f -- "$2/env"; exit 1 ;;
                good)
                    python3 "$GATE_TEST_ROOT/worker.py" service &
                    for ((j=0; j<100; j++)); do
                        [[ ! -s $GATE_TEST_ROOT/service.worker ]] || break
                        sleep .01
                    done
                    [[ -s $GATE_TEST_ROOT/service.worker ]] ;;
                interrupted-fixture)
                    python3 "$GATE_TEST_ROOT/worker.py" fixture &
                    python3 "$GATE_TEST_ROOT/worker.py" service &
                    while :; do sleep .1; done ;;
            esac
        fi
        ;;
    authorize) [[ ! -e $GATE_TEST_ROOT/device/refuse-authorization ]] || exit 1 ;;
    reset) [[ ! -e $GATE_TEST_ROOT/device/refuse-reset ]] || exit 1 ;;
    stop)
        if [[ ${GATE_FAULT-} == stalled-stop ]]; then
            : >"$GATE_TEST_ROOT/teardown.ready"
            while :; do sleep .1; done
        fi
        if [[ ${GATE_FAULT-} == late-interrupt ]]; then
            touch "$GATE_TEST_ROOT/teardown.ready"
            for ((i=0; i<300; i++)); do
                [[ ! -e $GATE_TEST_ROOT/teardown.ready ]] && break
                sleep .1
            done
            [[ ! -e $GATE_TEST_ROOT/teardown.ready ]] || exit 1
        fi
        if [[ -f $2/left-sshd ]]; then printf 'LEFT sshd\n'; exit 1; fi
        case ${GATE_FAULT-} in
            good)
                python3 "$GATE_TEST_ROOT/worker.py" stop-service
                printf 'fixture teardown diagnostic\n' >&2
                printf 'STOPPED fixture\n'
                ;;
            bad-stop-record) printf 'STOPPED\n\n' ;;
            pixel-scope)
                printf 'fixture teardown diagnostic\n' >&2
                printf 'STOPPED fixture\n' ;;
            pixel-wrong-steps) sed -i '1s/debug-install/debug-reset/' "$2/../out/summary.txt"; printf 'STOPPED fixture\n' ;;
            pixel-missing-digest) printf 'INSTALLED_debug=-\n' >>"$2/../out/.measured"; printf 'STOPPED fixture\n' ;;
            pixel-missing-log) rm -f -- "$2/http.log"; printf 'STOPPED fixture\n' ;;
            pixel-servers-left) printf 'LEFT sshd\n' ;; # Even with a zero exit, not a proof.
            interrupted-fixture)
                python3 "$GATE_TEST_ROOT/worker.py" stop-service
                printf 'STOPPED\n' ;;
            *) printf 'STOPPED\n' ;;
        esac
        ;;
    *) exit 99 ;;
esac
FAKE_SERVERS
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

cat >"$fakes/adb" <<'FAKE_ADB'
#!/usr/bin/env python3
import hashlib
import json
import os
import re
import shlex
import signal
import socket
import struct
import subprocess
import sys
import time
from pathlib import Path

root = Path(os.environ['GATE_TEST_ROOT'])
dev = root / 'device'
args = sys.argv[1:]

def append(file, *fields):
    with file.open('a') as f:
        f.write('\n'.join((*fields, '---', '')))

def event(*fields):
    append(root / 'sequence.calls', *fields)

append(root / 'adb.calls', *args)
event(*args)
serial = 'fake-serial'
if os.environ.get('GATE_TEST_REMOTE'):
    serial = 'emulator-5554'
    if args == ['-P', '5037', 'nodaemon', 'server'] or (args[:1] == ['-L'] and args[2:] == ['nodaemon', 'server']):
        ready_file = root / 'adb.ready'
        listener = socket.socket(fileno=int(args[1].removeprefix('acceptfd:'))) if args[0] == '-L' else None
        def stop(*_):
            ready_file.unlink(missing_ok=True)
            sys.exit(0)
        signal.signal(signal.SIGTERM, stop)
        ready_file.write_text(str(os.getpid()))
        transport = None
        while True:
            if listener is not None and transport is None:
                try:
                    transport = socket.create_connection(('127.0.0.1', 5555), timeout=.1)
                except OSError:
                    pass
            time.sleep(.05)
    protected = args[:4] == ['-H', '127.0.0.1', '-P', '5037']
    if protected:
        args = args[4:]
    if args in (['devices'], ['devices', '-l']):
        print('List of devices attached')
        if (root / 'emulator.ready').exists() and not (root / 'hold-emulator').exists():
            desc = ' product:test model:test device:test transport_id:73' if args[-1] == '-l' else ''
            print(f'{serial}\tdevice{desc}')
        sys.exit(0)
    if args == ['-s', serial, 'emu', 'avd', 'name']:
        name = (root / 'emulator.name').read_text().strip()
        print('wpisnik-gate-foreign' if (root / 'driver-fault').read_text().strip() == 'foreign-avd' else name)
        sys.exit(0)
    if protected:
        assert args[:2] == ['-t', '73'], args
        args[:2] = ['-s', serial]
if os.environ.get('GATE_TEST_PIXEL'):
    serial = 'PX1'
    if args == ['devices']:
        print((dev / 'devices').read_text(), end='')
        sys.exit(0)
assert len(args) >= 3 and args[:2] == ['-s', serial], args
args = args[2:]
app = 'pl.rycerz.wpisnik.devicetest'
probe = 'pl.rycerz.wpisnik.gateprobe'
other = 'org.example.foreign'
uids = {app: '10123', probe: '10124' if not (dev / 'same-uid').exists() else '10123'}

def read(name, default=''):
    p = dev / name
    return p.read_text() if p.exists() else default

def put(name, value=''):
    (dev / name).write_text(value)

def exists(name):
    return (dev / name).exists()

def remove(name):
    (dev / name).unlink(missing_ok=True)

def offline():
    sys.exit('error: device offline')

def base(package):
    return f'/data/app/~~Ab_c-d==/{package}-Xy_Z==/base.apk'

def active():
    data = read('active')
    return json.loads(data) if data else None

def phase_data(a, name):
    return read(f'fixtures/{a["nonce"]}/{name}') if a else ''

def ready(a):
    return time.monotonic() - a['launched'] >= float(phase_data(a, 'delay') or '0')

def crash_dump():
    assert args[1:4] == ['-d', '-b', 'crash'], args
    tail = ['-T', '12-03 14:15:16.000', f'--uid={uids[app]}', '*:V']
    binary = args[4:] == ['-B', *tail]
    # The same entry fixtures feed the old text transport for the red run.
    assert binary or args[4:] == ['-v', 'threadtime', *tail], args
    if exists('refuse-crash-uid'):
        sys.exit('logcat: unrecognised --uid option')
    a = active()
    records = read('old-crash') + phase_data(a, 'crash')
    if a and exists('late-first-start') and time.monotonic() - a['launched'] >= 4:
        records += phase_data(a, 'late-crash')
    if not binary:
        for entry in records.splitlines():
            message, pid, tag, level, tid, millis = json.loads(entry)
            logcat_write(''.join(f'12-03 14:15:16.{millis} {pid:>5} {tid:>5} {level} {tag:<12}: {line}\n'
                                 for line in message.split('\n')))
        return
    def frame(message, pid, tag, level, tid, millis, *, uid=int(uids[app]), lid=4):
        data = bytes([2 + 'VDIWEF'.index(level)]) + tag.encode() + b'\0' + message.encode() + b'\0'
        return struct.pack('<HHiIIIII', len(data), 28, int(pid), int(tid),
                           1796307316, int(millis) * 1_000_000, lid, uid) + data
    for entry in records.splitlines():
        sys.stdout.buffer.write(frame(*json.loads(entry)))
    fault = phase_data(a, 'crash-fault') or read('prelaunch-crash-fault')
    if fault:
        sample = ('extra', '4242', 'AndroidRuntime', 'E', '4244', '123')
        if fault == 'exit':
            sys.exit('logcat: synthetic nonzero exit after complete frames')
        bad = {
            'header': frame(*sample)[:27],
            'payload': frame(*sample)[:-1],
            'terminator': frame(*sample)[:-1] + b'x',
            'uid': frame(*sample, uid=10124),
            'buffer': frame(*sample, lid=0),
        }
        sys.stdout.buffer.write(bad[fault])

def logcat_write(text, pid=None):
    if '-s' in args:
        filters = {'*': 'S'}
        specs = args[args.index('-s') + 1:]
    else:
        filters = {'*': 'V'}
        specs = ['*:V'] if '*:V' in args else os.environ.get('ANDROID_LOG_TAGS', '').split()
    filters.update(spec.split(':', 1) for spec in specs)
    priorities = 'VDIWEFS'
    for line in text.splitlines():
        match = re.match(r'^\S+ \S+ +([0-9]+) +[0-9]+ ([VDIWEF]) ([^:]+): ', line)
        if match:
            record_pid, priority, tag = match.groups()
            if (pid is None or pid == record_pid) and priorities.index(priority) >= priorities.index(filters.get(tag.strip(), filters['*'])):
                print(line)

if args[0] == 'reverse' and serial == 'PX1':
    if args == ['reverse', '--list']:
        if exists('reverse-list-fail'):
            offline()
        for path in sorted(dev.glob('reverse-tcp:*')):
            print(f'UsbFfs {path.name.removeprefix("reverse-")} {path.read_text()}')
    elif len(args) == 4 and args[1] == '--no-rebind':
        source, target = args[2:]
        assert re.fullmatch(r'tcp:187[0-3][0-9]', source) and source == target, args
        if exists('reverse-handoff'):
            for first in dev.glob('reverse-tcp:*'):
                first.write_text('tcp:19991')
                sys.exit('synthetic second reverse refused after first mapping was replaced')
        if exists('reverse-' + source) or (exists('reverse-second-fail') and any(dev.glob('reverse-tcp:*'))):
            sys.exit('synthetic reverse refused')
        put('reverse-' + source, target)
    elif len(args) == 3 and args[1] == '--remove':
        if exists('reverse-remove-fail'):
            sys.exit('synthetic remove refused')
        assert exists('reverse-' + args[2]), args
        remove('reverse-' + args[2])
    else:
        sys.exit('unrecognised fake reverse operation')
elif args[0] == 'install':
    assert len(args) == 3 and args[1] == '-t', args
    apk = Path(args[2])
    package = {'devicetest-debug.apk': app, 'devicetest-release.apk': app,
               'gateprobe-debug.apk': probe}[apk.name]
    if exists('install-fail'):
        sys.exit('Failure [synthetic]')
    put(package, '0\n')
    if exists('hold-pixel-install'):
        put('install-in-flight')
        for _ in range(500):
            if exists('release-pixel-install'):
                break
            time.sleep(.02)
        else:
            sys.exit('test did not release install')
    put(f'hash-{package}', hashlib.sha256(apk.read_bytes()).hexdigest())
    put('installed-build', apk.name.removeprefix('devicetest-').removesuffix('.apk'))
    if exists('install-partial'):
        sys.exit('Failure [synthetic partial install]')
    print('Success')
elif args[0] == 'uninstall':
    package = args[1]
    if not exists('uninstall-stays') and not (package == probe and exists('probe-uninstall-stays')):
        remove(package)
        put(f'uninstalled-{package}')
    print('Success')
elif args == ['logcat', '-G', '16M']:
    assert serial == 'emulator-5554'
elif args[0] == 'logcat':
    if 'ANDROID_LOG_TAGS' in os.environ:
        put('inherited-log-tags')
    assert '-c' not in args
    if '-b' in args:
        crash_dump()
    elif '-d' in args:
        if exists('offline-dump') or ('-s' in args and exists('offline-tag-dump')):
            offline()
        a = active()
        text = phase_data(a, 'dump') + (phase_data(a, 'done') if a and ready(a) else '')
        if exists('stopped'):
            text += phase_data(a, 'late')
        selector = next((arg[6:] for arg in args if arg.startswith('--pid=')), None)
        if selector and exists('slow-final-dump'):
            put('dump-in-progress')
            time.sleep(1)
        if '-s' in args:
            assert args[1:8] == ['-d', '-v', 'threadtime', '-T', '12-03 14:15:16.000', '-s', 'WpisnikCheck:I'], args
            assert selector is None and exists('stopped'), args
            if exists('empty-tag-dump'):
                text = ''
        logcat_write(text, selector)
    else:
        assert args[1:6] == ['-v', 'threadtime', '-T', '12-03 14:15:16.000', '-s'], args
        assert args[6:] in (['WpisnikCheck:I'], ['WpisnikProbe:I', 'WpisnikCheck:I']), args
        fault = root / 'driver-fault'
        if args[6:] == ['WpisnikCheck:I'] and fault.exists() and fault.read_text().strip() == 'interrupted-phase':
            subprocess.Popen([sys.executable, root / 'worker.py', 'phase'])
        while (a := active()) is None:
            time.sleep(.025)
        if exists('late-first-start'):
            time.sleep(3)
        logcat_write(phase_data(a, 'tag'))
        sys.stdout.flush()
        while not ready(a):
            time.sleep(.025)
        if done := phase_data(a, 'done'):
            event('tag-done', a['nonce'])
            logcat_write(done)
            sys.stdout.flush()
        while True:
            if exists('stream-error') or (exists('slow-final-dump') and exists('dump-in-progress')):
                sys.exit(124)
            time.sleep(.05)
elif args[0] == 'shell':
    assert len(args) == 2, args
    cmd = args[1]
    tokens = shlex.split(cmd)
    if cmd == "date +'%m-%d %H:%M:%S.000'":
        remove('active')
        remove('stopped')
        print('12-03 14:15:16.000')
    elif cmd == 'getprop ro.boot.qemu.avd_name' and serial == 'emulator-5554':
        fault = (root / 'driver-fault').read_text().strip()
        print('other-guest' if fault == 'foreign-guest' else (root / 'emulator.name').read_text().strip())
    elif cmd == 'getprop sys.boot_completed' and serial == 'emulator-5554':
        if (root / 'driver-fault').read_text().strip() == 'adb-replaced':
            pid = int((root / 'adb.ready').read_text())
            fd = os.pidfd_open(pid)
            try:
                signal.pidfd_send_signal(fd, signal.SIGTERM)
            finally:
                os.close(fd)
            (root / 'adb-lost').touch()
            for _ in range(100):
                if not (root / 'adb.ready').exists():
                    break
                time.sleep(.01)
            with socket.socket() as replacement:
                replacement.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                try:
                    replacement.bind(('127.0.0.1', 5037))
                except OSError:
                    pass
                else:
                    replacement.listen()
                    (root / 'adb-replacement-bound').touch()
        print('1')
    elif cmd == 'setprop log.tag.adbd S' and serial == 'emulator-5554':
        pass
    elif cmd in ('getprop ro.build.fingerprint', 'getprop ro.product.model') and serial in ('emulator-5554', 'PX1'):
        print('synthetic device')
    elif cmd == 'getprop ro.build.version.sdk':
        print(read('sdk', '37').strip())
    elif cmd == 'getprop ro.product.cpu.abi':
        print(read('abi', 'x86_64').strip())
    elif cmd.startswith('dumpsys package '):
        package = tokens[2].removesuffix(';')
        assert cmd in (f'dumpsys package {package}', f'dumpsys package {package}; echo dumpsys-exit=$?')
        if exists('query-offline'):
            offline()
        if not exists('query-empty'):
            if exists('query-unknown'):
                print("Can't find service: package")
            else:
                print('Packages:')
                print(f'  Package [{other}] (unrelated):')
                if exists(package):
                    print(f'  Package [{package}] (synthetic):')
                    for user in read(package).splitlines():
                        print(f'    User {user}: installed=true')
                    if package == probe and exists('probe-dump-permission'):
                        print('      android.permission.DUMP: granted=true, flags=[ USER_SET ]')
                print('Dexopt state:')
                if not exists(package):
                    print(f'  Unable to find package: {package}')
                else:
                    mode = read('dexopt', 'speed').strip()
                    print(f'  [{package}]')
                    print(f'    path: {base(package)}')
                    if mode == 'verify' or mode == 'wrong-path' or (mode == 'probe-only' and package != probe):
                        print('      x86_64: [status=verify] [reason=install]')
                    elif mode == 'wrong-isa':
                        print('      arm64: [status=speed] [reason=cmdline]')
                    else:
                        isa = 'arm64' if serial == 'PX1' else 'x86_64'
                        print(f'      {isa}: [status=speed] [reason=cmdline]')
                    if mode == 'wrong-path':
                        print(f'    path: {base(package)}/different.apk')
                        print('      x86_64: [status=speed] [reason=cmdline]')
                print('Compiler stats:')
                print(f'  [{other}]')
            if cmd.endswith('echo dumpsys-exit=$?'):
                print('dumpsys-exit=0')
                if not exists(package):
                    event('absent', package)
                    if exists('handoff') and exists(f'uninstalled-{package}') and package == app:
                        put(package, '0\n')
                        event('reinstalled-by-someone-else', package)
    elif match := re.fullmatch(r'p=\$\(pm path ([\w.]+)\) && sha256sum "\$\{p#package:\}"', cmd):
        package = match[1]
        if not exists(package):
            sys.exit(1)
        sha = '0' * 64 if exists('wrong-sha') else read(f'hash-{package}')
        print(f'{sha}  {base(package)}')
        if serial == 'emulator-5554':
            name = 'probe' if package == probe else read('installed-build')
            append(root / 'installed.calls', f'INSTALLED_{name}={sha}')
    elif tokens[:2] == ['pm', 'path']:
        if exists(tokens[2]):
            print(f'package:{base(tokens[2])}')
    elif tokens[:4] == ['pm', 'list', 'packages', '-U']:
        for package in tokens[4:] or (app, probe):
            if exists(package):
                print(f'package:{package} uid:{uids[package]}')
    elif tokens[:2] == ['pm', 'grant']:
        assert tokens == ['pm', 'grant', app, 'android.permission.ACCESS_LOCAL_NETWORK'], tokens
    elif tokens[:2] == ['pidof', 'a']:
        if exists('slow-adb'):
            time.sleep(30)
        print('765')
    elif tokens[0] == 'pidof':
        if exists('pid-offline'):
            offline()
        assert cmd == f'pidof {app}; echo pidof-exit=$?', cmd
        if exists('pid-query-result') and not exists('stopped'):
            result = read('pid-query-result')
            if result == 'malformed':
                print('bad pidof reply')
                sys.exit(0)
            if result == 'noisy':
                print('pidof-exit=1')
                print('unexpected diagnostic', file=sys.stderr)
                sys.exit(0)
            sys.exit(int(result))
        if exists('slow-phase-pidof') and not exists('stopped'):
            time.sleep(10)
        a = active()
        pid = phase_data(a, 'pid').strip()
        if pid and (not exists('stopped') or exists('survive-stop')):
            print(pid)
            print('pidof-exit=0')
        else:
            event('pidof-empty', app)
            print('pidof-exit=1')
    elif tokens == ['am', 'force-stop', app]:
        put('stopped')
    elif tokens[:4] == ['am', 'start', '-W', '-n']:
        assert tokens[4] in (f'{app}/.CheckActivity', f'{probe}/.ProbeActivity'), tokens[:5]
        nonce = tokens[tokens.index('nonce') + 1]
        if serial == 'PX1':
            run_id, build, label = nonce.rsplit('-', 2)
            pid = {'keygen1': '4001', 'run1': '4002', 'keygen2': '4003', 'run2': '4004'}[label]
            subprocess.run(['bash', str(root / 'pixel-phase.sh'), run_id, label, tokens[tokens.index('phase') + 1],
                            pid, build], check=True)
        assert (dev / 'fixtures' / nonce).is_dir(), nonce
        put('active.pending', json.dumps({'nonce': nonce, 'launched': time.monotonic()}))
        (dev / 'active.pending').rename(dev / 'active')
        time.sleep(float(read('launch-reply-delay', '0')))
        if exists('launch-exit-error'):
            offline()
        print('Status: ' + read('launch-status', 'ok'))
    elif tokens[:6] == ['cmd', 'package', 'compile', '-m', 'speed', '-f']:
        assert len(tokens) == 7 and exists(tokens[6]), tokens
        print('Success')
    else:
        sys.exit('unrecognised fake shell operation')
else:
    sys.exit('unrecognised fake adb operation')
FAKE_ADB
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

check=15
# Each case owns a separate output directory. The fixture Git commands above
# are isolated from the caller's repository, config and replace objects.
evidence_case() {
    OUT=$t/evidence-cases/$1/out
    S=${OUT%/*}/servers
    mkdir -p -- "$OUT" "$S"
}

provenance_cases() {
    # shellcheck disable=SC2034 # The dynamically scoped variables are read by the library.
    local IMAGE=newest RUN_ID=20261203-141516-a123 APKS SOURCE TREE DIRTY=clean
    local OUT S artifact label file hash bytes
    evidence_case provenance
    APKS=${OUT%/*}/apks
    mkdir -- "$APKS"
    SOURCE=$("${fixture_git[@]}" rev-parse HEAD)
    TREE=$("${fixture_git[@]}" rev-parse 'HEAD^{tree}')
    measure IMAGE 'system-images;android-37.0;default;x86_64'
    measure SERIAL 'synthetic-serial'
    measure SDK 37
    measure FINGERPRINT 'example/device/test:37/test:user/test-keys'
    measure MODEL 'Synthetic model'
    measure INSTALLED_debug old
    measure INSTALLED_debug recent
    measure INSTALLED_probe probe
    for artifact in "${ARTIFACTS[@]}"; do
        [[ ${artifact%%=*} == release ]] && continue
        printf '%s\n' "synthetic $artifact" >"$APKS/${artifact#*=}"
    done
    {
        printf '%s\n' "RUN_ID=$RUN_ID" 'IMAGE=system-images;android-37.0;default;x86_64' \
            'SERIAL=synthetic-serial' 'SDK=37' 'FINGERPRINT=example/device/test:37/test:user/test-keys' \
            'MODEL=Synthetic model' "SOURCE=$SOURCE" "TREE=$TREE" 'DIRTY=clean'
        for artifact in "${ARTIFACTS[@]}"; do
            label=${artifact%%=*} file=$APKS/${artifact#*=}
            hash=- bytes=-
            if [[ -f $file ]]; then
                hash=$(sha256sum <"$file")
                bytes=$(stat -c %s -- "$file")
            fi
            printf 'SHA256_%s=%s\nBYTES_%s=%s\n' "$label" "${hash%% *}" "$label" "$bytes"
        done
        printf '%s\n' 'INSTALLED_debug=recent' 'INSTALLED_release=-' 'INSTALLED_probe=probe' 'OUTCOME=PASS' 'EMULATOR=absent'
    } >"$t/provenance.expected"
    expect_result provenance 0 '' record_provenance PASS EMULATOR=absent
    cmp -s -- "$t/provenance.expected" "$OUT/provenance.txt" || fail_case provenance-content-and-order
    expect_result provenance-once 2 'HARNESS_ERROR provenance' record_provenance 'HARNESS_ERROR other'
    cmp -s -- "$t/provenance.expected" "$OUT/provenance.txt" || fail_case provenance-rewritten

    evidence_case provenance-early
    unset SOURCE TREE DIRTY
    APKS=${OUT%/*}/apks
    mkdir -- "$APKS"
    : >"$OUT/.measured"
    expect_result provenance-early 0 '' record_provenance 'HARNESS_ERROR build'
    {
        printf '%s\n' "RUN_ID=$RUN_ID"
        printf '%s=-\n' IMAGE SERIAL SDK FINGERPRINT MODEL SOURCE TREE DIRTY
        for artifact in "${ARTIFACTS[@]}"; do
            label=${artifact%%=*}
            printf 'SHA256_%s=-\nBYTES_%s=-\n' "$label" "$label"
        done
        printf '%s=-\n' INSTALLED_debug INSTALLED_release INSTALLED_probe
        printf '%s\n' 'OUTCOME=HARNESS_ERROR build'
    } | cmp -s -- - "$OUT/provenance.txt" || fail_case provenance-unknowns

    evidence_case provenance-control
    SOURCE=$'synthetic\nINJECTED=yes'
    expect_result provenance-control 0 '' record_provenance PASS $'EMULATOR=absent\r'
    printf '%s\n' 'SOURCE=invalid' 'EMULATOR=invalid' | cmp -s -- - \
        <(grep -E '^(SOURCE|EMULATOR)=' "$OUT/provenance.txt") || fail_case provenance-control-values
}

absent_path() { [[ ! -e $1 && ! -L $1 ]] || fail_case "unexpected path: ${1##*/}"; }

export_cases() {
    local OUT S password64 secret rc dst private
    # shellcheck disable=SC2034 # Consumed by evidence_files in the sourced library.
    local -a EVIDENCE=('*-debug-*.txt' '.tag-*' '.owned' '.measured' '.step-fields' 'subdir/*')
    local HTTP_PASSWORD_FILE PP_KEY
    evidence_case redaction
    write_fixture_env "$S" 18700 18701
    # shellcheck source=/dev/null
    source "$S/env"
    local password
    password=$(<"$HTTP_PASSWORD_FILE")
    password64=$(printf '%s' "$password" | base64 -w0)
    mkdir -- "$S/sshd"
    printf '[%s%s]\n' "$password" "$password64" >"$S/sshd/sshd.log"
    printf 'possibly binary\000[%s]\n' "$PP_KEY" >"$OUT/status.txt"
    dst=$OUT/export
    expect_result export-redacts 0 '' export_evidence "$dst" "$S/sshd/sshd.log" "$OUT/status.txt"
    printf '[<redacted><redacted>]\n' | cmp -s -- - "$dst/sshd.log" || fail_case export-password-replacement
    printf 'possibly binary\000[<redacted>]\n' | cmp -s -- - "$dst/status.txt" || fail_case export-key-replacement
    (cd -- "$dst" && sha256sum --strict -c SHA256SUMS >/dev/null) || fail_case export-checksums
    for secret in "$password" "$password64" "$PP_KEY"; do
        rc=0
        grep -rF -- "$secret" "$dst" >/dev/null 2>&1 || rc=$?
        [[ $rc == 1 ]] || fail_case "export-secret-scan status $rc"
    done

    evidence_case export-missing
    write_fixture_env "$S" 18700 18701
    : >"$OUT/good.txt"
    expect_result export-missing 2 'HARNESS_ERROR export' export_evidence "$OUT/export" "$OUT/good.txt" "$OUT/missing"
    absent_path "$OUT/export"
    evidence_case export-link
    write_fixture_env "$S" 18700 18701
    : >"$OUT/good.txt"
    ln -s good.txt "$OUT/link.txt"
    expect_result export-link 2 'HARNESS_ERROR export' export_evidence "$OUT/export" "$OUT/good.txt" "$OUT/link.txt"
    absent_path "$OUT/export"
    evidence_case export-collision
    mkdir -- "$OUT/export"
    printf 'other export\n' >"$OUT/export/owner"
    : >"$OUT/input"
    expect_result export-collision 2 'HARNESS_ERROR export' export_evidence "$OUT/export" "$OUT/input"
    expect_result export-collision-untouched 0 'other export' grep . "$OUT/export/owner"

    evidence_case evidence-list
    write_fixture_env "$S" 18700 18701
    touch -- "$OUT/"{provenance.txt,newest-debug-run1.txt,.owned,.measured,.step-fields,other.txt,.tag-keygen1.txt,.tag-keygen1.final.txt}
    mkdir -- "$OUT/subdir"
    touch -- "$OUT/subdir/newest-debug-nested.txt"
    ln -s newest-debug-run1.txt "$OUT/newest-debug-x.txt"
    local listed
    listed=$(evidence_files) || fail_case evidence-list-status
    [[ $listed == "$OUT/provenance.txt"$'\n'"$OUT/newest-debug-run1.txt" ]] || fail_case evidence-list-contents
    for private in .tag-keygen1.txt .tag-keygen1.final.txt .owned .measured .step-fields; do
        expect_result "export-private-$private" 2 'HARNESS_ERROR export' export_evidence "$OUT/export-$private" "$OUT/$private"
        absent_path "$OUT/export-$private"
    done
    evidence_case evidence-glob
    mkdir -- "$OUT/nested"
    touch -- "$OUT/provenance.txt" "$OUT/direct.txt" "$OUT/nested/inside.txt"
    (
        shopt -s globstar
        EVIDENCE=('**')
        listed=$(evidence_files) || exit 1
        [[ $listed == "$OUT/provenance.txt"$'\n'"$OUT/direct.txt" ]]
    ) || fail_case evidence-globstar-nested
    touch -- "$OUT/"$'two\nlines.txt'
    # shellcheck disable=SC2034 # Read by evidence_files in this case.
    EVIDENCE=('*.txt')
    expect_result evidence-path-line-break 2 '' evidence_files
    evidence_case evidence-early
    : >"$OUT/provenance.txt"
    expect_result evidence-early 0 "$OUT/provenance.txt" evidence_files
    # This value is still in the calling shell, but there is no run env here.
    printf 'not a secret of this run: %s\n' "$PP_KEY" >"$OUT/provenance.txt"
    S='' expect_result export-no-env 0 '' export_evidence "$OUT/export" "$OUT/provenance.txt"
    cmp -s -- "$OUT/provenance.txt" "$OUT/export/provenance.txt" || fail_case export-no-env-content
    printf 'synthetic log\n' >"$OUT/status.txt"
    S='' expect_result manifest-only-before-fixture 2 'HARNESS_ERROR export' export_evidence "$OUT/extra" "$OUT/provenance.txt" "$OUT/status.txt"
    absent_path "$OUT/extra"
    unset S
    expect_result missing-fixture-decision 2 'HARNESS_ERROR export' export_evidence "$OUT/undecided" "$OUT/provenance.txt"
    absent_path "$OUT/undecided"
    local fault
    for fault in missing inaccessible not-directory incomplete; do
        evidence_case "export-state-$fault"
        write_fixture_env "$S" 18700 18701
        printf 'fixture log\n' >"$OUT/status.txt"
        case $fault in
            missing) rm -- "$S/env" ;;
            inaccessible)
                chmod 000 "$S"
                if [[ -x $S ]]; then chmod 700 "$S"; continue; fi
                ;;
            not-directory) S=$S/env ;;
            incomplete) printf 'PP_KEY=\n' >"$S/env" ;;
        esac
        expect_result "unavailable-state-$fault" 2 'HARNESS_ERROR export' export_evidence "$OUT/export" "$OUT/status.txt"
        if [[ $fault == inaccessible ]]; then chmod 700 "$S"; fi
        absent_path "$OUT/export"
    done
    for fault in missing link; do
        evidence_case "select-provenance-$fault"
        touch "$OUT/summary.txt"
        if [[ $fault == link ]]; then ln -s summary.txt "$OUT/provenance.txt"; fi
        expect_result "select-provenance-$fault" 2 '' evidence_files
    done
    evidence_case export-empty-secrets
    printf '%s\n' HTTP_PASSWORD_FILE= PP_KEY= >"$S/env"
    printf 'synthetic\n' >"$OUT/provenance.txt"
    expect_result export-empty-secrets 0 '' export_evidence "$OUT/export" "$OUT/provenance.txt"
    cmp -s -- "$OUT/provenance.txt" "$OUT/export/provenance.txt" || fail_case export-empty-secrets-content
    evidence_case export-secret-filename
    write_fixture_env "$S" 18700 18701
    : >"$OUT/$password.txt"
    expect_result export-secret-filename 2 'HARNESS_ERROR export' export_evidence "$OUT/export" "$OUT/$password.txt"
    absent_path "$OUT/export"
    evidence_case export-survivor
    # The required replacement itself contains this synthetic secret.
    printf 'redacted\n' >"$S/password"
    printf 'HTTP_PASSWORD_FILE=%q\nPP_KEY=\n' "$S/password" >"$S/env"
    printf 'redacted\n' >"$OUT/status.txt"
    expect_result export-survivor 2 'HARNESS_ERROR export' export_evidence "$OUT/export" "$OUT/status.txt"
    absent_path "$OUT/export"
    evidence_case export-scan-error
    write_fixture_env "$S" 18700 18701
    : >"$OUT/provenance.txt"
    expect_result export-scan-error 2 'HARNESS_ERROR export' export_with_scan_error
    absent_path "$OUT/export"
}

# shellcheck disable=SC2329 # Invoked by expect_result.
export_with_scan_error() (
    # A failed scan is not a clean one, even when the file is redacted.
    grep() { return 2; }
    export_evidence "$OUT/export" "$OUT/provenance.txt"
)

# Generate a manifest of ordinary files independently of export_evidence.
write_sums() (
    cd -- "$1"
    # The descriptor is opened after the names are collected, and an old
    # manifest is excluded. No tampered byte is accidentally hashed for rule 1.
    shopt -s dotglob nullglob
    local name
    local -a names=()
    for name in *; do [[ $name == SHA256SUMS ]] || names+=("$name"); done
    sha256sum -- "${names[@]}" >SHA256SUMS
)

import_cases() {
    local OUT S WPISNIK_EVIDENCE run=20261203-141516-a124 fault src
    for fault in missing changed collision final-collision no-provenance private step-fields; do
        evidence_case "import-$fault"
        WPISNIK_EVIDENCE=$OUT/destination
        src=$OUT/source
        mkdir -- "$src" "$WPISNIK_EVIDENCE"
        printf 'synthetic\n' >"$src/provenance.txt"
        write_sums "$src"
        case $fault in
            missing) rm -f -- "$src/provenance.txt" ;;
            changed) printf 'changed\n' >>"$src/provenance.txt" ;;
            no-provenance) mv -- "$src/provenance.txt" "$src/summary.txt"; write_sums "$src" ;;
            private) touch "$src/.tag-private.txt"; write_sums "$src" ;;
            step-fields) touch "$src/.step-fields"; write_sums "$src" ;;

            collision)
                mkdir -- "$WPISNIK_EVIDENCE/.incoming-$run"
                printf 'other import\n' >"$WPISNIK_EVIDENCE/.incoming-$run/owner"
                ;;
            final-collision)
                mkdir -- "$WPISNIK_EVIDENCE/$run"
                printf 'finished import\n' >"$WPISNIK_EVIDENCE/$run/owner"
                ;;
        esac
        expect_result "import-$fault" 2 'HARNESS_ERROR export' import_evidence "$src" "$run"
        if [[ $fault == final-collision ]]; then
            expect_result import-final-untouched 0 'finished import' grep . "$WPISNIK_EVIDENCE/$run/owner"
        else
            absent_path "$WPISNIK_EVIDENCE/$run"
        fi
        if [[ $fault == collision ]]; then
            expect_result import-collision-untouched 0 'other import' grep . "$WPISNIK_EVIDENCE/.incoming-$run/owner"
        else
            absent_path "$WPISNIK_EVIDENCE/.incoming-$run"
        fi
    done
    evidence_case import-interrupt
    WPISNIK_EVIDENCE=$OUT/destination
    src=$OUT/source
    mkdir "$src" "$WPISNIK_EVIDENCE"
    printf 'synthetic\n' >"$src/provenance.txt"
    write_sums "$src"
    local rc=0
    (
        # Pause at publication: a second caller must still find the reservation.
        # shellcheck disable=SC2329 # import_evidence calls mv indirectly.
        mv() {
            command mv "$@" || return
            local reservation=$WPISNIK_EVIDENCE/.incoming-$run
            if [[ -d $reservation && ! -L $reservation ]]; then
                : >"$OUT/reserved-at-publication"
            fi
            kill -TERM "$BASHPID"
        }
        import_evidence "$src" "$run"
    ) >/dev/null 2>&1 || rc=$?
    [[ $rc == 143 && -f $OUT/reserved-at-publication ]] || fail_case import-interrupt-reservation
    cmp -s -- "$src/provenance.txt" "$WPISNIK_EVIDENCE/$run/provenance.txt" || fail_case import-interrupt-result
    absent_path "$WPISNIK_EVIDENCE/.incoming-$run"
}

bundle_cases() {
    local OUT S WPISNIK_EVIDENCE run=20261203-141516-a125 source_sha tree other_tree replacement isolated_tree
    local good source_dir bad build step n label entry hash fault rule img expected
    local -a replacing_git=("${fixture_git[@]:0:${#fixture_git[@]}-4}" git -C "$repo")
    local -a steps=(debug-install debug-protected debug-keygen1 debug-run1 debug-reset debug-keygen2 debug-run2
        release-install release-keygen1 release-run1 release-compile release-keygen2 release-run2)
    local steps_text="${steps[*]}" labels='debug release probe'
    evidence_case passing-bundle
    WPISNIK_EVIDENCE=$OUT/destination
    source_dir=$OUT/source
    good=$WPISNIK_EVIDENCE/$run
    mkdir -- "$source_dir"
    source_sha=$("${fixture_git[@]}" rev-parse HEAD)
    tree=$("${fixture_git[@]}" rev-parse 'HEAD^{tree}')
    other_tree=$("${fixture_git[@]}" mktree </dev/null)
    replacement=$("${fixture_git[@]}" -c user.name=Gate -c user.email=gate@example.invalid commit-tree "$other_tree" -p "$source_sha" -m 'Different synthetic tree')
    {
        printf '%s\n' "RUN_ID=$run" 'IMAGE=system-images;android-37.0;default;x86_64' \
            'SERIAL=synthetic-serial' 'SDK=37' 'FINGERPRINT=example/device/test' 'MODEL=Synthetic' \
            "SOURCE=$source_sha" "TREE=$tree" 'DIRTY=clean'
        for label in $labels; do
            hash=$(printf '%s' "$label" | sha256sum)
            printf 'SHA256_%s=%s\nBYTES_%s=%s\nINSTALLED_%s=%s\n' \
                "$label" "${hash%% *}" "$label" "${#label}" "$label" "${hash%% *}"
        done
        printf '%s\n' 'OUTCOME=PASS' 'EMULATOR=absent' 'ADB=absent' 'SERVERS=absent' 'AVD=absent' 'PORTS=closed'
    } >"$source_dir/provenance.txt"
    printf 'newest-%s PASS\n' "${steps[@]}" >"$source_dir/summary.txt"
    for label in status.txt sshd.log http.log release-mapping.txt; do
        printf '%s\n' "synthetic $label" >"$source_dir/$label"
    done
    record 'WPISNIK-PROBE denied synthetic denial' WpisnikProbe >"$source_dir/newest-debug-probe.txt"
    for build in debug release; do
        for n in 1 2; do
            record 'WPISNIK-DONE 1/1' >"$source_dir/newest-$build-keygen$n.txt"
            record 'WPISNIK-DONE 17/17' >"$source_dir/newest-$build-run$n.txt"
            [[ $build == release ]] || continue
            printf '%s\n' '  Dexopt state:' '    synthetic:' '      path: /data/app/synthetic/base.apk' \
                '        x86_64: [status=speed] [reason=cmdline]' '      path: /data/app/synthetic/split.apk' \
                '        x86_64: [status=verify]' >"$source_dir/newest-$build-dexopt-$n.txt"
        done
    done
    write_sums "$source_dir"
    expect_result import-passing 0 '' import_evidence "$source_dir" "$run"
    absent_path "$WPISNIK_EVIDENCE/.incoming-$run"
    expect_result bundle-passing 0 "BUNDLE OK $run" bundle_ok "$good" newest "$source_sha" "$steps_text" "$labels"
    GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=core.worktree GIT_CONFIG_VALUE_0="$t" \
        expect_result bundle-ignores-host-config 0 "BUNDLE OK $run" bundle_ok "$good" newest "$source_sha" "$steps_text" "$labels"
    # The caller selectors must neither redirect nor invalidate the good lookup.
    GIT_DIR=$t/does-not-exist GIT_WORK_TREE=$t GIT_OBJECT_DIRECTORY=$t/no-objects \
        expect_result bundle-ignores-repo-env 0 "BUNDLE OK $run" bundle_ok "$good" newest "$source_sha" "$steps_text" "$labels"

    for fault in outcome image no-run no-http empty-run empty-mapping keygen-done source tree dirty sdk \
        install-release install-probe duplicate-build ports duplicate-source run-id summary-short summary-long \
        summary-order summary-fail dexopt unlisted checksum link replaced-tree duplicate-done wrong-tag wrong-probe \
        checksum-duplicate checksum-cr-alias dexopt-other-path provenance-nul; do
        evidence_case "bundle-$fault"
        bad=$OUT/$run
        cp -R -- "$source_dir" "$bad"
        img=newest rule=2
        case $fault in
            outcome) sed -i 's/^OUTCOME=.*/OUTCOME=CHECK_FAILED check 7 http-no-filter/' "$bad/provenance.txt" ;;
            image) sed -i 's/^IMAGE=.*/IMAGE=system-images;android-33;default;x86_64/' "$bad/provenance.txt" ;;
            no-run) rule=5; rm -f -- "$bad/newest-debug-run2.txt" ;;
            no-http) rule=5; rm -f -- "$bad/http.log" ;;
            empty-run) rule=5; : >"$bad/newest-debug-run1.txt" ;;
            empty-mapping) rule=5; : >"$bad/release-mapping.txt" ;;
            keygen-done) rule=5; record 'not a DONE record' >"$bad/newest-release-keygen2.txt" ;;
            source) sed -i "s/^SOURCE=.*/SOURCE=$replacement/" "$bad/provenance.txt" ;;
            tree|replaced-tree) sed -i "s/^TREE=.*/TREE=$other_tree/" "$bad/provenance.txt" ;;
            dirty) sed -i 's/^DIRTY=.*/DIRTY=-/' "$bad/provenance.txt" ;;
            sdk)
                img=min
                sed -i -e 's/^SDK=.*/SDK=33/' -e 's/^IMAGE=.*/IMAGE=system-images;android-33;default;x86_64/' "$bad/provenance.txt"
                sed -i 's/^newest-/min-/' "$bad/summary.txt"
                for step in "$bad"/newest-*; do mv -- "$step" "$bad/min-${step##*/newest-}"; done
                write_sums "$bad"
                expect_result bundle-min-passing 0 "BUNDLE OK $run" bundle_ok "$bad" min "$source_sha" "$steps_text" "$labels"
                sed -i 's/^SDK=.*/SDK=34/' "$bad/provenance.txt"
                ;;
            install-release) sed -i "s/^INSTALLED_release=.*/INSTALLED_release=$(printf '%064d' 0)/" "$bad/provenance.txt" ;;
            install-probe) sed -i 's/^INSTALLED_probe=.*/INSTALLED_probe=-/' "$bad/provenance.txt" ;;
            duplicate-build)
                hash=$(printf debug | sha256sum)
                sed -i -E "s/^(SHA256|INSTALLED)_release=.*/\1_release=${hash%% *}/" "$bad/provenance.txt"
                ;;
            ports) sed -i 's/^PORTS=.*/PORTS=open/' "$bad/provenance.txt" ;;
            duplicate-source) printf 'SOURCE=%s\n' "$source_sha" >>"$bad/provenance.txt" ;;
            run-id) sed -i 's/^RUN_ID=.*/RUN_ID=20261203-141516-b125/' "$bad/provenance.txt" ;;
            summary-short) rule=3; sed -i '$d' "$bad/summary.txt" ;;
            summary-long) rule=3; printf 'newest-extra PASS\n' >>"$bad/summary.txt" ;;
            summary-order) rule=3; sed -i '1{h;d};2{p;g}' "$bad/summary.txt" ;;
            summary-fail) rule=3; sed -i 's/debug-run2 PASS/debug-run2 CHECK_FAILED check 3 ssh-sync/' "$bad/summary.txt" ;;
            dexopt) rule=4; sed -i 's/status=speed/status=verify/' "$bad/newest-release-dexopt-2.txt" ;;
            unlisted) rule=1; : >"$bad/.unlisted" ;;
            checksum) rule=1; printf 'changed\n' >>"$bad/status.txt" ;;
            link) rule=1; mv -- "$bad/status.txt" "$OUT/status.txt"; ln -s ../status.txt "$bad/status.txt" ;;
            duplicate-done) rule=5; record 'WPISNIK-DONE 17/17' >>"$bad/newest-debug-run1.txt" ;;
            wrong-tag) rule=5; record 'WPISNIK-DONE 17/17' AndroidRuntime >"$bad/newest-debug-run1.txt" ;;
            wrong-probe) rule=5; record 'WPISNIK-PROBE denied synthetic denial' WpisnikCheck >"$bad/newest-debug-probe.txt" ;;
            checksum-duplicate) rule=1; grep -F '  status.txt' "$source_dir/SHA256SUMS" >>"$bad/SHA256SUMS" ;;
            checksum-cr-alias)
                rule=1
                printf 'unchecked content\n' >"$bad/"$'status.txt\r'
                # sha256sum parses both entries as 'status.txt', not as two names.
                entry=$(grep -F '  status.txt' "$source_dir/SHA256SUMS")
                printf '%s\r\n' "$entry" >>"$bad/SHA256SUMS"
                ;;
            dexopt-other-path)
                rule=4
                sed -i -e 's/status=verify/status=TEMP/' -e 's/status=speed/status=verify/' -e 's/status=TEMP/status=speed/' \
                    "$bad/newest-release-dexopt-2.txt"
                ;;
            provenance-nul) sed -i 's/^SOURCE=/SOU\x00RCE=/' "$bad/provenance.txt" ;;
        esac
        if [[ $rule != 1 ]]; then write_sums "$bad"; fi
        if [[ $fault == replaced-tree ]]; then
            "${fixture_git[@]}" replace "$source_sha" "$replacement"
            isolated_tree=$("${replacing_git[@]}" rev-parse 'HEAD^{tree}')
            [[ $isolated_tree == "$other_tree" ]] || fail_case replace-fixture-did-not-redirect
        fi
        expected="BUNDLE BAD $rule: *"
        if [[ $fault == sdk ]]; then expected='BUNDLE BAD 2: *SDK*'; fi
        expect_result "bundle-$fault" 1 "$expected" bundle_ok "$bad" "$img" "$source_sha" "$steps_text" "$labels"
        if [[ $fault == replaced-tree ]]; then "${fixture_git[@]}" replace -d "$source_sha" >/dev/null; fi
    done

    # Actually source in a separate caller and ensure a rejection does not exit it.
    local result
    bad=$t/evidence-cases/bundle-outcome/out/$run
    result=$(bash -c '
        set -euo pipefail
        WPISNIK_GATE_LIB=1 source "$1"; shift
        good=$1 bad=$2; shift 2
        # The caller expects the negative status; keep errexit from handling it before echo.
        { bundle_ok "$good" "$@" && bundle_ok "$bad" "$@"; echo "after=$?"; } || exit $?
    ' bash "$repo/tools/emulator/run-device-gate.sh" "$good" "$bad" newest "$source_sha" "$steps_text" "$labels") || fail_case bundle-sourced-caller-status
    [[ $result == "BUNDLE OK $run"$'\nBUNDLE BAD 2: '*$'\nafter=1' ]] || fail_case bundle-sourced-caller-return
}

if declare -F record_provenance export_evidence evidence_files import_evidence bundle_ok >/dev/null; then
    provenance_cases
    export_cases
    import_cases
    bundle_cases
else
    fail_case 'evidence library functions missing'
fi
finish_check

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
cat >"$t/worker.py" <<'FAKE_WORKER'
import os
import signal
import socket
import sys
import time
from pathlib import Path

root = Path(__file__).parent
mode = sys.argv[1]

def identity(pid):
    return (Path('/proc') / str(pid) / 'stat').read_text().rsplit(') ', 1)[1].split()[19]

if mode == 'stop-service':
    pid, start = (root / 'service.worker').read_text().split()
    fd = os.pidfd_open(int(pid))
    assert identity(pid) == start
    signal.pidfd_send_signal(fd, signal.SIGKILL)
    (root / 'service.stopped').touch()
    sys.exit(0)

if mode == 'emulator-sockets':
    servers = [socket.socket() for _ in range(2)]
    for port, server in zip((5554, 5555), servers):
        server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        server.bind(('127.0.0.1', port))
        server.listen()
    (root / 'emulator.ready').write_text(str(os.getpid()))
    while True:
        connections = [servers[1].accept()[0]]
        time.sleep(120)

os.setsid()  # Escape the worker's original process group, including GNU timeout's.
signal.signal(signal.SIGTERM, signal.SIG_IGN)
(root / f'{mode}.worker').write_text(f'{os.getpid()} {identity(os.getpid())}\n')
while True:
    time.sleep(.1)
FAKE_WORKER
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

check=23
if [[ ! -x $here/pixel-gate.sh ]]; then
    fail_case 'Pixel driver missing or not executable'
    exit "$failed"
fi
unset GATE_TEST_REMOTE GATE_FAULT
export GATE_TEST_PIXEL=1
export ANDROID_HOME="$t/pixel-sdk"
build_tools=$(sed -n 's/^buildTools = "\([0-9.]*\)"$/\1/p' "$here/../../gradle/libs.versions.toml")
mkdir -p "$ANDROID_HOME/build-tools/$build_tools"
cat >"$ANDROID_HOME/build-tools/$build_tools/aapt2" <<'FAKE_AAPT'
#!/usr/bin/env bash
[[ $# == 3 && $1 == dump && $2 == packagename ]] || exit 99
if [[ ${GATE_FAULT-} == pixel-term-prepare && $3 == */devicetest-release.apk ]]; then
    kill -TERM "$GATE_TEST_PIXEL_DRIVER" || exit 99
fi
sed -n 's/^package=//p' "$3"
FAKE_AAPT
chmod +x "$ANDROID_HOME/build-tools/$build_tools/aapt2"
pixel=$repo/tools/emulator/pixel-gate.sh
cp -- "$here/pixel-gate.sh" "$pixel"
printf 'build/\n' >"$repo/.gitignore"
"${fixture_git[@]}" add -- .gitignore tools/emulator/pixel-gate.sh
fixture_commit 'Synthetic Pixel gate checkout'
{
    declare -p run_names key app dev
    declare -f record make_phase
    # shellcheck disable=SC2016 # Expanded when the fake adb starts a phase.
    printf '%s\n' 'RUN_ID=$1; make_phase "$2" "$3" "$4" good "$5"'
} >"$t/pixel-phase.sh"

pixel_reset() {
    fresh_device
    : >"$t/gradlew.calls"
    printf 'List of devices attached\nPX1\tdevice\n\n' >"$dev/devices"
    printf 'arm64-v8a\n' >"$dev/abi"
    WPISNIK_EVIDENCE=$(mktemp -d -- "$t/pixel-evidence.XXXXXX")
    pixel_evidence=''
}

pixel_run() {
    local expected=$1 message=$2 rc=0
    shift 2
    (cd -- "$t" && export GATE_TEST_PIXEL_DRIVER=$BASHPID && exec "$pixel" "$@") >"$t/pixel.out" 2>&1 || rc=$?
    [[ $rc == "$expected" ]] || fail_case "$message (exit $rc, expected $expected)"
    pixel_evidence=$(awk '/^EVIDENCE / { print substr($0, 10) }' "$t/pixel.out")
}

pixel_trace_absent() {
    local rc=0
    grep -Eq -- "$1" "$t/adb.calls" || rc=$?
    [[ $rc == 1 ]]
}

pixel_no_writes() {
    if ! pixel_trace_absent '^(install|uninstall|tcp:187[0-3][0-9]|--no-rebind|--remove|--remove-all)$' ||
        ! cmp -s -- /dev/null "$t/git-servers.calls" || ! cmp -s -- /dev/null "$t/gradlew.calls"; then
        fail_case "$1 changed state or the call trace is unavailable"
    fi
}

for fault in none two emulator offline unsafe-serial present query-offline query-empty reverse-present reverse-list-fail dirty; do
    pixel_reset
    case $fault in
        none) printf 'List of devices attached\n\n' >"$dev/devices" ;;
        two) printf 'PX2\toffline\n' >>"$dev/devices" ;;
        emulator) printf 'List of devices attached\nemulator-5554\tdevice\n' >"$dev/devices" ;;
        offline) printf 'List of devices attached\nPX1\toffline\n' >"$dev/devices" ;;
        unsafe-serial) printf 'List of devices attached\nPX/1\tdevice\n' >"$dev/devices" ;;
        present) printf '10\n' >"$dev/$app" ;;
        reverse-present) printf 'tcp:29999' >"$dev/reverse-tcp:18700" ;;
        dirty) touch "$repo/dirty-file" ;;
        *) touch "$dev/$fault" ;;
    esac
    pixel_run 2 "$fault"
    pixel_no_writes "$fault"
    if [[ $fault == dirty ]]; then
        GIT_DIR=$other/.git GIT_WORK_TREE=$other pixel_run 2 dirty-with-foreign-git
        pixel_no_writes dirty-with-foreign-git
        rm -f -- "$repo/dirty-file"
    fi
done
pixel_reset
mkdir -p "$HOME/.local/state/wpisnik-gate"
(
    flock -n 9 || exit 99
    touch "$t/pixel-lock-ready"
    lock_deadline=$((SECONDS + 30))
    while [[ ! -e $t/pixel-lock-release ]]; do
        (( SECONDS < lock_deadline )) || exit 99
        sleep .05
    done
) 9>>"$HOME/.local/state/wpisnik-gate/pixel-PX1.lock" &
pixel_lock_pid=$!
for ((i=0; i<100; i++)); do
    [[ ! -e $t/pixel-lock-ready ]] || break
    sleep .05
done
[[ -e $t/pixel-lock-ready ]] || fail_case lock-fixture
pixel_run 2 locked
pixel_no_writes locked
rc=0; grep -q '^dumpsys package ' "$t/adb.calls" || rc=$?
[[ $rc == 1 ]] || fail_case locked-package-query
touch "$t/pixel-lock-release"
wait "$pixel_lock_pid" || fail_case lock-fixture-exit
finish_check

check=24
pixel_reset
# An unrelated existing reverse must survive both setup and teardown.
printf 'tcp:19991' >"$dev/reverse-tcp:19990"
GATE_FAULT=pixel-scope pixel_run 0 full-pixel
full_pixel_evidence=$pixel_evidence
cp -- "$t/adb.calls" "$t/full-pixel-adb.calls"
cp -- "$t/pixel.out" "$t/full-pixel.out"
python3 - "$t" "$pixel_evidence" "$app" <<'PY_PIXEL_FULL' || fail_case full-pixel-sequence
from base64 import b64decode
from pathlib import Path
import shlex
import sys

root, evidence = map(Path, sys.argv[1:3])
app = sys.argv[3]
def calls(file):
    return [c.splitlines() for c in (root / file).read_text().split('---\n') if c]

adb = calls('adb.calls')
assert adb[0] == ['devices'] and all(c[:2] == ['-s', 'PX1'] for c in adb[1:])
adb = [c[2:] for c in adb[1:]]
start, *fixture, stop = calls('git-servers.calls')
assert len(start) == 4 and start[0] == 'start' and stop == ['stop', start[1]]
ssh, http = start[2:]
assert ssh != http and all(18700 <= int(p) <= 18739 for p in (ssh, http))
assert [c[0] for c in fixture] == ['authorize', 'reset', 'authorize', 'reset', 'reset',
                                    'authorize', 'reset', 'authorize', 'reset']
assert [c for c in adb if c[0] == 'reverse' and c[1] != '--list'] == [
    *[['reverse', '--no-rebind', f'tcp:{p}', f'tcp:{p}'] for p in (ssh, http)],
    *[['reverse', '--remove', f'tcp:{p}'] for p in (ssh, http)],
]
assert (root / 'device/reverse-tcp:19990').read_text() == 'tcp:19991'
installs = [c for c in adb if c[0] in ('install', 'uninstall')]
assert [c[0] for c in installs] == ['install', 'uninstall'] * 2
assert [Path(c[-1]).name for c in installs[::2]] == ['devicetest-debug.apk', 'devicetest-release.apk']
assert all(c == ['uninstall', app] for c in installs[1::2])
sequence = calls('sequence.calls')
compile_call, = [c for c in adb if c[0] == 'shell' and c[1].startswith('cmd package compile ')]
assert sequence.index(['-s', 'PX1', *compile_call]) > sequence.index(['-s', 'PX1', *installs[2]])
run_count = 0
for c in adb:
    if c[0] != 'shell' or ' --es sshUrl ' not in c[1]:
        continue
    tokens = shlex.split(c[1])
    urls = [b64decode(tokens[tokens.index(k) + 1]).decode() for k in ('sshUrl', 'httpUrl', 'noFilterUrl')]
    assert urls[0].startswith(f'ssh://fixture@127.0.0.1:{ssh}/') and urls[0].endswith('/site.git')
    assert urls[1:] == [f'https://127.0.0.1:{http}/{p}.git' for p in ('site', 'nofilter')]
    run_count += 1
assert run_count == 4
labels = ['install', 'keygen1', 'run1', '{between}', 'keygen2', 'run2']
assert (evidence / 'summary.txt').read_text().splitlines() == [
    f'pixel-{build}-{label.format(between=between)} PASS'
    for build, between in (('debug', 'reset'), ('release', 'compile')) for label in labels
]
assert (evidence / 'servers-stop.txt').read_text() == 'STOPPED fixture\n'
assert (evidence / 'servers-stop.err').read_text() == 'fixture teardown diagnostic\n'
http_log = (evidence / 'http.log').read_text()
assert http_log.splitlines() == ['synthetic http log', '<redacted>', '<redacted>', '<redacted>']
PY_PIXEL_FULL

for fault in reverse-second-fail install-partial install-fail handoff; do
    pixel_reset
    touch "$dev/$fault"
    expected=2
    if [[ $fault == handoff ]]; then expected=3; fi
    pixel_run "$expected" "$fault"
    python3 - "$t" "$fault" "$app" <<'PY_PIXEL_PARTIAL' || fail_case "partial-setup $fault"
from pathlib import Path
import sys
root = Path(sys.argv[1])
fault, app = sys.argv[2:]
calls = [c.splitlines()[2:] for c in (root / 'adb.calls').read_text().split('---\n') if c]
reverse = [c for c in calls if c[:1] == ['reverse'] and c[1] != '--list']
created = [c[2] for c in reverse if c[1] == '--no-rebind']
assert len(created) == 2 and created[0] != created[1]
removed = [c[2] for c in reverse if c[1] == '--remove']
assert removed == (created[:1] if fault == 'reverse-second-fail' else created)
assert not list((root / 'device').glob('reverse-tcp:*'))
installs = [c for c in calls if c and c[0] in ('install', 'uninstall')]
assert [c[0] for c in installs] == {'reverse-second-fail': [], 'install-fail': ['install'],
                                    'install-partial': ['install', 'uninstall'], 'handoff': ['install', 'uninstall']}[fault]
assert (root / 'device' / app).exists() == (fault == 'handoff')
PY_PIXEL_PARTIAL
    if [[ $fault == install-partial ]]; then
        # Query through the sourced Pixel library, not the fake state file.
        # shellcheck disable=SC2016 # The child Bash takes the script and package as parameters.
        expect_result partial-install-verified-absent 0 '' env WPISNIK_PIXEL_LIB=1 bash -c '
            source "$1" && SERIAL=PX1 package_absent "$2"
        ' _ "$pixel" "$app"
    fi
done
pixel_reset
GATE_FAULT=pixel-wrong-id pixel_run 2 wrong-release-id --only debug
cmp -s -- /dev/null "$t/git-servers.calls" || fail_case wrong-apk-started-fixture
pixel_trace_absent '^(install|--no-rebind)$' || fail_case wrong-apk-device-change
retained=$(sed -n 's/^RETAINED //p' "$t/pixel.out")
grep -Fxq 'release APK has an unexpected application ID' "$retained/prepare.log" || fail_case wrong-apk-reason
# The shared option is checked before any start or stop action.
rc=0
WPISNIK_GS_STOP_WAIT=0 "$here/git-servers.sh" start "$t/refused-state" 18700 18701 >"$t/option.out" 2>"$t/option.err" || rc=$?
[[ $rc == 1 ]] || fail_case invalid-start-option-status
printf 'START refused-before-state\n' | cmp -s -- - "$t/option.out" || fail_case invalid-start-option-receipt
rc=0
WPISNIK_GS_STOP_WAIT=0 "$here/git-servers.sh" stop "$t/refused-state" >"$t/option.out" 2>"$t/option.err" || rc=$?
if [[ $rc != 1 ]] || ! cmp -s -- /dev/null "$t/option.out"; then fail_case invalid-stop-option-protocol; fi

# Ask the same absence check that authorizes a receipt in the Pixel driver.
# shellcheck disable=SC2016 # Expanded by the child Bash.
pixel_lookup=(env WPISNIK_PIXEL_LIB=1 bash -c 'source "$1" && pixel_fixture_absent "$2"' _ "$pixel")
mkdir -- "$t/lookup"
expect_result missing-fixture-entry 0 '' "${pixel_lookup[@]}" "$t/lookup/servers"
expect_result missing-fixture-parent 1 '' "${pixel_lookup[@]}" "$t/uncreated/servers"
touch "$t/lookup/file"
expect_result invalid-fixture-parent 1 '' "${pixel_lookup[@]}" "$t/lookup/file/servers"
ln -s -- "$t/uncreated" "$t/lookup/servers"
expect_result dangling-fixture-entry 1 '' "${pixel_lookup[@]}" "$t/lookup/servers"

pixel_receipt_only() (
    cd -- "$1" && _gate_evidence_integrity "$PWD" &&
        sha256sum -- provenance.txt | cmp -s -- - SHA256SUMS
)

# Exercise the real fixture's refusal protocol using invalid ports before any service can start.
rc=0
"$here/git-servers.sh" start "$t/refused-state" 0 18701 >"$t/refused.out" 2>"$t/refused.err" || rc=$?
[[ $rc == 1 && ! -e $t/refused-state && ! -L $t/refused-state ]] || fail_case fixture-refusal-state
printf 'START refused-before-state\n' | cmp -s -- - "$t/refused.out" || fail_case fixture-refusal-record
pixel_reset
GATE_FAULT=pixel-start-refused pixel_run 2 refused-before-state
grep -Fxq 'PACKAGE=absent REVERSES=removed SERVERS=absent' "$t/pixel.out" || fail_case refused-before-state-cleanup
cmp -s -- <(printf 'start\n') <(grep -Ex 'start|stop' "$t/git-servers.calls") || fail_case refused-before-state-stop
if [[ -z $pixel_evidence || ! -f $pixel_evidence/SHA256SUMS || ! -s $pixel_evidence/provenance.txt ]] ||
    ! grep -Fxq 'OUTCOME=HARNESS_ERROR servers-start' "$pixel_evidence/provenance.txt" ||
    ! grep -Fxq 'SERVERS=absent' "$pixel_evidence/provenance.txt"; then
    fail_case refused-before-state-receipt
fi
if [[ -d $pixel_evidence ]]; then
    pixel_receipt_only "$pixel_evidence" || fail_case refused-before-state-private-logs
fi
pixel_reset
GATE_FAULT=pixel-partial-state pixel_run 2 partial-fixture
[[ -s $pixel_evidence/provenance.txt && -f $pixel_evidence/SHA256SUMS ]] || fail_case partial-fixture-receipt
if [[ -d $pixel_evidence ]]; then
    pixel_receipt_only "$pixel_evidence" || fail_case partial-fixture-private-log
fi
retained=$(sed -n 's/^RETAINED //p' "$t/pixel.out")
[[ -n $retained && -d $retained/servers ]] || fail_case partial-fixture-diagnostics
pixel_reset
touch "$dev/reverse-handoff"
pixel_run 3 reverse-handoff
[[ $(cat "$dev/reverse-tcp:18700" 2>/dev/null) == tcp:19991 ]] || fail_case replaced-mapping-removed
grep -Fq 'REVERSES=left' "$t/pixel.out" || fail_case replaced-mapping-cleanup
pixel_reset
GATE_FAULT=pixel-lost-state pixel_run 3 lost-fixture-state
grep -Fq 'SERVERS=present' "$t/pixel.out" || fail_case unproved-fixture-stop
retained=$(sed -n 's/^RETAINED //p' "$t/pixel.out")
[[ -n $retained && -d $retained/servers.moved && -z $pixel_evidence ]] || fail_case lost-state-retention
finish_check

check=25
python3 - "$t/full-pixel-adb.calls" "$full_pixel_evidence" <<'PY_PIXEL_LOGS' || fail_case phone-log-scope
from pathlib import Path
import sys
trace, evidence = map(Path, sys.argv[1:])
logs = [args[3:] for call in trace.read_text().split('---\n')
        if (args := call.splitlines())[2:3] == ['logcat']]
assert logs and any('-d' in args for args in logs)
for args in logs:
    assert '-c' not in args and '-G' not in args
    if '-d' in args:
        assert '-T' in args and (any(a.startswith(('--pid=', '--uid=')) for a in args)
                                 or args[-2:] == ['-s', 'WpisnikCheck:I'])
assert evidence.is_dir() and not list(evidence.glob('*.full.txt'))
PY_PIXEL_LOGS
finish_check

check=26
for fault in pixel-term-prepare pixel-term-ports; do
    pixel_reset
    GATE_FAULT=$fault pixel_run 2 "$fault" --only debug
    grep -Fxq 'HARNESS_ERROR interrupted' "$t/pixel.out" || fail_case "$fault signal"
    pixel_trace_absent '^(install|uninstall|--no-rebind|--remove|--remove-all)$' || fail_case "$fault device-mutation"
    if [[ $fault == pixel-term-prepare ]]; then
        cmp -s -- /dev/null "$t/git-servers.calls" || fail_case "$fault started-fixture"
    else
        cmp -s -- <(printf 'start\nstop\n') <(grep -Ex 'start|stop' "$t/git-servers.calls") ||
            fail_case "$fault fixture-cleanup"
    fi
done
pixel_reset
touch "$dev/hold-pixel-install"
"$pixel" --only debug >"$t/pixel-term.log" 2>&1 &
pixel_pid=$!
for ((i=0; i<500; i++)); do
    [[ ! -e $dev/install-in-flight ]] || break
    sleep .02
done
[[ -f $dev/install-in-flight ]] || fail_case install-barrier
kill -TERM "$pixel_pid" || fail_case driver-term
touch "$dev/release-pixel-install"
rc=0; wait "$pixel_pid" || rc=$?
# Let any wrongly orphaned driver finish before resetting the fake device.
flock -w 40 "$HOME/.local/state/wpisnik-gate/pixel-PX1.lock" true || fail_case term-lock
[[ $rc == 2 && ! -e $dev/$app ]] || fail_case term-cleanup
grep -Fxq 'HARNESS_ERROR interrupted' "$t/pixel-term.log" || fail_case term-verdict
pixel_trace_absent '^am start ' || fail_case post-interrupt-launch
for fault in pixel-missing-log pixel-wrong-steps pixel-missing-digest; do
    pixel_reset
    GATE_FAULT=$fault pixel_run 2 "$fault" --only debug
    grep -Fxq 'PIXEL GATE PARTIAL debug: FAILED' "$t/pixel.out" || fail_case "$fault verdict"
    [[ -z $pixel_evidence ]] || fail_case "$fault published incomplete evidence"
done
pixel_reset
GATE_FAULT=duplicate pixel_run 2 duplicate-apk --only release
cmp -s -- /dev/null "$t/git-servers.calls" || fail_case duplicate-apk-started-fixture
retained=$(sed -n 's/^RETAINED //p' "$t/pixel.out")
grep -Fxq 'debug and release APKs are identical' "$retained/prepare.log" || fail_case duplicate-apk-reason
pixel_reset
pixel_run 0 only-debug --only debug
grep -Fxq 'PIXEL GATE PARTIAL debug: PASSED' "$t/pixel.out" || fail_case debug-partial-line
rc=0; grep -q '^PIXEL GATE PASSED' "$t/pixel.out" || rc=$?
[[ $rc == 1 ]] || fail_case partial-is-not-full-pass
for key in INSTALLED_release INSTALLED_probe SHA256_probe BYTES_probe SHA256_app BYTES_app; do
    grep -Fxq "$key=-" "$pixel_evidence/provenance.txt" || fail_case "partial provenance $key"
done
pixel_build_tasks() {
    printf '%s\n' :devicetest:assembleDebug :devicetest:assembleRelease '---' | cmp -s -- - "$t/gradlew.calls"
}
pixel_build_tasks || fail_case debug-both-build-tasks
pixel_reset
[[ -f $repo/devicetest/build/outputs/apk/release/devicetest-release.apk ]] || fail_case no-existing-apks
pixel_run 0 only-release --only release
grep -Fxq 'PIXEL GATE PARTIAL release: PASSED' "$t/pixel.out" || fail_case release-partial-line
pixel_build_tasks || fail_case rebuild-existing-apks
awk '/PACKAGE=absent REVERSES=removed SERVERS=absent/ { clean=NR }
     /^PIXEL GATE PASSED$/ { pass=NR } END { exit !(clean && pass > clean) }' "$t/full-pixel.out" || fail_case full-pass-after-cleanup
printf '%s\n' PACKAGE=absent REVERSES=removed SERVERS=absent | cmp -s -- - <(tail -n 3 -- "$full_pixel_evidence/provenance.txt") || fail_case full-cleanup-provenance
for fault in uninstall-stays reverse-remove-fail pixel-servers-left; do
    pixel_reset
    token=SERVERS=present
    case $fault in
        uninstall-stays) touch "$dev/$fault"; token=PACKAGE=present ;;
        reverse-remove-fail) touch "$dev/$fault"; token=REVERSES=left ;;
    esac
    GATE_FAULT=$fault pixel_run 3 "$fault"
    grep -Fq "$token" "$t/pixel.out" || fail_case "$fault cleanup token"
    grep -Fxq 'PIXEL GATE FAILED cleanup' "$t/pixel.out" || fail_case "$fault failure line"
    rc=0; grep -q '^PIXEL GATE PASSED' "$t/pixel.out" || rc=$?
    [[ $rc == 1 ]] || fail_case "$fault falsely passed"
    grep -Fxq "$token" "$pixel_evidence/provenance.txt" || fail_case "$fault provenance"
done
finish_check

exit "$failed"
