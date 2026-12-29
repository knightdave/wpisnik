#!/usr/bin/env bash
# Emulator gate driver and device checks. Sourcing defines the helper functions.
# The private capture helpers use Bash's dynamically scoped stream variables.
# shellcheck disable=SC2030,SC2031
# shellcheck source-path=SCRIPTDIR
HERE=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
if ! WPISNIK_SCAN_LIB=1 source "$HERE/scan-log.sh" ||
   ! source "$HERE/lib/device.sh" ||
   ! source "$HERE/lib/delivery.sh" ||
   ! source "$HERE/lib/evidence.sh"; then
    if (return 0 2>/dev/null); then return 2; fi
    exit 2
fi

# Every stop and check command runs under bounded: TERM after <seconds>, KILL 5 s later. Nothing can hang.
bounded() { local t=$1; shift; timeout -k 5 "$t" "$@"; }
# True while process $1 exists and is not a zombie.
alive() { local s; s=$(sed 's/.*) //' "/proc/$1/stat" 2>/dev/null) || return 1; [ "${s%% *}" != Z ]; }
# wait_gone <seconds> <test command...>: polls until the test fails (the thing is gone); bounded.
wait_gone() { local n=$(($1 * 2)); shift; while [ "$n" -gt 0 ]; do "$@" || return 0; sleep 0.5; n=$((n - 1)); done; ! "$@"; }

_gate_harness() { printf 'HARNESS_ERROR %s\n' "$*"; return 2; }
_gate_check_failed() { printf 'CHECK_FAILED %s\n' "$*"; return 1; }
# The driver uses the verified source's scenario and fixture scripts. Sourcing
# still only defines helpers; the caller's options, traps and environment stay put.
CHECKOUT=$(cd -P -- "$HERE/../.." && pwd -P)
HOST=wpisnik-emulator REMOTE_DIR=tmp/wpisnik-gate PORT_RANGES='5037 5037 5554 5585 18700 18739'

scenario_gate() {
    GRADLE_TASKS=':devicetest:assembleDebug :devicetest:assembleRelease :gateprobe:assembleDebug :app:assembleRelease'
    PREPARE=gate_prepare
    STEPS=gate_steps
    ARTIFACTS=(debug=devicetest-debug.apk release=devicetest-release.apk probe=gateprobe-debug.apk
        app=app-release-unsigned.apk mapping=release-mapping.txt)
    INSTALLS=(debug=pl.rycerz.wpisnik.devicetest release=pl.rycerz.wpisnik.devicetest probe=pl.rycerz.wpisnik.gateprobe)
    EVIDENCE=(release-mapping.txt servers-stop.txt servers-stop.err '*-debug-*.txt' '*-release-*.txt')
}

scenario_setup_read() {
    GRADLE_TASKS=':app:assembleRelease :devicetest:assembleDebug :devicetest:assembleDebugAndroidTest'
    PREPARE=setup_read_prepare
    STEPS=setup_read_steps
    ARTIFACTS=(app=app-scenario.apk devicetest=devicetest-debug.apk instr=devicetest-debug-androidTest.apk)
    INSTALLS=(app=pl.rycerz.wpisnik devicetest=pl.rycerz.wpisnik.devicetest instr=pl.rycerz.wpisnik.devicetest.test)
    EVIDENCE=('*-scenario-*.txt')
}

# The setup-read scenario with the first frame and a written, sent and delivered post.
scenario_write_send() {
    scenario_setup_read
    STEPS=write_send_steps
    EVIDENCE+=('*-scenario-frame-*.png')
}

_gate_scenario_valid() ( _gate_select_scenario "$1" )

_gate_select_scenario() {
    case $1 in
        gate) scenario_gate ;;
        setup-read) scenario_setup_read ;;
        write-send) scenario_write_send ;;
        share-photos) scenario_setup_read; STEPS=share_photo_steps ;;
        edit-posts) scenario_setup_read; STEPS=edit_post_steps ;;
        site-access) scenario_setup_read; STEPS=site_access_steps ;;
        scheduled-writing) scenario_setup_read; STEPS=delivery_steps ;;
        linked-publishing)
            scenario_setup_read
            STEPS=publishing_steps
            GRADLE_TASKS+=' :gateprobe:assembleDebug'
            ARTIFACTS+=(probe=probe-scenario.apk)
            INSTALLS+=(probe=pl.rycerz.wpisnik.gateprobe) ;;
        *) return 2 ;;
    esac
}

# scenario_ok <evidence directory> <min|newest> <commit> <scenario>: the imported bundle passed every step.
scenario_ok() (
    local names
    if ! _gate_select_scenario "${4-}" || [[ $4 == gate ]]; then printf '%s\n' 'refused: not a scenario with an app'; return 2; fi
    names=${STEPS%_steps}_names
    : "${!names:?no step list}"
    # shellcheck disable=SC2086 # One word per step.
    bundle_ok "$1" "$2" "$3" "$(printf 'scenario-%s ' ${!names})" "${INSTALLS[*]%%=*}"
)

setup_read_prepare() (
    set +x
    local sign=${APKS%/*}/sign file password
    local -a inputs=(app/build/outputs/apk/release/app-release-unsigned.apk
        devicetest/build/outputs/apk/debug/devicetest-debug.apk
        devicetest/build/outputs/apk/androidTest/debug/devicetest-debug-androidTest.apk)
    for file in "${inputs[@]}"; do
        [[ -f $file && ! -L $file ]] || { _gate_harness build; return; }
    done
    cp -- "${inputs[@]}" "$APKS/" || { _gate_harness build; return; }

    local signer
    signer=${ANDROID_HOME-}/build-tools/$(_gate_catalog_version buildTools)/apksigner
    [[ -n ${ANDROID_HOME-} && -x $signer ]] || { _gate_harness sign; return; }
    umask 077
    if ! mkdir -- "$sign" ||
        ! password=$(od -An -N10 -tx1 /dev/urandom | tr -d ' \n') ||
        [[ ! $password =~ ^[0-9a-f]{20}$ ]] ||
        ! printf '%s\n' "$password" >"$sign/scenario.pass"; then
        _gate_harness sign
        return
    fi
    if ! keytool -genkeypair -keystore "$sign/scenario.jks" -storetype PKCS12 -keyalg RSA -keysize 2048 \
        -validity 2 -alias scenario -dname CN=wpisnik-scenario -storepass:file "$sign/scenario.pass" >/dev/null 2>&1 ||
        ! "$signer" sign --ks "$sign/scenario.jks" --ks-pass "file:$sign/scenario.pass" \
            --out "$APKS/app-scenario.apk" "$APKS/app-release-unsigned.apk" >/dev/null 2>&1; then
        _gate_harness sign
        return
    fi
    if [[ ${STEPS:-} == publishing_steps ]]; then
        # The isolated instrumentation may only enter a target sharing its signer.
        "$signer" sign --ks "$sign/scenario.jks" --ks-pass "file:$sign/scenario.pass" \
            --out "$APKS/probe-scenario.apk" gateprobe/build/outputs/apk/debug/gateprobe-debug.apk \
            >/dev/null 2>&1 || { _gate_harness sign; return; }
    fi
)

gate_prepare() {
    local file
    local -a inputs=(devicetest/build/outputs/apk/debug/devicetest-debug.apk
        devicetest/build/outputs/apk/release/devicetest-release.apk
        gateprobe/build/outputs/apk/debug/gateprobe-debug.apk
        app/build/outputs/apk/release/app-release-unsigned.apk)
    local mapping=devicetest/build/outputs/mapping/release/mapping.txt
    for file in "${inputs[@]}" "$mapping"; do
        [[ -f $file && ! -L $file ]] || { _gate_harness build; return; }
    done
    if ! { cp -- "${inputs[@]}" "$APKS/" && cp -- "$mapping" "$APKS/release-mapping.txt" &&
        cp -- "$mapping" "$OUT/release-mapping.txt"; }; then _gate_harness build; fi
}

gate_steps() {
    local debug=0 release=0
    build_sequence debug || debug=$?
    build_sequence release || release=$?
    if (( debug > release )); then return "$debug"; fi
    return "$release"
}

# Removes a directory tree without rm -rf: files with rm -f, then the emptied directories with rmdir, deepest first.
remove_tree() {
    [ -e "$1" ] || return 0
    chmod -R u+w -- "$1" 2>/dev/null || return 1
    find -P "$1" -depth ! -type d -exec rm -f -- {} + 2>/dev/null || return 1
    find -P "$1" -depth -type d -exec rmdir -- {} + 2>/dev/null || return 1
    [ ! -e "$1" ] && [ ! -L "$1" ]
}

# The emulator host's lock: the directory lock.d holding one file, owner, with the run id. It is born complete (a new
# directory renamed into place, which never replaces an existing lock) and taking it again with the same run id
# succeeds, so a lost answer is recovered by asking again. A lock of another run is never taken over.
# lock_take <state dir> <run id>: prints TAKEN, BUSY <owner> or ERROR.
lock_take() {
    local st=$1 id=$2 new=$1/lock.new-$2 oid=''
    mkdir -p -- "$st" || { echo ERROR; return; }
    if [[ ! -e $st/lock.d && ! -L $st/lock.d ]] && mkdir -- "$new"; then
        if printf '%s\n' "$id" >"$new/owner"; then mv -T --update=none-fail -- "$new" "$st/lock.d" 2>/dev/null || :; fi
        if [[ -d $new ]]; then rm -f -- "$new/owner"; rmdir -- "$new" || :; fi
    fi
    if [[ -d $st/lock.d && ! -L $st/lock.d && -f $st/lock.d/owner && ! -L $st/lock.d/owner ]]; then
        read -r oid <"$st/lock.d/owner" || oid=''
    fi
    if [[ $oid == "$id" ]]; then echo TAKEN
    elif [[ -n $oid ]]; then echo "BUSY $oid"
    elif [[ -e $st/lock.d || -L $st/lock.d ]]; then echo 'BUSY unknown'
    else echo ERROR; fi
}

# lock_release <state dir> <run id>: RELEASED, ABSENT, NOT-OURS or ERROR. Moves the lock away first, so lock.d never
# exists empty.
lock_release() (
    if ! _gate_ancestors "$1" || ! _gate_dir "$1"; then echo ERROR; return; fi
    if [[ ! -e $1/lock.d && ! -L $1/lock.d ]]; then echo ABSENT; return; fi
    if ! _gate_dir "$1/lock.d" || ! lock_owned "$1" "$2"; then echo NOT-OURS; return; fi
    unset GLOBIGNORE
    shopt -s dotglob nullglob
    local -a entries=("$1/lock.d/"*)
    [[ ${#entries[@]} == 1 ]] || { echo ERROR; return; }
    mv -T --update=none-fail -- "$1/lock.d" "$1/lock.old-$2" 2>/dev/null || { echo ERROR; return; }
    rm -f -- "$1/lock.old-$2/owner"
    if rmdir -- "$1/lock.old-$2" 2>/dev/null; then echo RELEASED; else echo ERROR; fi
)

lock_owned() {
    local oid=''
    [[ -d $1/lock.d && ! -L $1/lock.d && -f $1/lock.d/owner && ! -L $1/lock.d/owner ]] &&
        read -r oid <"$1/lock.d/owner" && [[ $oid == "$2" ]]
}

# present, absent (the nearest existing ancestor is a searchable directory) or unknown (could not tell).
path_state() {
    local d
    if [[ -e $1 || -L $1 ]]; then echo present; return; fi
    d=$(dirname -- "$1") && [[ -n $d ]] || { echo unknown; return; }
    while [[ ! -e $d && ! -L $d ]]; do
        [[ $d != . && $d != / ]] || { echo unknown; return; }
        d=$(dirname -- "$d") && [[ -n $d ]] || { echo unknown; return; }
    done
    if [[ -d $d && ! -L $d && -x $d ]]; then echo absent; else echo unknown; fi
}

# LISTENERS=<comma separated ports in the ranges>, LISTENERS=none, or LISTENERS=unknown when any step failed: the
# listing, its parsing (every local address must end in :<port>), sorting or joining. Each step's own status counts.
listeners_now() {
    local l p
    # A bare return in an EXIT trap can inherit the failed stage's status.
    # All three outcomes are reported in the value read by ports_state.
    l=$(bounded 10 ss -Hltn) || { echo LISTENERS=unknown; return 0; }
    if [[ -z $l ]]; then echo LISTENERS=none; return 0; fi
    p=$(awk -v r="$1" 'BEGIN { n = split(r, a, " ") }
      NF < 5 || $4 !~ /:[0-9]+$/ { bad = 1; exit }
      { p = $4; sub(/.*:/, "", p); for (i = 1; i < n; i += 2) if (p + 0 >= a[i] && p + 0 <= a[i + 1]) print p + 0 }
      END { exit bad }' <<<"$l") || { echo LISTENERS=unknown; return 0; }
    p=$(sort -un <<<"$p") || { echo LISTENERS=unknown; return 0; }
    p=$(paste -sd, - <<<"$p") || { echo LISTENERS=unknown; return 0; }
    [[ $p =~ ^([0-9]+(,[0-9]+)*)?$ ]] || { echo LISTENERS=unknown; return 0; }
    echo "LISTENERS=${p:-none}"
}

# What is left on the emulator host, independent of any record the run kept. One token per fact.
# The port comparison permits pre-existing listeners, but never on either selected fixture port.
ports_state() {
    local before=,$2, l p result=closed
    l=$(listeners_now "$1") || l=''
    l=${l#LISTENERS=}
    if [[ ! $l =~ ^(none|[0-9]+(,[0-9]+)*)$ || ! $2 =~ ^(none|[0-9]+(,[0-9]+)*)$ ]]; then
        echo open
        return 0
    fi
    local -a ports
    IFS=, read -r -a ports <<<"$l"
    for p in "${ports[@]}"; do
        [[ $p == none ]] || { [[ $before == *",$p,"* && $p != "$3" && $p != "$4" ]] || result=open; }
    done
    echo "$result"
}

# probe <root> <id> <ranges> <ports before> <ssh port or -> <http port or ->.
probe() {
    [[ $# == 6 ]] || return 2
    local run=$2 d=$1/runs/$2 name re r u a b
    for name in EMULATOR ADB SERVERS; do
        case $name in
            EMULATOR) re="[-]avd wpisnik-gate-$run( |$)" ;;
            ADB) re='adb (-P 503[7]|-L acceptfd:[0-9]+) nodaemon' ;;
            SERVERS) re="runs/$run/servers/supervise[.]py" ;;
        esac
        r=0
        u=$(id -u) && [[ $u =~ ^[0-9]+$ ]] || u=''
        if [[ -n $u ]]; then bounded 10 pgrep -u "$u" -f -- "$re" >/dev/null || r=$?; else r=3; fi
        case $r in 0) echo "$name=present" ;; 1) echo "$name=absent" ;; *) echo "$name=unknown" ;; esac
    done
    a=$(path_state "$d/avd/wpisnik-gate-$run.avd") b=$(path_state "$d/avd/wpisnik-gate-$run.ini")
    if [[ $a == absent && $b == absent ]]; then echo AVD=absent
    elif [[ $a == present || $b == present ]]; then echo AVD=present
    else echo AVD=unknown; fi
    echo "PORTS=$(ports_state "$3" "$4" "$5" "$6")"
}

free_port() { local o; o=$(bounded 10 ss -Hltn "sport = :$1") || { _gate_harness ports; return; }; [[ -z $o ]]; }

# The callers use a fresh HOME, a fixed checkout and no inherited Git settings.
_gate_git() {
    local home=$1
    shift
    # env -i also excludes settings not reported by --local-env-vars (e.g. GIT_ATTR_SOURCE).
    env -i "PATH=$PATH" "HOME=$home" LC_ALL=C GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null \
        GIT_TERMINAL_PROMPT=0 GIT_NO_REPLACE_OBJECTS=1 GIT_NO_LAZY_FETCH=1 GIT_OPTIONAL_LOCKS=0 git "$@"
}

_gate_clear_git_env() {
    local vars
    vars=$(_gate_git "$1" -C "$2" rev-parse --local-env-vars) || return 2
    # shellcheck disable=SC2086 # Git emits variable names, one per line.
    unset $vars
    export GIT_NO_REPLACE_OBJECTS=1
}

_gate_id() { [[ $1 =~ ^[0-9]{8}-[0-9]{6}-[0-9a-f]{4}$ ]]; }
_gate_sha() { [[ $1 =~ ^[0-9a-f]{40}$ ]]; }
# Only owner-controlled directories may participate in a run. Do not repair
# the permissions of an existing shared path as part of admission.
_gate_safe_dir() {
    local mode
    [[ -d $1 && ! -L $1 ]] && mode=$(stat -c '%a' -- "$1") &&
        [[ $mode =~ ^[0-7]{3,4}$ ]] && (( (8#$mode & 8#022) == 0 ))
}
_gate_dir() { [[ -O $1 ]] && _gate_safe_dir "$1"; }
_gate_ancestors() {
    local path
    path=$(realpath -es -- "$1") && [[ $(realpath -e -- "$1") == "$path" ]] || return 1
    while :; do
        _gate_safe_dir "$path" && { [[ -O $path ]] || [[ $(stat -c '%u' -- "$path") == 0 ]]; } || return 1
        [[ $path != / ]] || return 0
        path=${path%/*}
        path=${path:-/}
    done
}
_gate_roots() { _gate_ancestors "$1" && _gate_dir "$1/.." && _gate_dir "$1" && _gate_dir "$1/.state"; }
_gate_run_owned() {
    local d=$1/runs/$2 marker=''
    _gate_roots "$1" && _gate_dir "$1/.state/lock.d" && _gate_dir "$1/runs" && _gate_dir "$d" &&
        [[ -f $d/.wpisnik-run && ! -L $d/.wpisnik-run && -O $d/.wpisnik-run ]] &&
        read -r marker <"$d/.wpisnik-run" && [[ $marker == "$2" ]]
}

# Commands sent by the build host. No source file runs until the index matches.
_gate_remote_lock() {
    local base=$1 p
    if ! _gate_ancestors "$HOME" || ! _gate_dir "$HOME"; then echo ERROR; return; fi
    for p in "$HOME/tmp" "$base" "$base/.state"; do
        if [[ ! -e $p && ! -L $p ]]; then mkdir -- "$p" 2>/dev/null || :; fi
        _gate_dir "$p" || { echo ERROR; return; }
    done
    if [[ -e $base/.state/lock.d || -L $base/.state/lock.d ]]; then
        _gate_dir "$base/.state/lock.d" || { echo ERROR; return; }
    fi
    lock_take "$base/.state" "$2"
}

_gate_remote_create() {
    local base=$1 id=$2 d=$1/runs/$2 other
    _gate_roots "$base" && lock_owned "$base/.state" "$id" || return 2
    if [[ ! -e $base/runs && ! -L $base/runs ]]; then mkdir -- "$base/runs" || return 2; fi
    _gate_dir "$base/runs" || return 2
    for other in "$base"/runs/*; do
        [[ -d $other && ! -L $other ]] && _gate_id "${other##*/}" && [[ $other != "$d" ]] || continue
        printf 'STALE-RUN %s\n' "${other##*/}"
    done
    mkdir -m 700 -- "$d" || return 2
    printf '%s\n' "$id" >"$d/.wpisnik-run" || return 2
    # Report ownership before the child directories: partial creation is still ours.
    printf 'OWNED %s\n' "$id"
    mkdir -- "$d/src" "$d/home" "$d/avd"
}

_gate_remote_tree() {
    local base=$1 id=$2 expected=$3 d=$1/runs/$2 tree
    _gate_sha "$expected" && _gate_run_owned "$base" "$id" && lock_owned "$base/.state" "$id" &&
        _gate_dir "$d/src" && _gate_dir "$d/home" || return 2
    _gate_git "$d/home" -C "$d/src" init -q --template= --object-format=sha1 &&
        _gate_git "$d/home" -C "$d/src" add -A &&
        tree=$(_gate_git "$d/home" -C "$d/src" write-tree) && _gate_sha "$tree" || return 2
    printf '%s\n' "$tree"
    [[ $tree == "$expected" ]] || return 2
}

_gate_remote_export_ready() {
    local base=$1 id=$2 out=$1/runs/$2/out
    _gate_run_owned "$base" "$id" && lock_owned "$base/.state" "$id" && _gate_dir "$out" && _gate_dir "$out/export"
}

_gate_remote_remove() {
    local base=$1 id=$2 created=$3 d=$1/runs/$2
    _gate_roots "$base" && lock_owned "$base/.state" "$id" || return 2
    if [[ $(path_state "$d") == absent ]]; then echo absent; return; fi
    [[ $created == yes ]] && _gate_run_owned "$base" "$id" && remove_tree "$d" &&
        [[ $(path_state "$d") == absent ]] && echo absent
}

# ---------------------------------------------------------------- Emulator host
stage_die() {
    # Add new operator-facing reasons to the read_stage_report allowlist.
    STAGE_OUTCOME="HARNESS_ERROR $1"
    printf '%s\n' "$STAGE_OUTCOME"
    exit 2
}

stage_interrupted() {
    if [[ $STAGE_FINISHING == no && ( $STAGE_INTERRUPTED == yes || -e $GATE_CONTROL/cancel ) ]]; then
        STAGE_INTERRUPTED=yes
        stage_die interrupted
    fi
}

# The launcher owns the SSH input for the entire session. After admission the
# stage alone handles its sticky cancellation request, including in its waits.
watch_cancel() {
    until [[ -e $GATE_CONTROL/cancel ]]; do sleep .5; done
    bounded 5 python3 -IB "$HERE/gate-process.py" term "$STAGE_OWNER" "$STAGE_OWNER_START" 2>/dev/null || :
}

# Capture the start time without forking between launch and inspection. The
# stream must still be a child of the launching shell, not a recycled PID.
child_start() {
    local raw
    local -a fields
    IFS= read -r raw 2>/dev/null <"/proc/$1/stat" || return 1
    read -r -a fields <<<"${raw##*) }"
    [[ ${fields[0]-} != Z && ${fields[19]-} =~ ^[0-9]+$ && ( $2 == - || ${fields[1]-} == "$2" ) ]] || return 1
    printf -v "$3" '%s' "${fields[19]}"
}

scope_spawn() {
    local kind=$1 name=$2 limit=$3
    shift 3
    ( exec setsid python3 -IB "$HERE/gate-process.py" run "$GATE_SCOPES/$name" \
        "$STAGE_OWNER" "$STAGE_OWNER_START" "$kind" "$limit" "$@" ) \
        <&0 {STAGE_STDOUT}>&- {STAGE_STDERR}>&- &
    SCOPE_PID[$name]=$!
}

scope_reaped() {
    local name=$1 pid=${SCOPE_PID[$1]-} owner proof status=0
    [[ -n $pid ]] || return 0
    # Signal 0 only queries liveness. Wait only for a finished Bash job, even
    # if a live supervisor already published its ECHILD witness.
    if kill -0 "$pid" 2>/dev/null; then return 1; fi
    [[ -f $GATE_SCOPES/$name.owner && -f $GATE_SCOPES/$name.reaped ]] || return 2
    owner=$(<"$GATE_SCOPES/$name.owner") proof=$(<"$GATE_SCOPES/$name.reaped")
    [[ $owner == "$pid "* && $owner == "$proof" ]] || return 2
    wait "$pid" 2>/dev/null || status=$?
    unset 'SCOPE_PID[$name]'
    if [[ $# == 2 ]]; then printf -v "$2" '%s' "$status"; fi
}

scope_stop() {
    local name=$1 deadline=$((SECONDS + 12))
    [[ -n ${SCOPE_PID[$name]-} ]] || return 0
    : >"$GATE_SCOPES/$name.stop" || return 1
    until scope_reaped "$name"; do
        (( $? == 1 && SECONDS < deadline )) || return 1
        sleep .1
    done
}

# The supervisor's command deadline starts shutdown, not a guarantee of exit.
# Give its TERM/KILL cycle time to reap, but bound the stage's own wait even
# inside signal-ignoring teardown. Leave unfinished scopes for scope_stop.
stage_command() {
    local name=$1 limit=$2 rc=0 deadline=$((SECONDS + $2 + 8))
    shift 2
    stage_interrupted
    scope_spawn transient "$name" "$limit" "$@"
    until scope_reaped "$name" rc; do
        [[ $? == 1 ]] || return 2
        stage_interrupted
        (( SECONDS < deadline )) || return 124
        sleep .1
    done
    stage_interrupted
    return "$rc"
}

# The fixture starter's leader may finish while Task 8's deliberately
# persistent services remain in its scope. Only fixture stop ends that scope.
stage_fixture_result() {
    local deadline=$((SECONDS + $1)) state
    until [[ -f $GATE_SCOPES/fixture.result ]]; do
        if [[ ${2-} != cleanup ]]; then stage_interrupted; fi
        (( SECONDS < deadline )) || return 2
        sleep .1
    done
    state=$(<"$GATE_SCOPES/fixture.result")
    [[ $state =~ ^[0-9]{1,3}$ ]] || return 2
    if [[ ${2-} != cleanup ]]; then stage_interrupted; return "$state"; fi
}

stage_adb() {
    local limit=$1
    shift
    bounded "$limit" env -u ANDROID_LOG_TAGS python3 -IB "$HERE/gate-process.py" adb "$GATE_SCOPES/adb" "$@"
}

# Resolve the serial to a never-reused ID in the pinned foreground server.
# Correlate that listing with the owned console and the established transport.
stage_boot() {
    local list next link name answer sdk_level sdk_model sdk_fingerprint id transport_re
    transport_re=$'^List of devices attached\nemulator-5554[[:blank:]]+device([[:blank:]]+[^[:space:]]+)*[[:blank:]]+transport_id:([1-9][0-9]*)$'
    while :; do
        [[ ! -e $GATE_SCOPES/emulator.result ]] || return 2
        list=$(stage_adb 10 devices -l) || return 2
        list=${list//$'\r'/}
        if [[ $list =~ $transport_re ]]; then
            id=${BASH_REMATCH[2]}
            link=$(stage_link) || return 2
            name=$(stage_adb 10 -s "$SERIAL" emu avd name) || return 2
            name=${name//$'\r'/}
            [[ $name == "$AVD" || $name == "$AVD"$'\nOK' ]] || return 2
            next=$(stage_adb 10 devices -l) || return 2
            [[ ${next//$'\r'/} == "$list" && $(stage_link) == "$link" ]] || return 2
            TRANSPORT_ID=$id
            break
        fi
        [[ $list == 'List of devices attached' || $list =~ ^$'List of devices attached\nemulator-5554'[[:blank:]]+offline([[:blank:]]+[^[:space:]]+)*$ ]] || return 2
        sleep 1
    done
    # A transport disappearance is fatal, not an invitation to select another.
    while :; do
        answer=$(dadb --timeout 10 shell 'getprop sys.boot_completed') || return 2
        [[ ${answer//$'\r'/} != 1 ]] || break
        sleep 1
    done
    # Verify the guest itself through the selected transport before the first write.
    name=$(dadb --timeout 10 shell 'getprop ro.boot.qemu.avd_name') || return 2
    [[ ${name%$'\r'} == "$AVD" ]] || return 2
    dadb shell 'setprop log.tag.adbd S' && dadb logcat -G 16M &&
        sdk_level=$(dadb shell 'getprop ro.build.version.sdk') &&
        sdk_fingerprint=$(dadb shell 'getprop ro.build.fingerprint') &&
        sdk_model=$(dadb shell 'getprop ro.product.model') || return 2
    measure IMAGE "$IMAGE_ID" && measure SERIAL "$SERIAL" && measure SDK "${sdk_level//$'\r'/}" &&
        measure FINGERPRINT "${sdk_fingerprint//$'\r'/}" && measure MODEL "${sdk_model//$'\r'/}" &&
        printf '%s\n' "$TRANSPORT_ID" >"$GATE_SCOPES/transport"
}

stage_link() {
    bounded 10 python3 -IB "$HERE/gate-process.py" transport "$GATE_SCOPES/emulator" "$GATE_SCOPES/adb"
}

delete_avd() {
    [[ $AVD_ATTEMPT == yes ]] || return 0
    stage_command avd-delete 120 avdmanager delete avd -n "$AVD" >>"$OUT/avdmanager.log" 2>&1 </dev/null || :
    [[ -z ${SCOPE_PID[avd-delete]-} && $(path_state "$ANDROID_AVD_HOME/$AVD.avd") == absent &&
        $(path_state "$ANDROID_AVD_HOME/$AVD.ini") == absent ]]
}

export_run() {
    local list path digest
    local -a files
    if [[ $FIXTURE_ATTEMPT == yes ]]; then
        [[ $S == "$RUN_PATH/servers" ]] && _gate_dir "$S" && _gate_dir "$OUT" || return 2
        # Check the producing command before taking any of its output. Preserve
        # every complete line, including spaces, backslashes and empty fields.
        list=$(evidence_files) && [[ -n $list ]] && mapfile -t files <<<"$list" || return 2
        for path in "${files[@]}"; do
            if [[ ${path%/*} == "$OUT" && ${path##*/} != . && ${path##*/} != .. ]]; then continue; fi
            if [[ $path == "$S/http.log" ]]; then continue; fi
            if [[ $path == "$S/sshd/sshd.log" ]] && _gate_dir "$S/sshd"; then continue; fi
            return 2
        done
        export_evidence "$OUT/export" "${files[@]}" || return 2
    else
        files=("$OUT/provenance.txt")
        # Nothing else tells why a build failed.
        if [[ ${STAGE_OUTCOME-} == 'HARNESS_ERROR build' && -f $OUT/gradle.log ]]; then files+=("$OUT/gradle.log"); fi
        S='' export_evidence "$OUT/export" "${files[@]}" || return 2
    fi
    digest=$(sha256sum <"$OUT/export/SHA256SUMS") || return 2
    printf 'EXPORT %s %s\n' "$RUN_ID" "${digest%% *}"
}

stage_finish() {
    local rc=$1 work=absent emu=absent adb=absent servers=absent avd=absent ports line scope_name
    trap - EXIT
    trap '' HUP INT TERM PIPE
    STAGE_FINISHING=yes
    set +e
    # A signal can reach us inside stage_command with stdout redirected to a
    # private build/start log. Cleanup protocol always uses the SSH stream.
    exec 1>&"$STAGE_STDOUT" 2>&"$STAGE_STDERR"
    for scope_name in build prepare accel avd-create boot steps; do
        scope_stop "$scope_name" || work=present
    done
    scope_stop emulator || emu=present
    scope_stop adb || adb=present
    if [[ $FIXTURE_ATTEMPT == yes ]]; then
        # Do not race the starter's own transactional teardown. On cancellation
        # stop just its leader first, not its Task 8 services.
        : >"$GATE_SCOPES/fixture.cancel"
        if ! stage_fixture_result 20 cleanup; then servers=present
        elif [[ -e $S/.wpisnik-servers || -L $S/.wpisnik-servers ]]; then
            # Preserve the Task 8 stop record and its scope verbatim.
            if ! _gate_dir "$S" || ! stage_command fixture-stop 240 "$HERE/git-servers.sh" stop "$S" \
                >"$OUT/servers-stop.txt" 2>"$OUT/servers-stop.err"; then
                servers=present
            elif ! tail -n 1 -- "$OUT/servers-stop.txt" | cmp -s - <(printf 'STOPPED\n') &&
                 ! tail -n 1 -- "$OUT/servers-stop.txt" | cmp -s - <(printf 'STOPPED fixture\n'); then
                servers=present
            fi
        fi
        scope_stop fixture-stop || work=present
        scope_stop fixture || work=present
    fi
    if [[ $work == absent && $emu == absent ]]; then
        delete_avd || avd=present
        scope_stop avd-delete || work=present
    elif [[ $AVD_ATTEMPT == yes ]]; then avd=present; fi
    if [[ $STAGE_BASELINE == not-taken ]]; then
        # No service has been attempted. The host still compares against its
        # pre-run baseline; here we only require a readable listener listing.
        ports=open
        if [[ $(listeners_now "$PORT_RANGES") != LISTENERS=unknown ]]; then ports=closed; fi
    else
        ports=$(ports_state "$PORT_RANGES" "$STAGE_BASELINE" "$SSH_PORT_SELECTED" "$HTTP_PORT_SELECTED")
    fi
    scope_stop cancel-watch || work=present
    if [[ $STAGE_INTERRUPTED == yes ]]; then STAGE_OUTCOME='HARNESS_ERROR interrupted' rc=2
    elif [[ -z $STAGE_OUTCOME ]]; then
        if [[ $rc == 0 && $STEPS_DONE == yes ]]; then STAGE_OUTCOME=PASS
        else
            if [[ -f $OUT/summary.txt ]]; then
                while IFS= read -r line; do
                    line=${line#* }
                    case $line in
                        'HARNESS_ERROR '*) STAGE_OUTCOME=$line; break ;;
                        'CHECK_FAILED '*)
                            STAGE_OUTCOME=${STAGE_OUTCOME:-$line}
                            # A scenario's later harness error outranks its earlier check failure.
                            [[ $SCENARIO != gate ]] || break ;;
                    esac
                done <"$OUT/summary.txt"
            fi
            STAGE_OUTCOME=${STAGE_OUTCOME:-HARNESS_ERROR steps}
            if [[ $rc != 1 && $rc != 2 ]]; then rc=2; fi
        fi
    fi
    local -a facts=("EMULATOR=$emu" "ADB=$adb" "SERVERS=$servers" "AVD=$avd" "PORTS=$ports")
    printf 'CLEANUP %s %s\n' "$RUN_ID" "${facts[*]}"
    if [[ $work != absent ]]; then
        printf '%s\n' 'HARNESS_ERROR workers'
        exit 2  # Unknown quiescence: do not write into, export or authorize removal of this run.
    fi
    if ! record_provenance "$STAGE_OUTCOME" "${facts[@]}" >/dev/null; then
        printf '%s\n' 'HARNESS_ERROR provenance'
        exit 2
    fi
    if [[ $emu != absent || $adb != absent || $servers != absent ]] || ! export_run; then
        printf '%s\n' 'HARNESS_ERROR export'
        if (( rc < 2 )); then rc=2; fi
    fi
    exit "$rc"
}

# A cancelled realization never entered the stage. Its own ECHILD witness
# makes this minimal export safe; the host still does its independent checks.
launch_cancelled() {
    local RUN_ID=$1 IMAGE=$2 SOURCE=$3 TREE=$4 DIRTY=clean OUT=$6/out APKS='' FIXTURE_ATTEMPT=no ports=open
    printf '%s\n' 'HARNESS_ERROR interrupted'
    mkdir -m 700 -- "$OUT" || return 2
    _gate_select_scenario "$5" || return 2
    if [[ $(listeners_now "$PORT_RANGES") != LISTENERS=unknown ]]; then ports=closed; fi
    local -a facts=(EMULATOR=absent ADB=absent SERVERS=absent AVD=absent "PORTS=$ports")
    printf 'CLEANUP %s %s\n' "$RUN_ID" "${facts[*]}"
    if ! record_provenance 'HARNESS_ERROR interrupted' "${facts[@]}" >/dev/null || ! export_run; then
        _gate_harness export
    fi
    return 2
}

# Run from the verified archive. Set the private HOME before Nix evaluates
# the flake. Only PATH and the explicit run environment cross this boundary.
launch_stage() {
    local root=$HOME/$REMOTE_DIR run_home rc=0 read_status interrupted=no
    local deadline=$((SECONDS + 7200)) reap_deadline=0 cancel_deadline=0 pulse=$((SECONDS + 5))
    if [[ $# == 4 ]]; then set -- "$@" gate; fi
    if [[ $# != 5 ]] || ! _gate_id "$1" || [[ $2 != min && $2 != newest ]] ||
        ! _gate_sha "$3" || ! _gate_sha "$4" || ! _gate_scenario_valid "${5-}" || ! _gate_run_owned "$root" "$1" ||
        ! lock_owned "$root/.state" "$1" || [[ $CHECKOUT != "$root/runs/$1/src" || $(pwd -P) != "$CHECKOUT" ]]; then
        _gate_harness remote-entry
        return
    fi
    run_home=$root/runs/$1/home
    umask 077
    GATE_SCOPES=$run_home/.launch
    STAGE_OWNER=$BASHPID
    declare -Ag SCOPE_PID=()
    if ! _gate_dir "$run_home" || ! command -v python3 >/dev/null || ! mkdir -- "$GATE_SCOPES" "$run_home/xdg" ||
        ! mkdir -- "$run_home/tmp" "$run_home/xdg/"{cache,config,data,state,runtime} ||
        ! child_start "$STAGE_OWNER" - STAGE_OWNER_START; then
        _gate_harness setup
        return
    fi
    trap 'interrupted=yes' INT TERM HUP
    trap '' PIPE
    exec {STAGE_STDOUT}>&1 {STAGE_STDERR}>&2
    # Keep SSH output descriptors out of the Nix/stage scope. If it cannot
    # reap, orphaned supervisors can keep protecting their children without
    # pinning the SSH connection open. Replay the stage protocol at exit.
    scope_spawn launch nix 7200 env -i PATH="$PATH" HOME="$run_home" LC_ALL=C WPISNIK_GATE_ROOT="$root" TMPDIR="$run_home/tmp" \
        XDG_CONFIG_HOME="$run_home/xdg/config" XDG_CACHE_HOME="$run_home/xdg/cache" XDG_DATA_HOME="$run_home/xdg/data" \
        XDG_STATE_HOME="$run_home/xdg/state" XDG_RUNTIME_DIR="$run_home/xdg/runtime" \
        GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1 GIT_NO_REPLACE_OBJECTS=1 GIT_TERMINAL_PROMPT=0 \
        nix develop .#emulator --command bash tools/emulator/run-device-gate.sh --remote "$@" \
        </dev/null >"$GATE_SCOPES/stdout" 2>"$GATE_SCOPES/stderr"
    while :; do
        if (( SECONDS >= deadline )); then interrupted=yes; fi
        if [[ $interrupted == yes && ! -e $GATE_SCOPES/cancel ]]; then
            # Either cancellation closes startup admission, or the stage has
            # already claimed it and will consume the same sticky request.
            ln -sT -- stop "$GATE_SCOPES/handoff" 2>/dev/null || :
            : >"$GATE_SCOPES/cancel" || :
        fi
        if scope_reaped nix rc; then break; fi
        if (( reap_deadline == 0 )) && { [[ -f $GATE_SCOPES/nix.result ||
                ( $interrupted == yes && $(readlink -- "$GATE_SCOPES/handoff") != stage ) ]] ||
                ! kill -0 "${SCOPE_PID[nix]}" 2>/dev/null; }; then
            reap_deadline=$((SECONDS + 12))
        fi
        # An admitted stage owns its teardown. Bound the launcher's wait as
        # well, even if the stage itself is stopped and never returns to Bash.
        if [[ $interrupted == yes ]] && (( cancel_deadline == 0 )); then
            cancel_deadline=$((SECONDS + 600))
        fi
        if (( (reap_deadline && SECONDS >= reap_deadline) || (cancel_deadline && SECONDS >= cancel_deadline) )); then
            # Every transmitted prefix must be safe if SSH disconnects.
            # Only the proved path below may relay the stage's export record.
            unproved_stage_facts "$1" "$GATE_SCOPES/stdout"
            printf '%s\n' 'HARNESS_ERROR workers'
            return 2
        fi
        if (( SECONDS >= pulse )); then
            printf 'HEARTBEAT %s\n' "$1" || interrupted=yes
            pulse=$((SECONDS + 5))
        fi
        if [[ $interrupted == yes ]]; then sleep .1
        else
            read_status=0
            IFS= read -r -t .1 _ || read_status=$?
            # STOP or EOF, not a timed-out read, cancels the run.
            if (( read_status <= 128 )); then interrupted=yes; fi
        fi
    done
    if [[ -e $GATE_SCOPES/cancel && $(readlink -- "$GATE_SCOPES/handoff") == stop ]]; then
        launch_cancelled "$@" "$root/runs/$1"
        return
    fi
    bounded 5 cat -- "$GATE_SCOPES/stdout" || { printf '\n%s\n' 'HARNESS_ERROR workers'; return 2; }
    return "$rc"
}

remote_stage() {
    local root=${WPISNIK_GATE_ROOT-} answer p rc=0 deadline
    # Re-source the verified driver for each supervised scenario command.
    # shellcheck disable=SC2016 # Expanded inside the worker Bash.
    local worker='source "$1"; _gate_select_scenario "$2" || exit 2; shift 2; "$@"'
    local driver=$HERE/run-device-gate.sh
    if [[ $# != 5 || $root != /*/tmp/wpisnik-gate || $HOME != "$root/runs/${1-}/home" ]] ||
        ! _gate_id "$1" || [[ $2 != min && $2 != newest ]] ||
        ! _gate_sha "$3" || ! _gate_sha "$4" || ! _gate_scenario_valid "${5-}" || ! _gate_run_owned "$root" "$1" ||
        ! lock_owned "$root/.state" "$1" || ! _gate_dir "$root/runs/$1/src" ||
        [[ $(pwd -P) != "$root/runs/$1/src" || $HERE != "$root/runs/$1/src/tools/emulator" ]] ||
        ! _gate_dir "$HOME/.launch" || ! python3 -IB "$HERE/gate-process.py" handoff "$HOME/.launch" 2>/dev/null ||
        ! mkdir -m 700 -- "$root/runs/$1/out" 2>/dev/null; then
        _gate_harness remote-entry
        return
    fi
    RUN_ID=$1 IMAGE=$2 SOURCE=$3 TREE=$4 SCENARIO=$5 DIRTY=clean
    RUN_PATH=$root/runs/$RUN_ID OUT=$root/runs/$RUN_ID/out APKS=$root/runs/$RUN_ID/out/apks
    AVD=wpisnik-gate-$RUN_ID S=$RUN_PATH/servers
    AVD_ATTEMPT=no FIXTURE_ATTEMPT=no STAGE_INTERRUPTED=no STAGE_FINISHING=no STEPS_DONE=no STAGE_OUTCOME=''
    STAGE_BASELINE=not-taken SSH_PORT_SELECTED=- HTTP_PORT_SELECTED=-
    declare -Ag SCOPE_PID=()
    STAGE_OWNER=$BASHPID
    child_start "$STAGE_OWNER" - STAGE_OWNER_START || { _gate_harness setup; return; }
    export RUN_ID IMAGE OUT APKS S AVD STAGE_OWNER STAGE_OWNER_START GATE_SCOPES=$OUT/.scopes GATE_CONTROL=$HOME/.launch
    mkdir -m 700 -- "$GATE_SCOPES" || { _gate_harness setup; return; }
    _gate_select_scenario "$5" || return 2
    exec {STAGE_STDOUT}>&1 {STAGE_STDERR}>&2
    trap 'stage_finish "$?"' EXIT
    trap 'STAGE_INTERRUPTED=yes' INT TERM HUP
    exec </dev/null
    ulimit -c 0 || stage_die core
    scope_spawn transient cancel-watch 7200 bash -euo pipefail -c "$worker" bash "$driver" "$5" watch_cancel
    stage_interrupted

    if ! _gate_dir "$RUN_PATH/home" || ! _gate_dir "$RUN_PATH/avd"; then stage_die setup; fi
    export HOME=$RUN_PATH/home ANDROID_AVD_HOME=$RUN_PATH/avd
    _gate_clear_git_env "$HOME" "$CHECKOUT" || stage_die setup
    export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_TERMINAL_PROMPT=0
    export ANDROID_USER_HOME=$HOME/android ANDROID_EMULATOR_HOME=$HOME/android
    export XDG_CONFIG_HOME=$HOME/xdg/config XDG_CACHE_HOME=$HOME/xdg/cache XDG_DATA_HOME=$HOME/xdg/data
    export XDG_STATE_HOME=$HOME/xdg/state XDG_RUNTIME_DIR=$HOME/xdg/runtime
    export GRADLE_USER_HOME=$HOME/gradle TMPDIR=$HOME/tmp ANDROID_TMP=$HOME/tmp TMP=$HOME/tmp TEMP=$HOME/tmp
    export JAVA_TOOL_OPTIONS="-Duser.home='$HOME' -Djava.io.tmpdir='$TMPDIR' -XX:-UsePerfData"
    # No long-lived Gradle/Kotlin daemon with its cwd inside this run.
    export GRADLE_OPTS="${GRADLE_OPTS-} -Dorg.gradle.daemon=false -Dorg.gradle.project.kotlin.compiler.execution.strategy=in-process"
    unset ANDROID_ADB_SERVER_ADDRESS ANDROID_ADB_SERVER_PORT ADB_SERVER_SOCKET ANDROID_SERIAL ADB_VENDOR_KEYS ADB_TRACE
    mkdir -p -- "$APKS" "$ANDROID_USER_HOME" "$XDG_RUNTIME_DIR" "$TMPDIR" || stage_die setup
    # shellcheck disable=SC2086 # scenario interface is a fixed list of task words.
    stage_command build 1200 ./gradlew $GRADLE_TASKS >"$OUT/gradle.log" 2>&1 || stage_die build
    stage_command prepare 120 bash -euo pipefail -c "$worker" bash "$driver" "$5" "$PREPARE" >"$OUT/prepare.log" 2>&1 || {
        if [[ $(<"$OUT/prepare.log") == 'HARNESS_ERROR sign' ]]; then stage_die sign; fi
        stage_die build
    }
    stage_interrupted

    answer=$(listeners_now "$PORT_RANGES") || answer=LISTENERS=unknown
    STAGE_BASELINE=${answer#LISTENERS=}
    [[ $STAGE_BASELINE != unknown ]] || stage_die ports
    for p in 5037 5554 5555; do free_port "$p" >/dev/null || stage_die ports; done
    for (( p=18700; p<=18739; p++ )); do
        rc=0
        free_port "$p" >/dev/null || rc=$?
        case $rc in
            0) if [[ $SSH_PORT_SELECTED == - ]]; then SSH_PORT_SELECTED=$p; else HTTP_PORT_SELECTED=$p; break; fi ;;
            1) ;;
            *) stage_die ports ;;
        esac
    done
    [[ $HTTP_PORT_SELECTED != - ]] || stage_die ports
    printf 'PORT-PAIR %s %s %s\n' "$RUN_ID" "$SSH_PORT_SELECTED" "$HTTP_PORT_SELECTED"
    stage_interrupted
    # Even a failed or interrupted start may have written fixture secrets.
    FIXTURE_ATTEMPT=yes
    scope_spawn fixture fixture 240 "$HERE/git-servers.sh" start "$S" "$SSH_PORT_SELECTED" "$HTTP_PORT_SELECTED" \
        >"$OUT/servers-start.log" 2>&1
    stage_fixture_result 248 || stage_die servers

    scope_spawn adb adb 7200 </dev/null >"$OUT/adb-server.log" 2>&1
    deadline=$((SECONDS + 15))
    until [[ -f $GATE_SCOPES/adb.lease ]]; do
        stage_interrupted
        [[ ! -e $GATE_SCOPES/adb.result && $SECONDS -lt $deadline ]] || stage_die adb
        sleep .1
    done
    stage_command accel 60 emulator -accel-check >"$OUT/accel-check.txt" 2>&1 || stage_die boot
    if ! IMAGE_ID=$(image_for "$IMAGE") || ! WANT_SDK=$(sdk_for "$IMAGE"); then stage_die image; fi
    export IMAGE_ID WANT_SDK
    [[ $(path_state "$ANDROID_AVD_HOME/$AVD.ini") == absent && $(path_state "$ANDROID_AVD_HOME/$AVD.avd") == absent ]] || stage_die avd
    AVD_ATTEMPT=yes
    stage_command avd-create 300 avdmanager create avd -n "$AVD" -k "$IMAGE_ID" -d pixel_7 \
        < <(printf 'no\n') >"$OUT/avdmanager.log" 2>&1 || stage_die avd
    stage_interrupted
    for p in 5554 5555; do free_port "$p" >/dev/null || stage_die ports; done

    # Keep writable emulator state inside the run directory.
    local -a envs=()
    local v
    for v in PATH HOME ANDROID_HOME ANDROID_SDK_ROOT ANDROID_USER_HOME ANDROID_EMULATOR_HOME ANDROID_AVD_HOME ANDROID_TMP \
        TMPDIR TMP TEMP XDG_CONFIG_HOME XDG_CACHE_HOME XDG_DATA_HOME XDG_STATE_HOME XDG_RUNTIME_DIR; do
        [[ -z ${!v-} ]] || envs+=("$v=${!v}")
    done
    scope_spawn transient emulator 7200 env -i "${envs[@]}" emulator -avd "$AVD" -port 5554 -no-window -no-audio -no-snapshot \
        -wipe-data -no-boot-anim -no-metrics -crash-report-mode disabled -accel on -gpu swiftshader_indirect \
        -cores 4 -memory 4096 </dev/null >"$OUT/emulator.log" 2>&1
    export SERIAL=emulator-5554 HOSTADDR=10.0.2.2
    stage_command boot 300 bash -euo pipefail -c "$worker" bash "$driver" "$5" stage_boot >"$OUT/boot.log" 2>&1 || {
        if [[ $? == 124 || -f $GATE_SCOPES/emulator.result ]]; then stage_die boot; fi
        stage_die adb
    }
    IFS= read -r TRANSPORT_ID <"$GATE_SCOPES/transport" && [[ $TRANSPORT_ID =~ ^[1-9][0-9]*$ ]] || stage_die adb
    export TRANSPORT_ID
    rc=0
    stage_command steps 3600 bash -euo pipefail -c "$worker" bash "$driver" "$5" "$STEPS" >"$OUT/steps.log" 2>&1 || rc=$?
    STEPS_DONE=yes
    exit "$rc"
}

# ---------------------------------------------------------------- Build host
rsh() { bounded "$1" ssh -o BatchMode=yes -o ServerAliveInterval=15 -o ServerAliveCountMax=4 "$HOST" "${@:2}"; }

# Send the checked function bodies over stdin, never from a remote checkout.
rsh_fn() {
    local fn=$1
    shift
    {
        # shellcheck disable=SC2016 # Expanded by the remote shell.
        printf '%s\n' 'umask 077; export LC_ALL=C; cd -P -- "$HOME" || exit 2'
        declare -f bounded remove_tree lock_take lock_release lock_owned path_state listeners_now ports_state probe \
            _gate_id _gate_sha _gate_git _gate_safe_dir _gate_ancestors _gate_dir _gate_roots _gate_run_owned "$fn"
        printf '%q ' "$fn" "$@"
        printf '\n'
    } | rsh 90 bash -s
}

take_remote_lock() {
    local id=$1 answer='' _
    _gate_id "$id" || { _gate_harness lock; return; }
    for _ in 1 2; do
        answer=$(rsh_fn _gate_remote_lock "$REMOTE_DIR" "$id" 2>/dev/null) || answer=''
        [[ -z $answer ]] || break
    done
    case $answer in
        TAKEN) return 0 ;;
        BUSY\ *)
            local owner=${answer#BUSY }
            _gate_id "$owner" || owner=unknown
            printf 'HARNESS_ERROR lock owner=%s\n' "$owner"
            return 2 ;;
        *) printf '%s\n' 'HARNESS_ERROR lock'; return 3 ;;
    esac
}

driver_die() { HOST_OUTCOME="HARNESS_ERROR $*"; printf '%s\n' "$HOST_OUTCOME"; exit 2; }

driver_interrupt() {
    INTERRUPTED=yes
    if [[ -n $CONTROL_OUT ]]; then
        printf 'STOP\n' >&"$CONTROL_OUT" || :
        printf '%s\n' 'Cancellation requested'
    elif [[ $STAGE_SENT != yes ]]; then
        driver_die interrupted
    fi
}

run_remote() {
    local rc=0 scenario=${1:-gate} launch_suffix=''
    _gate_scenario_valid "$scenario" || return 2
    # Older commits have a four-argument launcher for the default gate.
    if [[ $scenario != gate ]]; then launch_suffix=" $scenario"; fi
    mkfifo -m 600 -- "$LOCAL_TMP/control" || return 2
    # Keep SSH's stdin open without a real terminal and without giving the SSH
    # process a copy of the write end. Host death closes it automatically.
    exec {CONTROL_OUT}<>"$LOCAL_TMP/control" || return 2
    STAGE_SENT=yes
    # shellcheck disable=SC2029 # All interpolated arguments have fixed grammars.
    rsh 7900 "umask 077; cd ~/$REMOTE_DIR/runs/$RUN_ID/src && exec bash tools/emulator/run-device-gate.sh --launch $RUN_ID $IMAGE $SOURCE $TREE$launch_suffix" \
        <"$LOCAL_TMP/control" >"$LOCAL_TMP/remote.log" 2>/dev/null {CONTROL_OUT}>&- &
    local child=$! completed
    while :; do
        rc=0
        wait -p completed "$child" || rc=$?
        # On an interrupted wait Bash leaves completed unset. The job can
        # already be gone when the trap returns, with its status still available.
        if [[ ! -v completed ]] && (( rc > 128 )); then continue; fi
        break
    done
    exec {CONTROL_OUT}>&-
    CONTROL_OUT=''
    return "$rc"
}

short_manifest() (
    OUT=$LOCAL_TMP/short APKS=''
    mkdir -- "$OUT" || return 2
    record_provenance "$HOST_OUTCOME" || return 2
    S='' export_evidence "$OUT/export" "$OUT/provenance.txt" && import_evidence "$OUT/export" "$RUN_ID"
)

import_remote() {
    local rc=$1 digest manifest=$LOCAL_TMP/export/provenance.txt
    rsh_fn _gate_remote_export_ready "$REMOTE_DIR" "$RUN_ID" && mkdir -- "$LOCAL_TMP/export" &&
        bounded 120 rsync -r -e 'ssh -o BatchMode=yes' -- "$HOST:$REMOTE_DIR/runs/$RUN_ID/out/export/" "$LOCAL_TMP/export/" &&
        [[ -f $LOCAL_TMP/export/SHA256SUMS && ! -L $LOCAL_TMP/export/SHA256SUMS && -f $manifest && ! -L $manifest ]] &&
        digest=$(sha256sum <"$LOCAL_TMP/export/SHA256SUMS") && [[ ${digest%% *} == "$EXPORT_HASH" ]] || return 2
    awk -F= -v id="$RUN_ID" -v source="$SOURCE" -v tree="$TREE" -v rc="$rc" '
        $1 ~ /^(RUN_ID|SOURCE|TREE|DIRTY|OUTCOME)$/ { seen[$1]++; value[$1] = substr($0, length($1)+2) }
        END {
            if (seen["RUN_ID"] != 1 || value["RUN_ID"] != id || seen["SOURCE"] != 1 || value["SOURCE"] != source ||
                seen["TREE"] != 1 || value["TREE"] != tree || seen["DIRTY"] != 1 || value["DIRTY"] != "clean" ||
                seen["OUTCOME"] != 1 || ((rc == 0) != (value["OUTCOME"] == "PASS"))) exit 2
        }
    ' "$manifest" && import_evidence "$LOCAL_TMP/export" "$RUN_ID"
}

# Decode a bounded snapshot using the host parser and emit only validated
# resource facts. Partial or duplicate cleanup records are discarded there.
unproved_stage_facts() (
    local RUN_ID=$1 STAGE_FACTS='' SSH_PORT_SELECTED=- HTTP_PORT_SELECTED=-
    local HOST_OUTCOME EXPORT_HASH
    read_stage_report < <(bounded 5 head -c 65536 -- "$2") >/dev/null
    if [[ $SSH_PORT_SELECTED != - && $HTTP_PORT_SELECTED != - ]]; then
        printf 'PORT-PAIR %s %s %s\n' "$RUN_ID" "$SSH_PORT_SELECTED" "$HTTP_PORT_SELECTED"
    fi
    if [[ -n $STAGE_FACTS ]]; then printf 'CLEANUP %s %s\n' "$RUN_ID" "$STAGE_FACTS"; fi
)

read_stage_report() {
    local line pair port_re='187[0-3][0-9]' cleanup_re tail='' export_count=0 cleanup_count=0 pairs=0
    cleanup_re='^(EMULATOR=(absent|present)) (ADB=(absent|present)) (SERVERS=(absent|present)) (AVD=(absent|present)) (PORTS=(closed|open))$'
    while IFS= read -r line; do
        tail=$line
        case $line in
            "EXPORT $RUN_ID "*)
                export_count=$((export_count + 1))
                EXPORT_HASH=${line#"EXPORT $RUN_ID "} ;;
            "CLEANUP $RUN_ID "*)
                cleanup_count=$((cleanup_count + 1))
                STAGE_FACTS=${line#"CLEANUP $RUN_ID "} ;;
            "PORT-PAIR $RUN_ID "*)
                pairs=$((pairs + 1))
                pair=${line#"PORT-PAIR $RUN_ID "}
                if [[ $pair =~ ^($port_re)\ ($port_re)$ && ${BASH_REMATCH[1]} != "${BASH_REMATCH[2]}" ]]; then
                    SSH_PORT_SELECTED=${BASH_REMATCH[1]} HTTP_PORT_SELECTED=${BASH_REMATCH[2]}
                else pairs=2; fi ;;
            'HARNESS_ERROR '*)
                # Print only known diagnostics from the fixed driver protocol.
                case $line in
                    'HARNESS_ERROR remote-entry'|'HARNESS_ERROR core'|'HARNESS_ERROR setup'|'HARNESS_ERROR build'|'HARNESS_ERROR sign'|\
                    'HARNESS_ERROR servers'|'HARNESS_ERROR adb'|'HARNESS_ERROR boot'|'HARNESS_ERROR avd'|\
                    'HARNESS_ERROR image'|'HARNESS_ERROR evidence'|'HARNESS_ERROR provenance'|'HARNESS_ERROR export'|\
                    'HARNESS_ERROR ports'|'HARNESS_ERROR workers'|'HARNESS_ERROR interrupted')
                        HOST_OUTCOME=$line; printf '[wpisnik-emulator] %s\n' "$line" ;;
                esac ;;
        esac
    done
    # read leaves a partial final line in the variable on EOF. That is not
    # a completed final protocol record, even if a manifest preceded it.
    if [[ -n $line ]]; then tail=''; fi
    if [[ $cleanup_count != 1 || ! $STAGE_FACTS =~ $cleanup_re ]]; then STAGE_FACTS=''; fi
    if [[ $export_count != 1 || ! $EXPORT_HASH =~ ^[0-9a-f]{64}$ || $tail != "EXPORT $RUN_ID $EXPORT_HASH" ||
        -z $STAGE_FACTS || $pairs -gt 1 ]]; then EXPORT_HASH=''; fi
}

postcheck() {
    local report='' r i facts_re
    local -a facts=(EMULATOR=unknown ADB=unknown SERVERS=unknown AVD=unknown PORTS=open) stage
    RUNDIR_RESULT=kept LOCK_RESULT=held
    if [[ $LOCK_STATUS == taken ]]; then
        report=$(rsh_fn probe "$REMOTE_DIR" "$RUN_ID" "$PORT_RANGES" "$HOST_BASELINE" \
            "$SSH_PORT_SELECTED" "$HTTP_PORT_SELECTED" 2>/dev/null) || report=''
        facts_re=$'^EMULATOR=(absent|present|unknown)\nADB=(absent|present|unknown)\nSERVERS=(absent|present|unknown)\nAVD=(absent|present|unknown)\nPORTS=(closed|open)$'
        if [[ $report =~ $facts_re ]]; then mapfile -t facts <<<"$report"; fi
        # A failed owned stop (e.g. a surviving descendant from Task 8) is
        # not overruled by a process-name probe that cannot see that failure.
        if [[ -n $STAGE_FACTS ]]; then
            read -r -a stage <<<"$STAGE_FACTS"
            for i in "${!facts[@]}"; do
                case ${stage[i]} in *=present|PORTS=open) facts[i]=${stage[i]} ;; esac
            done
        fi
        if [[ ${facts[*]} == 'EMULATOR=absent ADB=absent SERVERS=absent AVD=absent PORTS=closed' && $IMPORTED == yes &&
            ( $REMOTE_IMPORTED == yes || $STAGE_SENT == no ) ]]; then
            r=$(rsh_fn _gate_remote_remove "$REMOTE_DIR" "$RUN_ID" "$RUN_CREATED" 2>/dev/null) || r=''
            if [[ $r == absent ]]; then
                RUNDIR_RESULT=absent
                r=$(rsh_fn lock_release "$REMOTE_DIR/.state" "$RUN_ID" 2>/dev/null) || r=''
                if [[ $r == RELEASED ]]; then LOCK_RESULT=released; fi
            fi
        fi
    fi
    printf '%s\n' "${facts[@]}" "RUNDIR=$RUNDIR_RESULT" "LOCK=$LOCK_RESULT"
    [[ $LOCK_RESULT == released ]]
}

driver_finish() {
    local rc=$1
    trap - EXIT
    trap '' INT TERM HUP PIPE
    set +e
    if [[ -n $CONTROL_OUT ]]; then exec {CONTROL_OUT}>&-; fi
    if [[ $STAGE_SENT == yes && -n $EXPORT_HASH ]]; then
        if import_remote "$rc" >/dev/null 2>&1; then IMPORTED=yes REMOTE_IMPORTED=yes
        else
            HOST_OUTCOME='HARNESS_ERROR export'
            printf '%s\n' "$HOST_OUTCOME"
            rc=2
        fi
    fi
    if [[ $IMPORTED == no ]]; then
        if [[ $STAGE_SENT == yes && $HOST_OUTCOME == 'HARNESS_ERROR remote' ]]; then printf '%s\n' "$HOST_OUTCOME"; fi
        if short_manifest >/dev/null 2>&1; then IMPORTED=yes
        else printf '%s\n' 'HARNESS_ERROR export'; rc=2; fi
        if (( rc < 2 )); then rc=2; fi
    fi
    if ! postcheck && [[ $LOCK_STATUS != busy ]]; then rc=3; fi
    if [[ $IMPORTED == yes ]]; then printf 'EVIDENCE %s/%s\n' "${WPISNIK_EVIDENCE%/}" "$RUN_ID"; fi
    remove_tree "$LOCAL_TMP" >/dev/null 2>&1 || :
    exit "$rc"
}

main() {
    export LC_ALL=C
    shopt -u nocasematch
    umask 077
    if [[ ${1-} == --launch ]]; then shift; launch_stage "$@"; return; fi
    if [[ ${1-} == --remote ]]; then shift; remote_stage "$@"; return; fi

    local commit='' SCENARIO='' top status answer row rc=0 lock_dir=$HOME/.local/state/wpisnik-gate lock_fd git_home
    IMAGE=''
    while (( $# )); do
        case $1 in
            --image)
                if [[ -n $IMAGE || ( ${2-} != min && ${2-} != newest ) ]]; then
                    printf '%s\n' 'refused: --image needs min or newest'; return 2
                fi
                IMAGE=$2 ;;
            --scenario)
                if [[ -n $SCENARIO ]] || ! _gate_scenario_valid "${2-}"; then
                    printf '%s\n' 'refused: --scenario needs gate, setup-read, write-send, share-photos, edit-posts, site-access, scheduled-writing or linked-publishing and may appear once'; return 2
                fi
                SCENARIO=$2 ;;
            --commit)
                if [[ -n $commit ]] || ! _gate_sha "${2-}"; then
                    printf '%s\n' 'refused: --commit needs a full commit id'; return 2
                fi
                commit=$2 ;;
            *) printf '%s\n' 'refused: expected --image min|newest [--scenario gate|setup-read|write-send|share-photos|edit-posts|site-access|scheduled-writing|linked-publishing] [--commit <sha>]'; return 2 ;;
        esac
        shift 2
    done
    if [[ -z $IMAGE ]]; then printf '%s\n' 'refused: --image is required'; return 2; fi
    if ! { mkdir -p -- "$lock_dir" "$HOME/tmp" && exec {lock_fd}>"$lock_dir/lock" && flock -n "$lock_fd"; } 2>/dev/null; then
        printf '%s\n' 'refused: local gate lock is busy or unavailable'; return 2
    fi
    LOCAL_TMP=$(mktemp -d -- "$HOME/tmp/wpisnik-gate.XXXXXX") || return 2
    trap 'remove_tree "$LOCAL_TMP" >/dev/null 2>&1 || :' EXIT
    git_home=$LOCAL_TMP/git-home
    mkdir -- "$git_home" && _gate_clear_git_env "$git_home" "$CHECKOUT" || return 2
    if ! top=$(_gate_git "$git_home" -C "$CHECKOUT" rev-parse --show-toplevel 2>/dev/null) || [[ $top != "$CHECKOUT" ]]; then
        printf '%s\n' 'refused: not the gate checkout'; return 2
    fi
    if [[ -z $commit ]]; then
        if ! status=$(_gate_git "$git_home" -C "$CHECKOUT" status --porcelain --untracked-files=all 2>/dev/null) || [[ -n $status ]]; then
            printf '%s\n' 'refused: checkout must be clean without --commit'; return 2
        fi
        SOURCE=$(_gate_git "$git_home" -C "$CHECKOUT" rev-parse --verify 'HEAD^{commit}' 2>/dev/null) || return 2
    else
        if ! _gate_git "$git_home" -C "$CHECKOUT" cat-file -e "$commit^{commit}" 2>/dev/null ||
            [[ $(_gate_git "$git_home" -C "$CHECKOUT" cat-file -t "$commit" 2>/dev/null) != commit ]]; then
            printf '%s\n' 'refused: --commit needs a full commit id'; return 2
        fi
        SOURCE=$commit
    fi
    TREE=$(_gate_git "$git_home" -C "$CHECKOUT" rev-parse --verify "$SOURCE^{tree}" 2>/dev/null) &&
        _gate_sha "$SOURCE" && _gate_sha "$TREE" || return 2
    DIRTY=-
    RUN_ID=$(date +%Y%m%d-%H%M%S)-$(od -An -N2 -tx1 /dev/urandom | tr -d ' \n')
    _gate_id "$RUN_ID" || return 2
    WPISNIK_EVIDENCE=${WPISNIK_EVIDENCE:-$CHECKOUT/build/device-gate}
    if [[ $WPISNIK_EVIDENCE != /* ]]; then WPISNIK_EVIDENCE=$PWD/$WPISNIK_EVIDENCE; fi
    SCENARIO=${SCENARIO:-gate}
    _gate_select_scenario "$SCENARIO" || return 2
    HOST_OUTCOME='HARNESS_ERROR remote' HOST_BASELINE=unknown LOCK_STATUS=unknown RUN_CREATED=no STAGE_SENT=no
    CONTROL_OUT='' INTERRUPTED=no STAGE_FACTS='' EXPORT_HASH='' SSH_PORT_SELECTED=- HTTP_PORT_SELECTED=-
    IMPORTED=no REMOTE_IMPORTED=no
    printf 'RUN %s\n' "$RUN_ID"
    trap 'driver_finish "$?"' EXIT
    trap driver_interrupt INT TERM HUP

    if answer=$(take_remote_lock "$RUN_ID"); then LOCK_STATUS=taken
    else
        rc=$?
        if [[ $rc == 2 ]]; then LOCK_STATUS=busy; fi
        HOST_OUTCOME='HARNESS_ERROR lock'
        printf '%s\n' "$answer"
        return "$rc"
    fi
    answer=$(rsh_fn listeners_now "$PORT_RANGES" 2>/dev/null) || answer=''
    [[ $answer =~ ^LISTENERS=(none|[0-9]+(,[0-9]+)*)$ ]] || driver_die ports
    HOST_BASELINE=${answer#LISTENERS=}
    rc=0
    answer=$(rsh_fn _gate_remote_create "$REMOTE_DIR" "$RUN_ID" 2>/dev/null) || rc=$?
    while IFS= read -r row; do
        if [[ $row == "OWNED $RUN_ID" ]]; then RUN_CREATED=yes
        elif [[ $row == 'STALE-RUN '* ]] && _gate_id "${row#STALE-RUN }"; then printf '%s\n' "$row"; fi
    done <<<"$answer"
    [[ $rc == 0 && $RUN_CREATED == yes ]] || driver_die remote-setup
    if ! { _gate_git "$git_home" -C "$CHECKOUT" archive --format=tar "$SOURCE" |
        rsh 120 "umask 077; exec tar -x -f - -C $REMOTE_DIR/runs/$RUN_ID/src"; } >/dev/null 2>&1; then driver_die source-archive; fi
    if ! answer=$(rsh_fn _gate_remote_tree "$REMOTE_DIR" "$RUN_ID" "$TREE" 2>/dev/null) || [[ $answer != "$TREE" ]]; then
        _gate_sha "$answer" || answer=-
        driver_die source-tree "$answer"
    fi
    DIRTY=clean
    rc=0
    run_remote "$SCENARIO" || rc=$?
    if [[ -f $LOCAL_TMP/remote.log ]]; then read_stage_report <"$LOCAL_TMP/remote.log"; fi
    # Once dispatched, cancellation is a request to the remote worker. The
    # stage freezes its result on entry to teardown; a later STOP cannot
    # retroactively change the exit status of a completed, verified export.
    if [[ $INTERRUPTED == yes && -z $EXPORT_HASH ]]; then HOST_OUTCOME='HARNESS_ERROR interrupted'; rc=2
    elif [[ $rc != 0 && $rc != 1 && $rc != 2 ]]; then rc=2; fi
    return "$rc"
}

if ! (return 0 2>/dev/null); then
    set -euo pipefail
    main "$@"
fi
