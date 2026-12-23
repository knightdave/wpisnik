# shellcheck shell=bash
if ! declare -F gate_selftest_ready >/dev/null || ! gate_selftest_ready; then
    printf '%s\n' 'Use run-device-gate-selftest.sh to run the gate tests.' >&2
    if (return 0 2>/dev/null); then return 2; fi
    exit 2
fi

# The all-groups runner reaches this after the synthetic Pixel gate.
unset GATE_TEST_PIXEL
export ANDROID_HOME=$t/sdk GATE_TEST_REMOTE GATE_FAULT

check=27
driver_case scenario-invalid
driver_run 2 --image newest --scenario nope
no_contact
driver_run 2 --image newest --scenario
no_contact
driver_run 2 --image newest --scenario setup-read --scenario gate
no_contact
reject_reverse() {
    python3 -IB "$repo/tools/emulator/gate-process.py" adb "$t/no-adb-lease" "$@" 2>&1
}
for flag in --remove-all --help; do
    expect_result "scoped-reverse-$flag" 2 'wpisnik-gate-process: ValueError: unsupported scoped adb command' \
        reject_reverse -t 73 reverse "$flag"
done
expect_result scoped-reverse-unpinned 2 'wpisnik-gate-process: ValueError: unsupported scoped adb command' \
    reject_reverse -s emulator-5554 reverse --list
expect_result scoped-reverse-foreign-port 2 'wpisnik-gate-process: ValueError: unsupported scoped adb command' \
    reject_reverse -t 73 reverse --remove tcp:18740
expect_result scoped-reverse-cross-port 2 'wpisnik-gate-process: ValueError: unsupported scoped adb command' \
    reject_reverse -t 73 reverse --no-rebind tcp:18700 tcp:18701
expect_result scoped-transfer-outside-run 2 'wpisnik-gate-process: ValueError: unsupported scoped adb command' \
    reject_reverse -t 73 push "$t/other" /sdcard/Download/other
finish_check

check=28
build_tools=$ANDROID_HOME/build-tools/$(_gate_catalog_version buildTools)
mkdir -p "$build_tools" "$t/prepare/apks"
cp -- "$here/tests/fixtures/keytool" "$fakes/keytool"
cp -- "$here/tests/fixtures/apksigner" "$build_tools/apksigner"
chmod +x "$fakes/keytool" "$build_tools/apksigner"
scenario_tasks=':app:assembleRelease :devicetest:assembleDebug :devicetest:assembleDebugAndroidTest'
(
    scenario_setup_read
    [[ $GRADLE_TASKS == "$scenario_tasks" && $PREPARE == setup_read_prepare && $STEPS == setup_read_steps ]] &&
        [[ ${ARTIFACTS[*]} == 'app=app-scenario.apk devicetest=devicetest-debug.apk instr=devicetest-debug-androidTest.apk' ]] &&
        [[ ${INSTALLS[*]} == 'app=pl.rycerz.wpisnik devicetest=pl.rycerz.wpisnik.devicetest instr=pl.rycerz.wpisnik.devicetest.test' ]] &&
        [[ ${EVIDENCE[*]} == '*-scenario-*.txt' ]]
) || fail_case scenario-interface

fake_gradle_outputs() ( unset GATE_TEST_REMOTE; cd -- "$1" && "$repo/gradlew"; )
fake_gradle_outputs "$t/prepare"
(
    cd -- "$t/prepare" || exit 1
    APKS=$PWD/apks
    setup_read_prepare &&
    printf 'synthetic app-release-unsigned.apk\nS' | cmp -s -- - "$APKS/app-scenario.apk" &&
    cmp -s -- "$APKS/devicetest-debug.apk" devicetest/build/outputs/apk/debug/devicetest-debug.apk &&
    cmp -s -- "$APKS/devicetest-debug-androidTest.apk" devicetest/build/outputs/apk/androidTest/debug/devicetest-debug-androidTest.apk &&
    [[ $(stat -c '%a' sign) == 700 && $(stat -c '%a' sign/scenario.pass) == 600 ]]
) || fail_case scenario-prepare
python3 - "$t" <<'PY_SIGN' || fail_case signing-arguments
from pathlib import Path
import re
import sys
root = Path(sys.argv[1])
password = root / 'prepare/sign/scenario.pass'
secret = password.read_text().strip()
assert re.fullmatch(r'[A-Za-z0-9]{20}', secret)
for name, flag, value in [
    ('keytool', '-storepass:file', str(password)),
    ('apksigner', '--ks-pass', 'file:' + str(password)),
]:
    lines = (root / f'{name}.calls').read_text().splitlines()
    assert lines.count(flag) == 1 and lines[lines.index(flag) + 1] == value, lines
    assert all(secret not in line and 'pass:' not in line.replace('-storepass:file', '') for line in lines)
    assert '-storepass' not in lines
PY_SIGN

scenario_prepare_fault() (
    mkdir -p -- "$t/$1/apks"
    fake_gradle_outputs "$t/$1"
    cd -- "$t/$1" || return 1
    APKS=$PWD/apks
    case $1 in
        missing-instr)
            mv -- devicetest/build/outputs/apk/androidTest/debug/devicetest-debug-androidTest.apk "$t/missing-instr.apk" ;;
        bad-sign) touch "$dev/refuse-signing" ;;
        missing-sdk) unset ANDROID_HOME ;;
    esac
    setup_read_prepare
)
expect_result missing-instr 2 'HARNESS_ERROR build' scenario_prepare_fault missing-instr
expect_result bad-sign 2 'HARNESS_ERROR sign' scenario_prepare_fault bad-sign
expect_result missing-sdk 2 'HARNESS_ERROR sign' scenario_prepare_fault missing-sdk
finish_check

scenario_log() {
    local phase=$1 phase_nonce=$2 variant=${3:-good} i
    local -a phase_names order
    case $phase in
        identity) phase_names=(fixture-identity) ;;
        key) phase_names=(add-site-shown key-card trust-dialog key-not-known) ;;
        read) phase_names=(no-second-dialog folders preview home-list search home-after-restart) ;;
        offline) phase_names=(home-offline search-offline) ;;
    esac
    case $variant in
        early-linkage) record 'java.lang.NoSuchMethodError: x' Runtime 4242 E ;;
        early-hidden) record 'Accessing hidden method Ljava/nio/ByteBuffer;->flip()Ljava/nio/ByteBuffer; (unsupported, reflection, allowed)' Runtime 4242 W ;;
    esac
    record 'process starting' AndroidRuntime 4300
    start "scenario-$phase" 4242 "$phase_nonce"
    if [[ ( ( $phase == key || $phase == identity ) && $variant != no-key ) || $variant == extra-key ]]; then record "$key_record"; fi
    order=("${!phase_names[@]}")
    if [[ $variant == swapped ]]; then order=(1 0 "${order[@]:2}"); fi
    for i in "${order[@]}"; do record "WPISNIK-CHECK $((i + 1)) PASS ${phase_names[i]}: synthetic"; done
    record "WPISNIK-DONE ${#phase_names[@]}/${#phase_names[@]}"
    case $variant in
        linkage) record 'java.lang.NoClassDefFoundError: kotlinx/serialization/KSerializer' Runtime 4300 E ;;
        foreign) record 'unexpected marker source' WpisnikCheck 4300 ;;
        second-start) start "scenario-$phase" 4242 other-nonce ;;
    esac
}

scenario_device() {
    local phase stamp
    touch "$dev/scenario-fixture"
    for phase in key read offline; do
        case $phase in key) stamp=01 ;; read) stamp=11 ;; offline) stamp=21 ;; esac
        scenario_log "$phase" synthetic-nonce | sed "s/^12-03 14:15:16/01-01 00:20:$stamp/" >"$dev/$phase.log"
        printf '%s\n' 'OK (1 test)' 'INSTRUMENTATION_CODE: -1' >"$dev/$phase.instrument"
    done
    # The key phase's final record shares the second of the next clock call.
    sed -i '/WPISNIK-DONE/s/00:20:01/00:20:10/' "$dev/key.log"
}

run_scenario() {
    local cwd=$PWD
    cd -- "$repo" || return 1
    PATH=$t/timeout-bin:$PATH driver_run "$1" --image newest --scenario setup-read --commit "$commit"
    cd -- "$cwd" || return 1
    cleaned
}

check=29
steps='scenario-install scenario-compile scenario-key scenario-read scenario-offline'
labels='app devicetest instr'
printf 'dirty scenario checkout\n' >>"$repo/README.md"
printf 'untracked scenario checkout\n' >"$repo/scenario-untracked"
driver_case scenario-good
scenario_device
run_scenario 0
if [[ ! -s $evidence/summary.txt ]]; then
    cat -- "$t/driver.log"
    fail_case scenario-evidence-unavailable
    exit 1
fi

read -r -a tasks <<<"$scenario_tasks"
printf '%s\n' "${tasks[@]}" '---' | cmp -s -- - "$t/gradlew.calls" || fail_case scenario-gradle-tasks
for step in $steps; do printf 'newest-%s PASS\n' "$step"; done | cmp -s -- - "$evidence/summary.txt" ||
    fail_case scenario-summary
provenance_is "SOURCE=$commit" "TREE=$tree" DIRTY=clean "BYTES_app=$(wc -c <"$t/prepare/apks/app-scenario.apk")"
line_is "umask 077; cd ~/$REMOTE_DIR/runs/$run/src && exec bash tools/emulator/run-device-gate.sh --launch $run newest $commit $tree setup-read" \
    "$t/ssh.calls"
printf '%s\n' "$rundir/src" develop .#emulator --command bash tools/emulator/run-device-gate.sh \
    --remote "$run" newest "$commit" "$tree" setup-read | cmp -s -- - "$t/nix-stage.txt" ||
    fail_case scenario-remote-arguments
while IFS= read -r line; do
    if [[ $line == INSTALLED_* ]]; then provenance_is "$line"; fi
done <"$t/installed.calls"
[[ $(grep -c '^INSTALLED_' "$t/installed.calls") == 3 ]] || fail_case scenario-install-measurements
line_is '01-01 00:20:10.123  4242  4244 I WpisnikCheck: WPISNIK-DONE 4/4' "$evidence/newest-scenario-key.txt"
not_matching 'WPISNIK-DONE 4/4' "$evidence/newest-scenario-read.txt"
not_matching 'WPISNIK-DONE 4/4' "$evidence/newest-scenario-read.full.txt"

python3 - "$t" "$run" "$evidence" <<'PY_E2E' || fail_case scenario-call-sequence
from pathlib import Path
import hashlib
import re
import sys
root, evidence = Path(sys.argv[1]), Path(sys.argv[3])
run = sys.argv[2]
def calls(name):
    return [chunk.splitlines() for chunk in (root / name).read_text().split('\n---\n') if chunk]
prefix = ['-H', '127.0.0.1', '-P', '5037', '-t', '73']
device_calls = [c[6:] for c in calls('adb.calls') if c[:6] == prefix]
assert all(len(c) == 2 for c in device_calls if c[0] == 'shell')
clock = 'e=$(date +%s); while [ "$(date +%s)" = "$e" ]; do sleep 0.1; done; echo $e'
# Boot calls precede the scenario, whose first call repeats the SDK check.
sdk = ['shell', 'getprop ro.build.version.sdk']
device_calls = device_calls[device_calls.index(sdk, device_calls.index(sdk) + 1):]
app = 'pl.rycerz.wpisnik'
tester = app + '.devicetest'
packages = [app, tester, tester + '.test']
apks = ['app-scenario.apk', 'devicetest-debug.apk', 'devicetest-debug-androidTest.apk']
expected = [sdk, ['shell', 'am wait-for-broadcast-idle'], ['shell', 'dumpsys window windows']]
for package, apk in zip(packages, apks):
    expected += [
        ['shell', f'dumpsys package {package}; echo dumpsys-exit=$?'],
        (['install', '--no-incremental', '-t', apk] if package == app else ['install', '-t', apk]),
        ['shell', f'p=$(pm path {package}) && sha256sum "${{p#package:}}"'],
    ]
dexopt = [['shell', f'pm path {app}'], ['shell', 'getprop ro.product.cpu.abi'], ['shell', f'dumpsys package {app}']]
expected += [['shell', f'cmd package compile -m speed -f {app}'], *dexopt]
reverses = [c[2] for c in device_calls if c[:2] == ['reverse', '--no-rebind']]
assert len(reverses) == 2 and reverses[0] != reverses[1]
expected += [['reverse', '--no-rebind', p, p] for p in reverses]
for phase, t0 in [('key', '1201.000'), ('read', '1211.000'), ('offline', '1221.000')]:
    instr = [c for c in device_calls if c[0] == 'shell' and
             f'SetupAndReadScenario#{phase} -e nonce {run}-scenario-{phase} ' in c[1]]
    assert len(instr) == 1, instr
    logcat = ['logcat', '-d', '-v', 'threadtime', '-T', t0]
    expected += [['shell', 'input keyevent KEYCODE_WAKEUP && wm dismiss-keyguard'],
                 ['shell', clock], ['shell', f'pm list packages -U {app}'],
                 ['shell', f'pm list packages -U {tester}'], *instr,
                 ['shell', f'am force-stop {app}'], [*logcat, '--uid=10125,10123'], logcat]
    if phase == 'read':
        expected += [['reverse', '--remove', p] for p in reverses] + [['reverse', '--list']]
expected += dexopt
assert [[*c[:-1], Path(c[-1]).name] if c[0] == 'install' else c for c in device_calls] == expected, device_calls
sequence = calls('sequence.calls')
force = sequence.index([*prefix, 'shell', 'am force-stop ' + app])
read = next(i for i, c in enumerate(sequence) if c[:6] == prefix and 'SetupAndReadScenario#read' in c[-1])
authorize = [c for c in sequence[force + 1:read] if c[:1] == ['authorize']]
assert len(authorize) == 1 and authorize[0][-1] == 'ssh-ed25519 YWJjZA==', authorize
bounds = calls('timeout.calls')
for call in device_calls:
    bound = '60'
    if call[0] == 'install':
        bound = '180'
    elif call[-1] == 'am wait-for-broadcast-idle':
        bound = '120'
    elif call[-1].startswith('cmd package compile '):
        bound = '300'
    elif call[-1].startswith('am instrument '):
        bound = '600'
    assert any(c[:3] == ['-k', '5', bound] and c[-len(call):] == call for c in bounds), (bound, call)
names = {'SHA256SUMS', 'provenance.txt', 'summary.txt', 'sshd.log', 'http.log'}
names.update(f'newest-scenario-{phase}{suffix}.txt'
             for phase in ('key', 'read', 'offline') for suffix in ('', '.full', '.instrument'))
names.update(f'newest-scenario-dexopt-{n}.txt' for n in (1, 2))
assert {p.name for p in evidence.iterdir()} == names
password_hash = (root / 'scenario-pass.sha256').read_text().split()[0]
for f in evidence.iterdir():
    content = f.read_bytes()
    assert not any(s in content for s in (b'synthetic password !', b'c3ludGhldGljCg==', b'scenario.pass')), f
    assert all(hashlib.sha256(word + b'\n').hexdigest() != password_hash
               for word in re.findall(rb'[0-9a-f]{20}', content)), f
assert len(set(re.findall(rb'(?m)^INSTALLED_\w+=([0-9a-f]{64})$', (evidence / 'provenance.txt').read_bytes()))) == 3
PY_E2E

expect_result passing-scenario-bundle 0 "BUNDLE OK $run" scenario_ok "$evidence" newest "$commit" setup-read
mutate_scenario_bundle() (
    local mutation=$1 copy=$t/bundle-$1/$run
    mkdir -- "${copy%/*}"
    cp -a -- "$evidence" "$copy"
    cd -- "$copy" || return 1
    case $mutation in
        no-read) rm -f -- newest-scenario-read.txt ;;
        no-output) rm -f -- newest-scenario-offline.instrument.txt ;;
        empty-full) : >newest-scenario-key.full.txt ;;
        no-done) sed -i '/WPISNIK-DONE 6\/6/d' newest-scenario-read.txt ;;
        duplicate-done) sed -i '/WPISNIK-DONE 4\/4/p' newest-scenario-key.txt ;;
        zero-size) sed -i 's/^BYTES_app=.*/BYTES_app=0/' provenance.txt ;;
        unknown-size) sed -i 's/^BYTES_app=.*/BYTES_app=-/' provenance.txt ;;
    esac
    sha256sum -- ./*.txt ./*.log | sed 's@  \./@  @' >SHA256SUMS
    bundle_ok "$copy" newest "$commit" "$steps" "$labels"
)
for fault in no-read no-output empty-full no-done duplicate-done zero-size unknown-size; do
    expect_result "$fault" 1 'BUNDLE BAD 5: '* mutate_scenario_bundle "$fault"
done
line_is 'dirty scenario checkout' "$repo/README.md"
line_is 'untracked scenario checkout' "$repo/scenario-untracked"

driver_case scenario-wrong-hash
scenario_device
touch "$dev/wrong-scenario-tester-sha"
run_scenario 2
line_is 'newest-scenario-install HARNESS_ERROR installed-apk' "$evidence/summary.txt"
not_matching '^am instrument ' "$t/adb.calls"
finish_check

check=30
check_scenario_scan() {
    local phase=$1 variant=$2 status=$3 result=$4
    scenario_log "$phase" "$nonce" "$variant" >"$t/scenario.log"
    expect_scan "$variant" "$status" "$result" "$t/scenario.log" "scenario-$phase"
}
check_scenario_scan read good 0 PASS
expect_scan wrong-scenario-phase 2 'HARNESS_ERROR start' "$t/scenario.log" scenario-offline
check_scenario_scan read linkage 1 'CHECK_FAILED linkage '*
check_scenario_scan read foreign 2 'HARNESS_ERROR foreign-pid 4300'
check_scenario_scan key no-key 2 'HARNESS_ERROR pubkey'
check_scenario_scan identity good 0 PASS
check_scenario_scan identity no-key 2 'HARNESS_ERROR pubkey'
# An access report cannot substitute an older SDK or a different start for this push.
(
    prefix="$t/access"
    before=$(printf 'a%.0s' {1..40}) base=$(printf 'b%.0s' {1..40}) tip=$(printf 'c%.0s' {1..40})
    printf '%s\n' 'WPISNIK-CHECK 2 PASS local-access: denied then allowed' >"$prefix-enrol.txt"
    write_receipt() {
        printf '%s\n' "seconds $1" "advance $before $base" "publish $2 $tip" \
            "100644 $before src/content/post/ferry-at-dawn.md" >"$prefix-send-server.txt"
    }
    write_receipt 600 "$base"
    _gate_access_history "$prefix" 37 || exit 1
    if _gate_access_history "$prefix" 33; then exit 1; fi
    write_receipt 601 "$base"
    if _gate_access_history "$prefix" 37; then exit 1; fi
    write_receipt 600 "$before"
    if _gate_access_history "$prefix" 37; then exit 1; fi
) || fail_case 'site access receipt'
check_scenario_scan read extra-key 2 'HARNESS_ERROR pubkey'
check_scenario_scan read second-start 2 'HARNESS_ERROR start'
check_scenario_scan read early-linkage 1 'CHECK_FAILED linkage '*
check_scenario_scan read early-hidden 1 'CHECK_FAILED hidden-api '*
check_scenario_scan offline swapped 2 'HARNESS_ERROR checks order 2 expected 1'
finish_check

check=31
# Run the real phase and step reducer against complete log captures. Replace
# only the selected boundary so a successful but silent command is a control.
scenario_step_verdict() (
    local fault=$1
    OUT=$t/verdict-$fault S=$t/verdict-servers
    mkdir -p -- "$OUT" "$S"
    printf '%s\n' SSH_PORT=18700 HTTP_PORT=18701 SRV=/fixture HOST_FP=SHA256:dGVzdA== POSTS=12 GIT_USER=fixture >"$S/env"
    install_measured() {
        printf '%s\n' "$1" >> "$OUT/install-attempts"
        [[ $fault != silent-install ]]
    }
    compile_speed() {
        [[ $fault:$2 != silent-compile:1 && $fault:$2 != silent-recheck:2 ]]
    }
    _gate_authorize() { return 0; }
    dadb() {
        case $1:$2 in
            shell:'input keyevent KEYCODE_WAKEUP && wm dismiss-keyguard') [[ $fault != locked-screen ]] ;;
            --timeout:120)
                [[ $fault != boot-busy ]] && printf '%s\n' 'All broadcast queues are idle!' ;;
            shell:'dumpsys window windows')
                if [[ $fault == boot-windows ]]; then return 1; fi
                printf '%s\n' '  Window #0 Window{abc u0 Launcher}'
                if [[ $fault == boot-anr ]]; then printf '%s\n' '  Window #1 Window{def u0 Application Not Responding: com.android.launcher3}'; fi ;;
            shell:'getprop ro.build.version.sdk') printf '%s\n' "$WANT_SDK" ;;
            shell:'e=$(date '*) printf '%s\n' 100 ;;
            shell:'pm list packages -U %s') printf 'package:%s uid:10123\n' "$3" ;;
            shell:'am force-stop %s'|reverse:--no-rebind|reverse:--remove|reverse:--list) ;;
            --timeout:600) printf '%s\n' 'OK (1 test)' 'INSTRUMENTATION_CODE: -1' ;;
            logcat:-d)
                # The actual setup_read_phase owns these dynamically scoped values.
                # shellcheck disable=SC2154
                scenario_log "$phase" "$nonce"
                if [[ $phase == offline && ( $fault == crash || $fault == silent-scanner ) ]]; then
                    record 'FATAL EXCEPTION: main' AndroidRuntime 4300 E
                fi ;;
            *) return 99 ;;
        esac
    }
    scan_log() {
        if [[ $2 == scenario-offline ]]; then
            case $fault in
                silent-scanner) return 137 ;;
                empty-verdict) return 0 ;;
                nul-verdict) printf 'PA\0SS\n'; return 0 ;;
                pass-nonzero) printf 'PASS\n'; return 1 ;;
                failure-zero) printf 'CHECK_FAILED injected\n'; return 0 ;;
                mismatch-harness) printf 'HARNESS_ERROR injected\n'; return 1 ;;
                multiple-verdicts) printf 'HARNESS_ERROR injected\nPASS\n'; return 2 ;;
                trailing-blank) printf 'PASS\n\n'; return 0 ;;
                explicit-harness) printf 'HARNESS_ERROR injected\n'; return 2 ;;
            esac
        fi
        "$scanner" "$@"
    }
    if [[ $fault == silent-phase ]]; then setup_read_phase() { return 124; }; fi
    setup_read_steps
)

for fault in pass crash boot-busy boot-windows boot-anr locked-screen silent-scanner empty-verdict nul-verdict pass-nonzero failure-zero mismatch-harness multiple-verdicts \
    trailing-blank explicit-harness silent-install silent-compile silent-recheck silent-phase; do
    status=2 step=offline result='HARNESS_ERROR scanner-verdict'
    case $fault in
        pass) status=0 result=PASS ;;
        crash) status=1 result='CHECK_FAILED crash' ;;
        boot-busy) step=install result='HARNESS_ERROR boot-idle' ;;
        boot-windows) step=install result='HARNESS_ERROR boot-windows' ;;
        boot-anr) step=install result='HARNESS_ERROR boot-anr' ;;
        locked-screen) step=key result='HARNESS_ERROR prepare-screen' ;;
        explicit-harness) result='HARNESS_ERROR injected' ;;
        silent-install) step=install result='HARNESS_ERROR step-result' ;;
        silent-compile) step=compile result='HARNESS_ERROR step-result' ;;
        silent-recheck) result='HARNESS_ERROR step-result' ;;
        silent-phase) step=key result='HARNESS_ERROR step-result' ;;
    esac
    expect_result "$fault" "$status" '' scenario_step_verdict "$fault"
    if [[ $fault == boot-* && -e $t/verdict-$fault/install-attempts ]]; then fail_case "$fault installed a package"; fi
    summary=$t/verdict-$fault/summary.txt
    [[ $(tail -n 1 -- "$summary") == "newest-scenario-$step $result" ]] || fail_case "$fault summary"
    if (( status != 0 )); then not_matching "^newest-scenario-$step PASS$" "$summary"; fi
done
for file in newest-scenario-offline.txt newest-scenario-offline.full.txt; do
    capture=$t/verdict-silent-scanner/$file
    if ! grep -Fq 'WPISNIK-DONE 2/2' "$capture" || ! grep -Fq 'FATAL EXCEPTION' "$capture"; then
        fail_case "silent-scanner complete $file"
    fi
done
line_is 'OK (1 test)' "$t/verdict-silent-scanner/newest-scenario-offline.instrument.txt"
line_is 'INSTRUMENTATION_CODE: -1' "$t/verdict-silent-scanner/newest-scenario-offline.instrument.txt"

for fault in failed-instrument empty-log verify reverse-stays uid-refused; do
    driver_case "scenario-$fault"
    scenario_device
    status=2
    case $fault in
        failed-instrument|empty-log)
            sed -i '/^OK (1 test)$/d' "$dev/read.instrument"
            if [[ $fault == empty-log ]]; then
                : >"$dev/read.log"
                result='read HARNESS_ERROR no-log'
            else
                status=1
                result='read CHECK_FAILED instrumentation'
            fi ;;
        verify)
            printf 'verify\n' >"$dev/dexopt"
            result='compile HARNESS_ERROR compile-status x86_64-not-speed' ;;
        reverse-stays)
            touch "$dev/reverse-stays"
            result='read HARNESS_ERROR reverse' ;;
        uid-refused)
            touch "$dev/refuse-scenario-uid"
            result='key HARNESS_ERROR logcat' ;;
    esac
    run_scenario "$status"
    line_is "newest-scenario-$result" "$evidence/summary.txt"
    case $fault in
        failed-instrument) line_is 'newest-scenario-offline PASS' "$evidence/summary.txt" ;;
        verify) not_matching '^am instrument ' "$t/adb.calls" ;;
        *) not_matching '^am instrument .*SetupAndReadScenario#offline ' "$t/adb.calls" ;;
    esac
done
finish_check
