#!/usr/bin/env bash
# Emulator gate driver and device checks. Sourcing defines the helper functions.
# The private capture helpers use Bash's dynamically scoped stream variables.
# shellcheck disable=SC2030,SC2031
HERE=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
# shellcheck source=tools/emulator/scan-log.sh
WPISNIK_SCAN_LIB=1 source "$HERE/scan-log.sh" || return 2

# Lifecycle helpers from the emulator fixture.
# Every stop and check command runs under bounded: TERM after <seconds>, KILL 5 s later. Nothing can hang.
bounded() { local t=$1; shift; timeout -k 5 "$t" "$@"; }
# True while process $1 exists and is not a zombie.
alive() { local s; s=$(sed 's/.*) //' "/proc/$1/stat" 2>/dev/null) || return 1; [ "${s%% *}" != Z ]; }
# wait_gone <seconds> <test command...>: polls until the test fails (the thing is gone); bounded.
wait_gone() { local n=$(($1 * 2)); shift; while [ "$n" -gt 0 ]; do "$@" || return 0; sleep 0.5; n=$((n - 1)); done; ! "$@"; }

_gate_harness() { printf 'HARNESS_ERROR %s\n' "$*"; return 2; }
_gate_check_failed() { printf 'CHECK_FAILED %s\n' "$*"; return 1; }
_gate_app() { printf '%s\n' pl.rycerz.wpisnik.devicetest; }
_gate_probe() { printf '%s\n' pl.rycerz.wpisnik.gateprobe; }

dadb() {
    local LC_ALL=C limit=60 format rest arg count=0 cmd
    if [[ ${1-} == --timeout ]]; then
        [[ ${2-} =~ ^[1-9][0-9]{0,3}$ ]] || { _gate_harness dadb-timeout; return; }
        limit=$2
        shift 2
    fi
    if [[ ${1-} == shell ]]; then
        [[ $# -ge 2 ]] || { _gate_harness dadb-shell; return; }
        format=$2 rest=$2
        shift 2
        while [[ $rest == *%* ]]; do
            rest=${rest#*%}
            case $rest in
                s*) count=$((count + 1)) ;;
                %*) ;;
                *) _gate_harness dadb-shell; return ;;
            esac
            rest=${rest:1}
        done
        [[ $# == "$count" ]] || { _gate_harness dadb-shell; return; }
        for arg; do
            [[ $arg =~ ^[A-Za-z0-9._:/@=+-]*$ ]] || { _gate_harness dadb-shell; return; }
        done
        # shellcheck disable=SC2059 # Only the checked %s and %% directives remain.
        printf -v cmd -- "$format" "$@" || { _gate_harness dadb-shell; return; }
        set -- shell "$cmd"
    fi
    # The remote stage never uses the unowned, caller-supplied library transport.
    if [[ -n ${GATE_SCOPES-} ]]; then
        [[ ${TRANSPORT_ID-} =~ ^[1-9][0-9]*$ ]] || { _gate_harness adb; return; }
        stage_adb "$limit" -t "$TRANSPORT_ID" "$@"
    else
        # Task 9b's independently sourced library, not the remote driver.
        bounded "$limit" env -u ANDROID_LOG_TAGS adb -s "$SERIAL" "$@"
    fi
}

_gate_catalog_version() {
    LC_ALL=C awk -v key="$1" '
        /^\[/ { versions = ($0 == "[versions]") }
        versions && $1 == key && $2 == "=" {
            if ($3 !~ /^"[1-9][0-9]*(\.[0-9]+)?"$/) exit 1
            version = substr($3, 2, length($3)-2)
            count++
        }
        END { if (count != 1) exit 1; print version }
    ' "$HERE/../../gradle/libs.versions.toml"
}

_gate_image_version() {
    case $1 in
        min) _gate_catalog_version minSdk ;;
        newest) _gate_catalog_version gateImageNewest ;;
        *) return 1 ;;
    esac
}

image_for() {
    local version
    version=$(_gate_image_version "$1") || return 1
    printf 'system-images;android-%s;default;x86_64\n' "$version"
}

sdk_for() {
    local version
    version=$(_gate_image_version "$1") || return 1
    printf '%s\n' "${version%%.*}"
}

package_absent() {
    local p answer
    p=${1:-$(_gate_app)}
    answer=$(dadb shell 'dumpsys package %s; echo dumpsys-exit=$?' "$p" 2>&1) || return 2
    [[ ${answer##*$'\n'} == dumpsys-exit=0 ]] || return 2
    LC_ALL=C awk -v p="$p" '
        { sub(/^[[:space:]]+/, "") }
        index($0, "Package [" p "]") == 1 { present = 1 }
        $0 == "Unable to find package: " p { absent = 1 }
        END { if (present) exit 1; if (!absent) exit 2 }
    ' <<<"$answer"
}

measure() {
    local LC_ALL=C key=$1 value=$2
    [[ $key =~ ^[A-Z][A-Za-z0-9_]*$ ]] || return 2
    if [[ $value =~ [[:cntrl:]] ]]; then value=invalid; fi
    printf '%s=%s\n' "$key" "$value" >>"$OUT/.measured"
}

_gate_label_value() {
    local label=$1 entry value='' count=0
    shift
    for entry; do
        if [[ $entry == "$label="* ]]; then
            value=${entry#*=}
            count=$((count + 1))
        fi
    done
    [[ $count == 1 && -n $value ]] || return 2
    printf '%s\n' "$value"
}

install_measured() {
    local LC_ALL=C label=$1 file package local_sha remote rc=0
    local digest='^([[:xdigit:]]{64})  /[^[:cntrl:]]*/base\.apk$'
    if [[ ! $label =~ ^[a-z][a-z0-9]*$ ]] ||
        ! package=$(_gate_label_value "$label" "${INSTALLS[@]}") ||
        ! file=$(_gate_label_value "$label" "${ARTIFACTS[@]}"); then
        _gate_harness install
        return
    fi
    package_absent "$package" || rc=$?
    case $rc in
        0) ;;
        1) _gate_harness present; return ;;
        *) _gate_harness package-query; return ;;
    esac
    printf '%s\n' "$package" >>"$OUT/.owned" || { _gate_harness ownership; return; }
    dadb --timeout 180 install -t "$APKS/$file" >/dev/null 2>&1 || { _gate_harness install; return; }
    # shellcheck disable=SC2016 # These expansions run in the device shell.
    if ! remote=$(dadb shell 'p=$(pm path %s) && sha256sum "${p#package:}"' "$package" 2>&1) ||
        [[ ! $remote =~ $digest ]]; then
        _gate_harness installed-apk
        return
    fi
    remote=${BASH_REMATCH[1],,}
    # Hash stdin, so filenames containing spaces or backslashes cannot change the digest field.
    if ! local_sha=$(sha256sum <"$APKS/$file") ||
        [[ ${local_sha%% *} != "$remote" ]] || ! measure "INSTALLED_$label" "$remote"; then
        _gate_harness installed-apk
    fi
}

_gate_disown() {
    local tmp="$OUT/.owned.new"
    LC_ALL=C awk -v p="$1" '$0 != p' "$OUT/.owned" >"$tmp" && mv -f -- "$tmp" "$OUT/.owned"
}

uninstall_owned() {
    local package=$1 rc=0 uninstall_rc=0
    [[ -e $OUT/.owned ]] || return 0
    grep -Fxq -- "$package" "$OUT/.owned" || rc=$?
    case $rc in
        0) ;;
        1) return 0 ;;
        *) _gate_harness uninstall "$package"; return ;;
    esac
    package_absent "$package" || rc=$?
    case $rc in
        0) ;;
        1)
            dadb uninstall "$package" >/dev/null 2>&1 || uninstall_rc=$?
            package_absent "$package" || { _gate_harness uninstall "$package"; return; }
            ;;
        *) _gate_harness uninstall "$package"; return ;;
    esac
    _gate_disown "$package" && [[ $uninstall_rc == 0 ]] || { _gate_harness uninstall "$package"; return; }
}

_gate_read_pids() {
    local LC_ALL=C answer pids
    answer=$(dadb --timeout "$1" shell 'pidof %s; echo pidof-exit=$?' "$(_gate_app)" 2>&1) || return $?
    if [[ $answer == pidof-exit=1 ]]; then return 0; fi
    pids=${answer%$'\n'pidof-exit=0}
    if [[ $answer != "$pids" && $pids =~ ^[1-9][0-9]*(\ +[1-9][0-9]*)*$ ]]; then
        printf '%s\n' "$pids"
    else
        return 2
    fi
}

proc_pids() {
    _gate_read_pids "${1:-60}" || _gate_harness adb
}

_gate_phase_pids() (
    # A normal query can use dadb's default bound. When the phase owns the
    # shorter timer, distinguish that timer firing from the adb exit status.
    if (( $1 > 60 )); then proc_pids; return; fi
    # shellcheck disable=SC2329 # dadb calls this subshell's budgeted wrapper.
    bounded() {
        local seconds=$1 notice rc=0
        shift
        # fd 3 carries the pidof answer. Only GNU timeout writes the captured
        # diagnostic, even if adb itself fails with status 124 or 137.
        {
            notice=$(LC_ALL=C timeout --verbose -k 5 "$seconds" sh -c 'exec "$@" 2>&1' sh "$@" 2>&1 >&3) || rc=$?
        } 3>&1
        if [[ $rc == 0 ]]; then return 0; fi
        if [[ ( $rc == 124 || $rc == 137 ) && $notice == *'sending signal TERM'* ]]; then return 124; fi
        return 1
    }
    _gate_read_pids "$1"
)

_gate_still_running() {
    local pids
    # wait_gone sees a failed query as the end of polling, but never as proof of absence.
    pids=$(proc_pids) || return 1
    if [[ -z $pids ]]; then
        if (( SECONDS <= stop_deadline )); then stopped=yes; fi
        return 1
    fi
    if (( SECONDS >= stop_deadline )); then return 1; fi
}

force_stop_verified() {
    local stopped=no stop_deadline
    dadb shell 'am force-stop %s' "$(_gate_app)" >/dev/null 2>&1 || return 2
    stop_deadline=$((SECONDS + 10))
    wait_gone 10 _gate_still_running && [[ $stopped == yes ]]
}

_gate_b64() { printf '%s' "$1" | base64 -w0 && printf '\n'; }
_gate_b64_file() { base64 -w0 -- "$1" && printf '\n'; }

run_extras() (
    local password
    # This file is generated with printf %q by our own fixture, not device input.
    # shellcheck source=/dev/null
    source "$S/env" || return 2
    [[ -n ${SSH_PORT:-} && -n ${HTTP_PORT:-} && -n ${GIT_USER:-} && -n ${SRV:-} &&
        -n ${HTTP_USER:-} && -n ${HOST_FP:-} && -n ${PP_PUB:-} && -n ${PP_KEY:-} &&
        ${POSTS:-} =~ ^[0-9]+$ && -r ${HTTP_PASSWORD_FILE:-} && -s ${CA_PEM:-} && -s ${OTHER_CA_PEM:-} ]] || return 2
    # The fixture stores its one-line password with a terminating newline.
    password=$(<"$HTTP_PASSWORD_FILE") && [[ -n $password ]] || return 2
    _gate_b64 "ssh://$GIT_USER@$HOSTADDR:$SSH_PORT$SRV/site.git" &&
    _gate_b64 "https://$HOSTADDR:$HTTP_PORT/site.git" &&
    _gate_b64 "https://$HOSTADDR:$HTTP_PORT/nofilter.git" &&
    _gate_b64 "$HTTP_USER" && _gate_b64 "$password" && _gate_b64 "$HOST_FP" &&
    printf '%s\n' "$POSTS" && _gate_b64_file "$CA_PEM" && _gate_b64_file "$OTHER_CA_PEM" &&
    printf '%s\n' "$PP_KEY" && _gate_b64 "$PP_PUB"
)

compile_speed() {
    local LC_ALL=C build=$1 n=$2 package b abi isa dump section result file
    package=${3:-$(_gate_app)}
    if [[ $n == 1 ]]; then
        result=$(dadb --timeout 300 shell 'cmd package compile -m speed -f %s' "$package" 2>&1) ||
            { _gate_harness adb compile; return; }
        [[ $result == Success ]] || { _gate_harness compile no-success; return; }
    fi
    b=$(dadb shell 'pm path %s' "$package" 2>&1) || { _gate_harness adb pm-path; return; }
    [[ $b =~ ^package:/[^[:cntrl:]]*/base\.apk$ ]] || { _gate_harness compile-status no-base-apk; return; }
    b=${b#package:}
    abi=$(dadb shell 'getprop ro.product.cpu.abi' 2>&1) || { _gate_harness adb abi; return; }
    case $abi in
        x86_64) isa=x86_64 ;;
        arm64-v8a) isa=arm64 ;;
        *) _gate_harness abi unsupported; return ;;
    esac
    dump=$(dadb shell 'dumpsys package %s' "$package" 2>&1) || { _gate_harness adb dumpsys; return; }
    file=$OUT/$IMAGE-$build-dexopt-$n.txt
    section=$(awk '
        /^[[:space:]]*Dexopt state:$/ && !in_section {
            match($0, /^[[:space:]]*/); depth = RLENGTH; in_section = 1; print; next
        }
        in_section && NF { match($0, /^[[:space:]]*/); if (RLENGTH <= depth) exit }
        in_section { print }
    ' <<<"$dump") || { _gate_harness compile-status parser; return; }
    printf '%s\n' "$section" >"$file" || { _gate_harness compile-status evidence; return; }
    # Check only the base.apk entry and the active instruction set, never another path or ABI.
    result=$(WPISNIK_DEXOPT_BASE=$b awk -v isa="$isa" '
        { sub(/^[[:space:]]+/, "") }
        /^path: / { active = ($0 == "path: " ENVIRON["WPISNIK_DEXOPT_BASE"]); if (active) found_path = 1 }
        active && index($0, isa ": ") == 1 {
            if ($0 ~ /^[^:]+: \[status=speed\]([[:space:]]|$)/) speed = 1
            else found_isa = 1
        }
        END {
            if (speed) exit
            if (!found_path) print "no-base-apk-entry"
            else if (!found_isa) print "no-" isa "-entry"
            else print isa "-not-speed"
        }
    ' <<<"$section") || { _gate_harness compile-status parser; return; }
    if [[ -n $result ]]; then _gate_harness compile-status "$result"; fi
}

_gate_t0() {
    local LC_ALL=C time
    time=$(dadb shell "date +'%%m-%%d %%H:%%M:%%S.000'" 2>&1) &&
        [[ $time =~ ^[0-9]{2}-[0-9]{2}\ [0-9]{2}:[0-9]{2}:[0-9]{2}\.000$ ]] || return 2
    printf '%s\n' "$time"
}

_gate_uid() {
    LC_ALL=C awk -v pkg="$1" '
        $1 == "package:" pkg && $0 ~ /^package:[^[:space:]]+ uid:[0-9]+$/ { count++; uid = substr($2, 5) }
        END { if (count != 1) exit 2; print uid }
    '
}

# AOSP logcat -B writes a logger_entry (liblog/include/log/log_read.h)
# and its length-delimited payload. adb logcat uses a raw, non-PTY shell
# with shell v2 status. Only a count or attributed text can leave this pipe.
_gate_crash_read() (
    set -o pipefail
    dadb logcat -d -b crash -B -T "$1" "--uid=$2" '*:V' 2>/dev/null | python3 -I -c '
import re
import struct
import sys
from datetime import datetime, timezone

uid, cursor = map(int, sys.argv[1:3])
package = sys.argv[3].encode("ascii")
header = struct.Struct("<HHiIIIII")  # len, hdr_size, pid, tid, sec, nsec, lid, uid
count = 0
evidence = []
source = sys.stdin.buffer
while raw := source.read(header.size):
    if len(raw) != header.size:
        sys.exit(2)
    length, size, pid, tid, sec, nsec, lid, entry_uid = header.unpack(raw)
    if (size != header.size or not 3 <= length <= 4068 or pid <= 0
            or nsec >= 1_000_000_000 or lid != 4 or entry_uid != uid):
        sys.exit(2)
    payload = source.read(length)
    if len(payload) != length or payload[0] > 8:
        sys.exit(2)
    fields = payload[1:].split(b"\0")  # tag, message, empty after the final NUL
    if len(fields) != 3 or fields[2]:
        sys.exit(2)
    tag, message, _ = fields
    if tag != b"AndroidRuntime" or payload[0] not in (6, 7):
        continue
    first, _, rest = message.partition(b"\n")
    process = b"Process: " + package + b", PID: " + str(pid).encode("ascii")
    if not first.startswith(b"FATAL EXCEPTION:") or rest.partition(b"\n")[0] != process:
        continue
    count += 1
    if cursor < 0 or count <= cursor:
        continue
    # Threadtime-shaped evidence in UTC, not the original UID buffer.
    stamp = datetime.fromtimestamp(sec, timezone.utc).strftime("%m-%d %H:%M:%S")
    level = "E" if payload[0] == 6 else "F"
    prefix = f"{stamp}.{nsec // 1_000_000:03d} {pid:5d} {tid:5d} {level} AndroidRuntime: "
    text = message.decode("utf-8", "backslashreplace").removesuffix("\n")
    text = re.sub(r"[\x00-\x08\x0b-\x1f\x7f-\x9f]", lambda m: f"\\x{ord(m[0]):02x}", text)
    evidence.extend(prefix + line + "\n" for line in text.split("\n"))

if cursor < 0:
    print(count)
elif count < cursor:
    sys.exit(2)
else:
    sys.stdout.buffer.write("".join(evidence).encode("utf-8"))
' "$2" "$3" "$(_gate_app)"
)

# The async subshell execs timeout, so $! is its identity, not an intermediate
# shell. The enclosing scenario scope also reaps any escaped descendants.
_gate_stream() {
    local log=$1
    shift
    # Open the log before returning so an immediate first poll can read it.
    {
        (
            bounded() { exec timeout -k 5 "$@"; }
            dadb "$@"
        ) &
        stream=$!
        if ! child_start "$stream" "$BASHPID" stream_start; then
            wait "$stream" 2>/dev/null || :
            stream=''
            return 1
        fi
    } >"$log" 2>"$log.err"
}

_gate_end_stream() {
    local rc=0 stopping=no
    [[ -n $stream ]] || return 0
    if bounded 5 python3 -IB "$HERE/gate-process.py" term "$stream" "$stream_start" 2>/dev/null; then stopping=yes; fi
    wait "$stream" 2>/dev/null || rc=$?
    stream=''
    [[ $stopping == yes && $rc == 143 && ! -s $stream_log.err ]]
}

# Only a real START for this nonce can establish the PID, and DONE from another
# PID is irrelevant. Validation of the complete dump is still Task 9a's scanner.
_gate_tag_state() {
    LC_ALL=C awk -v phase="$2" -v nonce="$3" '
        match($0, /^[0-9]{2}-[0-9]{2} [0-9:.]+ +[0-9]+ +[0-9]+ [VDIWEF] WpisnikCheck *: /) {
            body = substr($0, RLENGTH + 1)
            if (body == "WPISNIK-START " phase " pid=" $3 " nonce=" nonce) {
                starts++; if (!p) p = $3
            }
            if (p && ("p" $3) == ("p" p) && body ~ /^WPISNIK-DONE [0-9]+\/[0-9]+$/) done = 1
        }
        END { print (p ? p : "-"), (done ? "yes" : "no"), starts + 0 }
    ' <"$1"
}

_gate_append_status() {
    printf '%s INSTALL=%s GRANT=%s LAUNCH=%s PID=%s TIMEOUT=%s EXIT=%s LOGS=%s SCAN=%s\n' \
        "$1" "$3" "$4" "$5" "$6" "$7" "$2" "$8" "$9" >>"$OUT/status.txt"
}

_gate_status() {
    local -a fields=("${install_status:--}" "${grant_status:--}" "${launch_status:--}" "${phase_pid:--}"
        "${phase_timeout:-no}" "${logs_status:--}" "${scan_status:--}")
    if [[ ${3-} == defer ]]; then
        # A build step may still fail during authorization, key checks or cleanup.
        printf '%s\n' "${fields[@]}" >"$OUT/.step-fields"
    else
        _gate_append_status "$1" "$2" "${fields[@]}"
    fi
}

_gate_launch_phase() {
    local kind=$1 nonce=$2 response
    shift 2
    if [[ $kind == keygen ]]; then
        response=$(dadb shell 'am start -W -n pl.rycerz.wpisnik.devicetest/.CheckActivity --es phase %s --es nonce %s' "$kind" "$nonce" 2>&1) || return 2
    else
        response=$(dadb shell 'am start -W -n pl.rycerz.wpisnik.devicetest/.CheckActivity --es phase %s --es nonce %s --es sshUrl %s --es httpUrl %s --es noFilterUrl %s --es httpUser %s --es httpPassword %s --es hostFp %s --ei posts %s --es caPem %s --es otherCaPem %s --es ppKey %s --es ppPub %s' \
            "$kind" "$nonce" "$@" 2>&1) || return 2
    fi
    grep -Fxq 'Status: ok' <<<"$response"
}

_gate_wait_launch() {
    local rc=0
    [[ -n $launch_pid ]] || return 0
    wait "$launch_pid" || rc=$?
    launch_pid=''
    case $rc in
        0) launch_status=ok ;;
        1) launch_failure=launch ;;
        *) launch_failure=adb ;;
    esac
}

# Fixed phase and no-START limits. The selftest redefines this private helper
# inside a subshell on a fake device; the normal path reads no override.
_gate_phase_limits() {
    case $1 in
        keygen) printf '120 30\n' ;;
        run) printf '600 30\n' ;;
        *) return 2 ;;
    esac
}

_gate_phase() {
    local build=$1 label=$2 kind=$3 nonce=$RUN_ID-$1-$2 limits limit start_limit t0 listing uid crash cursor response
    local deadline start_deadline tag_state saw_done starts pids failure='' stop_rc=0 log_rc=0 pid_log_rc=0
    local dump_state dump_pid final_state final_pid final_done final_starts final_tag=$OUT/.tag-$label.final.txt
    local observed_pid missed_start=no launch_epoch remaining extras pid_rc=0 launch_failure=''
    local -a values=()
    local path=$OUT/$IMAGE-$build-$label
    limits=$(_gate_phase_limits "$kind") || { _gate_harness phase; return; }
    read -r limit start_limit <<<"$limits"
    if ! t0=$(_gate_t0) || ! listing=$(dadb shell 'pm list packages -U %s' "$(_gate_app)" 2>&1) ||
        ! uid=$(_gate_uid "$(_gate_app)" <<<"$listing") || ! cursor=$(_gate_crash_read "$t0" "$uid" -1); then
        _gate_harness adb
        return
    fi
    stream_log=$OUT/.tag-$label.txt
    launch_status=failed
    if [[ $kind == run ]]; then
        if ! extras=$(run_extras) || ! mapfile -t values <<<"$extras"; then
            _gate_harness adb
            return
        fi
    fi
    # Poll from dispatch. The activity can emit START and DONE while adb is
    # still waiting for the launch acknowledgement.
    launch_epoch=$SECONDS
    deadline=$((launch_epoch + limit)) start_deadline=$((launch_epoch + start_limit))
    _gate_stream "$stream_log" --timeout "$((limit + 30))" logcat -v threadtime -T "$t0" -s WpisnikCheck:I ||
        { _gate_harness evidence; return; }
    _gate_launch_phase "$kind" "$nonce" "${values[@]}" &
    launch_pid=$!
    while :; do
        if [[ -n $launch_pid ]] && ! alive "$launch_pid"; then
            _gate_wait_launch
        fi
        if ! tag_state=$(_gate_tag_state "$stream_log" "$kind" "$nonce"); then
            failure=adb
            break
        fi
        read -r observed_pid saw_done starts <<<"$tag_state"
        if [[ $phase_pid == - ]] && (( start_deadline < deadline && SECONDS >= start_deadline )); then
            # Retain a late PID for verified stop and diagnostics only.
            phase_pid=$observed_pid missed_start=yes
            break
        fi
        phase_pid=$observed_pid
        if ! alive "$stream"; then failure=adb; break; fi
        if [[ -n $launch_failure ]]; then break; fi
        # Read the PID for evidence even on the last poll, but never accept a
        # DONE observed at/after the deadline. pidof itself can consume time.
        if (( SECONDS >= deadline )); then phase_timeout=yes; break; fi
        if [[ $phase_pid != - ]]; then
            if [[ $saw_done == yes ]]; then break; fi
            # A slow pidof must also fit inside the remaining phase time.
            remaining=$((deadline - SECONDS))
            if (( remaining <= 0 )); then phase_timeout=yes; break; fi
            pids=$(_gate_phase_pids "$remaining") || pid_rc=$?
            if [[ $pid_rc == 124 ]]; then phase_timeout=yes; break; fi
            if [[ $pid_rc != 0 ]]; then failure=adb; fi
            if (( SECONDS >= deadline )); then phase_timeout=yes; break; fi
            if [[ -n $failure || " $pids " != *" $phase_pid "* ]]; then break; fi
        fi
        sleep 1
    done
    # The post-stop snapshot owns the remaining START check. Reap the live
    # reader now so its watchdog cannot expire during a valid final dump.
    _gate_end_stream || failure=adb
    # Sample the no-START crash buffer at polling exit. A launch reply can
    # arrive much later and must not extend the crash observation window.
    if [[ $phase_pid == - && -z $failure && -z $launch_failure ]]; then
        crash=$(_gate_crash_read "$t0" "$uid" "$cursor") || failure=adb
    fi
    _gate_wait_launch
    if [[ $phase_pid == - ]]; then
        [[ -z $launch_failure ]] || { _gate_harness "$launch_failure"; return; }
        [[ -z $failure ]] || { _gate_harness "$failure"; return; }
        if [[ -n $crash ]]; then
            printf '%s\n' "$crash" >"$path.crash.txt" || { _gate_harness evidence; return; }
            logs_status=crash
        fi
        if [[ $phase_timeout == yes ]]; then _gate_harness 'done'
        elif [[ -n $crash ]]; then _gate_check_failed crash-before-start
        else _gate_harness no-start
        fi
        return
    fi

    force_stop_verified || stop_rc=$?
    # Include the crash buffer and anything written after DONE. A failed stop
    # still leaves diagnostic evidence, but can never yield a passing phase.
    dadb logcat -d -v threadtime -T "$t0" "--pid=$phase_pid" '*:V' >"$path.txt" 2>/dev/null || pid_log_rc=$?
    if [[ $stop_rc == 0 ]]; then
        # Killing the live reader cannot certify it drained everything. Read
        # the tag again after verified stop, without a PID filter. Keep this
        # all-PID evidence private, including on the Pixel.
        dadb logcat -d -v threadtime -T "$t0" -s WpisnikCheck:I >"$final_tag" 2>/dev/null || log_rc=$?
    fi
    if [[ $HOSTADDR == 10.0.2.2 ]]; then
        dadb logcat -d -v threadtime -T "$t0" '*:V' >"$path.full.txt" 2>/dev/null || log_rc=$?
    fi
    if [[ $pid_log_rc == 0 ]]; then
        scan_status=0
        response=$(scan_log "$path.txt" "$kind" "$nonce") || scan_status=$?
    fi
    if [[ $pid_log_rc == 0 && $log_rc == 0 ]]; then logs_status=ok; else logs_status=failed; fi
    [[ $stop_rc == 0 ]] || { _gate_harness stop; return; }
    [[ -z $launch_failure ]] || { _gate_harness "$launch_failure"; return; }
    [[ $pid_log_rc == 0 && $log_rc == 0 && -z $failure ]] || { _gate_harness adb; return; }
    [[ $missed_start == no ]] || { _gate_harness no-start; return; }
    [[ $phase_timeout == no ]] || { _gate_harness 'done'; return; }
    if ! dump_state=$(_gate_tag_state "$path.txt" "$kind" "$nonce") ||
        ! final_state=$(_gate_tag_state "$final_tag" "$kind" "$nonce"); then
        _gate_harness adb
        return
    fi
    read -r dump_pid _ _ <<<"$dump_state"
    read -r final_pid final_done final_starts <<<"$final_state"
    if [[ $starts -gt 1 || $final_starts != 1 || $final_pid != "$phase_pid" ||
        ( $dump_pid != - && $dump_pid != "$phase_pid" ) ]]; then
        _gate_harness start
        return
    fi
    if [[ $response == PASS && $final_done != yes ]]; then _gate_harness 'done'; return; fi
    printf '%s\n' "$response"
    return "$scan_status"
}

phase() (
    local rc=0 result='' launch_status=- phase_pid=- phase_timeout=no logs_status=- scan_status=-
    local stream='' stream_start='' stream_log='' launch_pid=''
    trap 'if [[ -n $stream ]]; then _gate_end_stream || true; fi
          if [[ -n $launch_pid ]]; then wait "$launch_pid" || true; fi' EXIT
    # Run in this subshell (not a command substitution) so we can reap our child
    # and keep the separate status fields even when a phase fails.
    _gate_phase "$1" "$2" "$3" >"$OUT/.phase-result" || rc=$?
    result=$(<"$OUT/.phase-result")
    if ! _gate_end_stream && [[ $result != 'HARNESS_ERROR stop' ]]; then
        result='HARNESS_ERROR adb' rc=2
    fi
    _gate_status "$IMAGE-$1-$2" "$rc" "${4-}" || { _gate_harness evidence; return; }
    printf '%s\n' "$result"
    return "$rc"
)

_gate_probe_state() {
    LC_ALL=C awk -v uid="$2" -v nonce="$3" -v pkg="$(_gate_app)" '
        match($0, /^[0-9]{2}-[0-9]{2} [0-9:.]+ +[0-9]+ +[0-9]+ [VDIWEF] (WpisnikProbe|WpisnikCheck) *: /) {
            body = substr($0, RLENGTH + 1)
            if ($6 == "WpisnikProbe:" || $6 == "WpisnikProbe") {
                if (body == "WPISNIK-PROBE start pid=" $3 " uid=" uid " nonce=" nonce) {
                    starts++; if (starts == 1) p = $3
                }
                if (p && ("p" $3) == ("p" p)) {
                    if (body == "WPISNIK-PROBE started") unprotected = 1
                    if (body ~ /^WPISNIK-PROBE (denied|error)( |$)/) {
                        terminals++
                        if (body ~ /^WPISNIK-PROBE denied / && index(body, "Permission Denial") &&
                            index(body, pkg "/.CheckActivity")) denied = 1
                    }
                }
            } else if (body ~ /^WPISNIK-START / && $NF == "nonce=" nonce) unprotected = 1
        }
        END {
            if (unprotected) print "started"
            else if (denied && starts == 1 && terminals == 1) print "denied " p
            else print "waiting"
        }
    ' <"$1"
}

_gate_probe_launch() {
    local app probe listing app_uid dump t0 response state deadline settle=0
    app=$(_gate_app) probe=$(_gate_probe)
    if ! listing=$(dadb shell 'pm list packages -U' 2>&1) ||
        ! app_uid=$(_gate_uid "$app" <<<"$listing") || ! probe_uid=$(_gate_uid "$probe" <<<"$listing") ||
        [[ $app_uid == "$probe_uid" ]] || ! dump=$(dadb shell 'dumpsys package %s' "$probe" 2>&1) ||
        ! awk -v p="$probe" '{ sub(/^[[:space:]]+/, ""); if (index($0, "Package [" p "]") == 1) present=1 } END { exit !present }' <<<"$dump" ||
        ! t0=$(_gate_t0); then
        _gate_harness probe
        return
    fi
    if [[ $dump =~ android\.permission\.DUMP:[[:space:]]+granted=true ]]; then _gate_harness probe; return; fi
    stream_log=$OUT/$IMAGE-$1-probe.txt
    _gate_stream "$stream_log" logcat -v threadtime -T "$t0" -s WpisnikProbe:I WpisnikCheck:I
    launch_status=failed
    if ! response=$(dadb shell 'am start -W -n pl.rycerz.wpisnik.gateprobe/.ProbeActivity --es nonce %s' "$nonce" 2>&1) ||
        ! grep -Fxq 'Status: ok' <<<"$response"; then
        _gate_harness probe
        return
    fi
    launch_status=ok
    deadline=$((SECONDS + 15))
    while alive "$stream"; do
        state=$(_gate_probe_state "$stream_log" "$probe_uid" "$nonce") || break
        case $state in
            started) _gate_check_failed activity-not-protected; return ;;
            'denied '*)
                phase_pid=${state#* }
                if (( settle == 0 && SECONDS <= deadline )); then settle=$((SECONDS + 5)); fi
                if (( settle > 0 && SECONDS >= settle )); then printf 'PASS\n'; return; fi
                ;;
        esac
        if (( settle == 0 && SECONDS >= deadline )); then break; fi
        sleep 1
    done
    _gate_harness probe
}

probe_protection() (
    local probe probe_uid result state rc=0 nonce=$RUN_ID-$1-probe
    local install_status=failed launch_status=- phase_pid=- logs_status=- stream='' stream_start='' stream_log=''
    if [[ $HOSTADDR != 10.0.2.2 ]]; then
        _gate_harness probe
        return
    fi
    probe=$(_gate_probe)
    trap 'if [[ -n $stream ]]; then _gate_end_stream || true; fi' EXIT
    result=$(install_measured probe) || rc=$?
    if [[ $rc == 0 ]]; then
        install_status=ok
        _gate_probe_launch "$1" >"$OUT/.probe-result" || rc=$?
        result=$(<"$OUT/.probe-result")
        if [[ -n $stream ]]; then
            if _gate_end_stream; then
                logs_status=ok
                if [[ $result == PASS ]]; then
                    # Inspect the final stream as well, including anything delivered
                    # between the end of the observation period and stream teardown.
                    state=$(_gate_probe_state "$stream_log" "$probe_uid" "$nonce") || state=waiting
                    case $state in
                        started) result='CHECK_FAILED activity-not-protected' rc=1 ;;
                        "denied $phase_pid") ;;
                        *) result='HARNESS_ERROR probe' rc=2 ;;
                    esac
                fi
            else
                logs_status=failed result='HARNESS_ERROR probe' rc=2
            fi
        fi
    fi
    if ! uninstall_owned "$probe" >/dev/null; then
        if [[ $rc == 0 ]]; then result='HARNESS_ERROR probe-uninstall'
        else result="HARNESS_ERROR probe-uninstall (after $result)"
        fi
        rc=2
    fi
    _gate_status "$IMAGE-$1-protected" "$rc" "${2-}" || { _gate_harness evidence; return; }
    printf '%s\n' "$result"
    return "$rc"
)

_gate_install_step() {
    local build=$1 result='' sdk rc=0 install_status=- grant_status=-
    if [[ -n ${WANT_SDK:-} ]]; then
        if ! sdk=$(dadb shell 'getprop ro.build.version.sdk' 2>&1); then result='HARNESS_ERROR adb'
        elif [[ $sdk != "$WANT_SDK" ]]; then result='HARNESS_ERROR sdk'
        fi
    fi
    # An early debug failure can leave published posts and an authorized key.
    if [[ -z $result && $build == release ]] && ! _gate_reset; then result='HARNESS_ERROR reset'; fi
    if [[ -z $result ]]; then
        install_status=ok
        result=$(install_measured "$build") || install_status=failed
        if [[ $install_status == ok && $HOSTADDR == 10.0.2.2 && $IMAGE == newest ]]; then
            grant_status=ok
            if ! dadb shell 'pm grant %s android.permission.ACCESS_LOCAL_NETWORK' "$(_gate_app)" >/dev/null 2>&1; then
                grant_status=failed result='HARNESS_ERROR adb'
            fi
        fi
    fi
    result=${result:-PASS}
    outcome_exit "$result" || rc=$?
    _gate_status "$IMAGE-$build-install" "$rc" "${2-}" || { _gate_harness evidence; return; }
    printf '%s\n' "$result"
    return "$rc"
}

_gate_authorize() { "$HERE/git-servers.sh" authorize "$S" "$1" >/dev/null 2>&1; }
_gate_reset() { "$HERE/git-servers.sh" reset "$S" >/dev/null 2>&1; }

# Used only on logs after phase returned PASS; the scanner already validated
# the single START, its nonce, PID, and the complete marker sequence.
_gate_passed_pid() {
    local state
    state=$(_gate_tag_state "$OUT/$IMAGE-$1-$2.txt" "$3" "$RUN_ID-$1-$2") || return 2
    [[ ${state%% *} != - ]] || return 2
    printf '%s\n' "${state%% *}"
}

build_sequence() {
    local build=$1 step result rc=0 worst=0 last_key='' first_key='' last_pid='' key pid after package
    local last_step label between_runs=reset
    local -a steps=(install) fields
    package=$(_gate_app)
    if [[ $build == debug && $HOSTADDR == 10.0.2.2 ]]; then steps+=(protected); fi
    if [[ $build == release ]]; then between_runs=compile; fi
    steps+=(keygen1 run1 "$between_runs" keygen2 run2)
    for step in "${steps[@]}"; do
        label=$IMAGE-$build-$step
        if ! : >"$OUT/.step-fields"; then
            uninstall_owned "$package" >&2 || :
            return 2
        fi
        case $step in
            install) result=$(_gate_install_step "$build" defer) || : ;;
            protected) result=$(probe_protection "$build" defer) || : ;;
            keygen*)
                result=$(phase "$build" "$step" keygen defer) || :
                if [[ $result == PASS ]]; then
                    if ! last_key=$(pubkey_from_log "$OUT/$IMAGE-$build-$step.txt") ||
                        ! last_pid=$(_gate_passed_pid "$build" "$step" keygen); then
                        result='HARNESS_ERROR start-or-pubkey'
                    elif ! _gate_authorize "$last_key"; then result='HARNESS_ERROR authorize'
                    fi
                    if [[ $step == keygen1 ]]; then first_key=$last_key; fi
                fi
                ;;
            run*)
                result=$(phase "$build" "$step" run defer) || :
                if [[ $result == PASS ]]; then
                    if ! pid=$(_gate_passed_pid "$build" "$step" run); then result='HARNESS_ERROR start'
                    elif [[ $pid == "$last_pid" ]]; then result='HARNESS_ERROR same-process'
                    elif ! key=$(pubkey_from_log "$OUT/$IMAGE-$build-$step.txt"); then result='HARNESS_ERROR pubkey'
                    elif [[ $key != "$last_key" || ( $step == run2 && $key == "$first_key" ) ]]; then result='CHECK_FAILED pubkey'
                    fi
                fi
                if [[ $step == run2 && $result != 'HARNESS_ERROR '* ]]; then
                    if [[ $build == release ]] && ! after=$(compile_speed "$build" 2); then result=$after
                    elif ! _gate_reset; then result='HARNESS_ERROR reset'
                    fi
                fi
                ;;
            compile|reset)
                if [[ $step == compile ]] && ! result=$(compile_speed "$build" 1); then :
                elif ! _gate_reset; then result='HARNESS_ERROR reset'
                else result=PASS
                fi
                _gate_status "$label" 0 defer || result='HARNESS_ERROR evidence'
                ;;
        esac
        result=${result:-HARNESS_ERROR evidence}
        if ! mapfile -t fields <"$OUT/.step-fields" || [[ ${#fields[@]} != 7 ]]; then
            fields=(- - - - no - -)
            result='HARNESS_ERROR evidence'
        fi
        rc=0
        outcome_exit "$result" || rc=$?
        last_step=no
        if [[ $step == run2 || $rc == 2 || ( $step == keygen* && $rc != 0 ) ]]; then
            last_step=yes
            if ! after=$(uninstall_owned "$package"); then
                rc=2
                if [[ $result == PASS ]]; then result=$after
                else result="$after (after $result)"
                fi
            fi
        fi
        if ! _gate_append_status "$label" "$rc" "${fields[@]}" ||
            ! printf '%s %s\n' "$label" "$result" >>"$OUT/summary.txt"; then
            if [[ $last_step == no ]]; then uninstall_owned "$package" >&2 || :; fi
            return 2
        fi
        if (( rc > worst )); then worst=$rc; fi
        if [[ $last_step == yes ]]; then break; fi
    done
    return "$worst"
}

_gate_provenance_line() {
    local LC_ALL=C value=${2:--}
    if [[ $value =~ [[:cntrl:]] ]]; then value=invalid; fi
    printf '%s=%s\n' "$1" "$value"
}

_gate_provenance_measured() {
    local key=$1 value=-
    if [[ -f $OUT/.measured ]]; then
        value=$(LC_ALL=C awk -v key="$key=" '
            index($0, key) == 1 { value = substr($0, length(key) + 1) }
            END { print (value ~ /[[:cntrl:]]/ ? "invalid" : value) }
        ' <"$OUT/.measured") || value=-
    fi
    _gate_provenance_line "$key" "$value"
}

_gate_write_provenance() {
    local outcome=$1 key entry label file digest bytes
    shift
    _gate_provenance_line RUN_ID "${RUN_ID-}" || return 1
    for key in IMAGE SERIAL SDK FINGERPRINT MODEL; do
        _gate_provenance_measured "$key" || return 1
    done
    _gate_provenance_line SOURCE "${SOURCE-}" &&
        _gate_provenance_line TREE "${TREE-}" && _gate_provenance_line DIRTY "${DIRTY-}" || return 1
    for entry in "${ARTIFACTS[@]}"; do
        label=${entry%%=*} file=${APKS-}/${entry#*=}
        digest=- bytes=-
        if [[ -n ${APKS-} && -f $file ]]; then
            digest=$(sha256sum <"$file") || digest=-
            bytes=$(stat -Lc %s -- "$file") || bytes=-
        fi
        _gate_provenance_line "SHA256_$label" "${digest%% *}" &&
            _gate_provenance_line "BYTES_$label" "$bytes" || return 1
    done
    for entry in "${INSTALLS[@]}"; do
        _gate_provenance_measured "INSTALLED_${entry%%=*}" || return 1
    done
    _gate_provenance_line OUTCOME "$outcome" || return 1
    for entry; do
        _gate_provenance_line "${entry%%=*}" "${entry#*=}" || return 1
    done
}

record_provenance() (
    local dst=$OUT/provenance.txt tmp
    if [[ -e $dst || -L $dst ]]; then _gate_harness provenance; return; fi
    tmp=$(mktemp -- "$OUT/.provenance.XXXXXX" 2>/dev/null) || { _gate_harness provenance; return; }
    trap 'rm -f -- "$tmp"' EXIT
    # Publish a complete file without replacing an earlier writer, even if it
    # created provenance.txt after the existence check.
    if ! { _gate_write_provenance "$@" >"$tmp" && ln -T -- "$tmp" "$dst"; } 2>/dev/null; then
        _gate_harness provenance
    fi
)

# Read patterns from stdin, not an external process argument. They are the
# same single-line values that run_extras sends. Match arbitrary log bytes.
_gate_redact_file() {
    python3 -I -c '
import re
import sys

secrets = set(sys.stdin.buffer.read().split(b"\0")) - {b""}
pattern = re.compile(b"|".join(map(re.escape, sorted(secrets, key=len, reverse=True)))) if secrets else None
with open(sys.argv[1], "rb") as source:
    for line in source:
        sys.stdout.buffer.write(pattern.sub(b"<redacted>", line) if pattern else line)
' "$1"
}

_gate_private_evidence() {
    case $1 in
        .tag-*|.owned|.measured|.step-fields) return 0 ;;
        *) return 1 ;;
    esac
}

export_evidence() (
    set +x
    set -o pipefail
    shopt -u nocasematch
    umask 077
    local dst=$1 src name password secret rc input=/dev/null
    local -a secrets=() names=()
    shift
    [[ $dst == /* ]] || dst=$PWD/$dst
    # Only the invocation that successfully made this directory can remove it.
    if [[ $# == 0 ]] || ! mkdir -- "$dst" 2>/dev/null; then _gate_harness export; return; fi
    trap 'find -P "$dst" -depth -delete 2>/dev/null || :' EXIT
    unset HTTP_PASSWORD_FILE PP_KEY
    if [[ ! -v S ]]; then _gate_harness export; return; fi
    if [[ -z $S ]]; then
        # The driver clears S only for a known pre-fixture or build-host manifest.
        if [[ $# != 1 || -z ${OUT-} || $1 != "$OUT/provenance.txt" ]]; then _gate_harness export; return; fi
    else
        if [[ ! -d $S || -L $S || ! -x $S || ! -f $S/env || -L $S/env ]]; then _gate_harness export; return; fi
        # Task 8 generates this file with printf %q; it is not device input.
        # shellcheck source=/dev/null
        if ! { source "$S/env"; } >/dev/null 2>&1 || [[ ! -v HTTP_PASSWORD_FILE || ! -v PP_KEY ]]; then
            _gate_harness export
            return
        fi
        if [[ -n ${HTTP_PASSWORD_FILE-} ]]; then
            if ! { [[ -f $HTTP_PASSWORD_FILE && ! -L $HTTP_PASSWORD_FILE ]] && password=$(<"$HTTP_PASSWORD_FILE"); } 2>/dev/null; then
                _gate_harness export
                return
            fi
            if [[ -n $password ]]; then
                secret=$(_gate_b64 "$password") || { _gate_harness export; return; }
                secrets+=("$password" "$secret")
            fi
        fi
        if [[ -n ${PP_KEY-} ]]; then secrets+=("$PP_KEY"); fi
    fi
    for secret in "${secrets[@]}"; do
        if [[ $secret == *$'\n'* ]]; then _gate_harness export; return; fi
    done
    for src; do
        name=${src##*/}
        # grep scans contents, not names, and a checksum record can escape
        # parts of a basename. Do not copy a name containing a known secret.
        for secret in "${secrets[@]}"; do
            if [[ $name == *"$secret"* ]]; then _gate_harness export; return; fi
        done
        if _gate_private_evidence "$name" || [[ ! -f $src || -L $src || $name == SHA256SUMS || -e $dst/$name ]] ||
            ! { printf '%s\0' "${secrets[@]}" | _gate_redact_file "$src" >"$dst/$name"; } 2>/dev/null; then
            _gate_harness export
            return
        fi
        names+=("$name")
    done
    # GNU sha256sum treats a basename of '-' as stdin even after '--'.
    if [[ -f $dst/- ]]; then input=./-; fi
    if ! (cd -- "$dst" && sha256sum -- "${names[@]}" <"$input" >SHA256SUMS) 2>/dev/null; then
        _gate_harness export
        return
    fi
    for secret in "${secrets[@]}"; do
        rc=0
        LC_ALL=C grep -raF -f <(printf '%s\n' "$secret") -- "$dst" >/dev/null 2>&1 || rc=$?
        if [[ $rc != 1 ]]; then _gate_harness export; return; fi
    done
    trap - EXIT
)

evidence_files() (
    local path pattern IFS=''
    local -a files=("$OUT/provenance.txt" "$OUT/summary.txt" "$OUT/status.txt")
    local -a selected=()
    local -A emitted=()
    [[ -f $OUT/provenance.txt && ! -L $OUT/provenance.txt ]] || return 2
    if [[ -n ${S-} ]]; then files+=("$S/sshd/sshd.log" "$S/http.log"); fi
    unset GLOBIGNORE
    set +f
    shopt -s nullglob
    shopt -u failglob dotglob nocaseglob globstar
    for pattern in "${EVIDENCE[@]}"; do
        [[ $pattern == */* || -z $pattern ]] && continue
        # shellcheck disable=SC2206 # Expand the pattern, without IFS splitting.
        files+=("$OUT"/$pattern)
    done
    for path in "${files[@]}"; do
        if ! _gate_private_evidence "${path##*/}" && [[ -f $path && ! -L $path && ! ${emitted[$path]+yes} ]]; then
            # This interface returns one path per line. Validate the whole list
            # before emitting it, so callers cannot consume a partial list.
            [[ $path != *$'\n'* ]] || return 2
            selected+=("$path")
            emitted[$path]=yes
        fi
    done
    for path in "${selected[@]}"; do printf '%s\n' "$path" || return 2; done
)

_gate_evidence_integrity() (
    local dir=$1 input=/dev/null
    [[ $dir == /* ]] || dir=$PWD/$dir
    if [[ ! -d $dir || -L $dir ]] || ! cd -P -- "$dir" 2>/dev/null; then
        printf '%s\n' 'not a directory or is a link'
        return 1
    fi
    # Check the set and type of names *before* sha256sum opens any of them.
    # Recognize its escaped record form as well as the usual plain basenames.
    if ! python3 -I -c '
import os
import re
import sys

with os.scandir(b".") as entries:
    actual = set()
    for entry in entries:
        if not entry.is_file(follow_symlinks=False):
            sys.exit(1)
        actual.add(entry.name)
if b"SHA256SUMS" not in actual:
    sys.exit(1)
actual.remove(b"SHA256SUMS")
listed = set()
escapes = {b"\\": b"\\", b"n": b"\n", b"r": b"\r"}
with open("SHA256SUMS", "rb") as manifest:
    for line in manifest:
        # GNU sha256sum strips a terminal CR before interpreting the name.
        # A real CR in a generated filename is represented as an escape.
        record = re.fullmatch(rb"(\\?)[0-9a-fA-F]{64} [ *](.+)", line.removesuffix(b"\n").removesuffix(b"\r"))
        if record is None:
            sys.exit(1)
        escaped, name = record.groups()
        if escaped:
            if not re.fullmatch(rb"(?:[^\\]|\\[\\nr])*", name):
                sys.exit(1)
            name = re.sub(rb"\\(.)", lambda match: escapes[match[1]], name)
        if name in listed or name not in actual:
            sys.exit(1)
        listed.add(name)
if not listed or listed != actual:
    sys.exit(1)
' 2>/dev/null; then
        printf '%s\n' 'entries are not exactly the regular files in SHA256SUMS'
        return 1
    fi
    if [[ -f ./- ]]; then input=./-; fi
    if ! sha256sum --strict -c --status SHA256SUMS <"$input" 2>/dev/null; then
        printf '%s\n' 'SHA256SUMS verification failed'
        return 1
    fi
)

import_evidence() (
    local LC_ALL=C src=$1 run=$2 dest=${WPISNIK_EVIDENCE-} incoming entry
    umask 077
    while [[ $src == */ && $src != / ]]; do src=${src%/}; done
    if [[ ! $run =~ ^[a-zA-Z0-9][a-zA-Z0-9._-]*$ || ! -d $src || -L $src || -z $dest ]]; then
        _gate_harness export
        return
    fi
    [[ $dest == /* ]] || dest=$PWD/$dest
    incoming=$dest/.incoming-$run
    if [[ -e $dest/$run || -L $dest/$run ]] ||
        ! { mkdir -p -- "$dest" && mkdir -- "$incoming"; } 2>/dev/null; then
        _gate_harness export
        return
    fi
    # Keep the fixed incoming name reserved until the EXIT cleanup. Renaming
    # only its child prevents another importer from acquiring our cleanup path.
    trap 'if ! find -P "$incoming" -depth -delete 2>/dev/null; then _gate_harness export; exit 2; fi' EXIT
    local bundle=$incoming/bundle
    mkdir -- "$bundle" 2>/dev/null || { _gate_harness export; return; }
    unset GLOBIGNORE
    set +f
    shopt -s nullglob dotglob
    shopt -u failglob
    for entry in "$src"/*; do
        if _gate_private_evidence "${entry##*/}" || [[ ! -f $entry || -L $entry ]] ||
            ! cp -P -- "$entry" "$bundle/" 2>/dev/null; then
            _gate_harness export
            return
        fi
    done
    if [[ ! -f $bundle/provenance.txt || -L $bundle/provenance.txt ]] ||
        ! _gate_evidence_integrity "$bundle" >/dev/null ||
        ! mv -T --update=none-fail -- "$bundle" "$dest/$run" 2>/dev/null; then
        _gate_harness export
        return
    fi
)

_gate_bundle_bad() { printf 'BUNDLE BAD %s: %s\n' "$1" "$2"; return 1; }

_gate_bundle_tree() (
    local checkout top git_home
    checkout=$(cd -P -- "$HERE/../.." && pwd -P) || return 1
    mkdir -p -- "$HOME/tmp" || return 1
    git_home=$(mktemp -d -- "$HOME/tmp/wpisnik-bundle-git.XXXXXX") || return 1
    trap 'rmdir -- "$git_home"' EXIT
    local -a repo_git=(env -i PATH="$PATH" HOME="$git_home" LC_ALL=C GIT_CONFIG_NOSYSTEM=1
        GIT_CONFIG_GLOBAL=/dev/null GIT_TERMINAL_PROMPT=0 GIT_NO_REPLACE_OBJECTS=1 git -C "$checkout")
    top=$("${repo_git[@]}" rev-parse --show-toplevel) && [[ $top == "$checkout" ]] || return 1
    "${repo_git[@]}" rev-parse --verify --end-of-options "$1^{tree}"
)

_gate_bundle_dexopt() {
    LC_ALL=C awk '
        /^[[:space:]]*path: / { base = ($0 ~ /\/base\.apk$/) }
        base && /^[[:space:]]*x86_64: \[status=speed\]/ { speed = 1 }
        END { exit !speed }
    ' <"$1"
}

_gate_bundle_record() {
    # Same threadtime prefix and tag separator as Task 9a's scan-log.sh.
    LC_ALL=C awk -v tag="$2" -v kind="$3" -v expected="$4" '
        match($0, /^[0-9]{2}-[0-9]{2} [0-9:.]+ +[0-9]+ +[0-9]+ [VDIWEF] /) {
            body = substr($0, RLENGTH + 1)
            sep = index(body, ": ")
            if (!sep) next
            actual = substr(body, 1, sep - 1)
            sub(/ +$/, "", actual)
            if (actual != tag) next
            message = substr(body, sep + 2)
            if (kind == "done" && message ~ /^WPISNIK-DONE([[:space:]]|$)/) {
                count++
                if (message == expected) valid++
            }
            if (kind == "probe" && message ~ /^WPISNIK-PROBE denied( |$)/) valid++
        }
        END { exit !(kind == "done" ? count == 1 && valid == 1 : valid > 0) }
    ' <"$1"
}

bundle_ok() (
    local LC_ALL=C IFS=$' \t\n' dir=$1 img=$2 sha=$3 run detail line key value expected_image sdk tree
    local entry label step file n build phase_count provenance=''
    local -a steps labels ordered=() required=(sshd.log http.log)
    local -A field=() count=()
    shopt -u nocasematch
    while [[ $dir == */ && $dir != / ]]; do dir=${dir%/}; done
    run=${dir##*/}
    if ! detail=$(_gate_evidence_integrity "$dir"); then _gate_bundle_bad 1 "$detail"; return; fi

    if [[ ! -f $dir/provenance.txt ]]; then _gate_bundle_bad 2 'missing provenance.txt'; return; fi
    # Bash line reads discard NUL bytes. Refuse them before splitting into
    # lines so an embedded NUL cannot masquerade as an exact key or value.
    if IFS= read -r -d '' provenance <"$dir/provenance.txt"; then
        _gate_bundle_bad 2 'provenance.txt contains NUL'
        return
    fi
    if [[ ${provenance%%$'\n'*} != "RUN_ID=$run" || ! $run =~ ^[0-9]{8}-[0-9]{6}-[0-9a-z]{4}$ ]]; then
        _gate_bundle_bad 2 'first RUN_ID does not match the run directory or format'
        return
    fi
    while IFS= read -r line || [[ -n $line ]]; do
        key=${line%%=*}
        [[ $line == *=* && $key =~ ^[A-Z][A-Za-z0-9_]*$ ]] || continue
        field[$key]=${line#*=}
        count[$key]=$(( ${count[$key]:-0} + 1 ))
    done <<<"$provenance"
    for key in RUN_ID IMAGE SERIAL SDK FINGERPRINT MODEL SOURCE TREE DIRTY OUTCOME EMULATOR ADB SERVERS AVD PORTS; do
        if [[ ${count[$key]:-0} != 1 ]]; then _gate_bundle_bad 2 "$key count is ${count[$key]:-0}"; return; fi
    done
    if ! expected_image=$(image_for "$img") || ! sdk=$(sdk_for "$img"); then _gate_bundle_bad 2 'unknown image'; return; fi
    if ! tree=$(_gate_bundle_tree "$sha" 2>/dev/null); then _gate_bundle_bad 2 'source tree cannot be resolved in checkout'; return; fi
    for entry in "IMAGE=$expected_image" "SDK=$sdk" "SOURCE=$sha" "TREE=$tree" DIRTY=clean OUTCOME=PASS \
        EMULATOR=absent ADB=absent SERVERS=absent AVD=absent PORTS=closed; do
        key=${entry%%=*}
        if [[ ${field[$key]} != "${entry#*=}" ]]; then
            printf -v detail '%s=%q, expected %q' "$key" "${field[$key]}" "${entry#*=}"
            _gate_bundle_bad 2 "$detail"
            return
        fi
    done
    read -r -d '' -a labels < <(printf '%s\0' "$5")
    for label in "${labels[@]}"; do
        if [[ ! $label =~ ^[a-z][a-z0-9]*$ ]]; then _gate_bundle_bad 2 'invalid install label'; return; fi
        key=INSTALLED_$label value=${field[INSTALLED_$label]-}
        if [[ ${count[$key]:-0} != 1 || ! $value =~ ^[0-9a-f]{64}$ ||
            ${count[SHA256_$label]:-0} != 1 || $value != "${field[SHA256_$label]-}" ]]; then
            _gate_bundle_bad 2 "$key does not identify a single matching artifact"
            return
        fi
    done
    if [[ " ${labels[*]} " == *' debug '* && " ${labels[*]} " == *' release '* &&
        ${field[SHA256_debug]} == "${field[SHA256_release]}" ]]; then
        _gate_bundle_bad 2 'debug and release have the same artifact hash'
        return
    fi

    read -r -d '' -a steps < <(printf '%s\0' "$4")
    for step in "${steps[@]}"; do
        if [[ ! $step =~ ^[a-z0-9][a-z0-9-]*$ ]]; then _gate_bundle_bad 3 'invalid step name'; return; fi
        ordered+=("$img-$step PASS")
    done
    if ! { for line in "${ordered[@]}"; do printf '%s\n' "$line"; done; } | cmp -s -- - "$dir/summary.txt"; then
        _gate_bundle_bad 3 'summary.txt differs from the ordered passing steps'
        return
    fi

    for step in "${steps[@]}"; do
        [[ $step == *-compile ]] || continue
        for n in 1 2; do
            file=$img-${step%-compile}-dexopt-$n.txt
            if ! _gate_bundle_dexopt "$dir/$file" 2>/dev/null; then
                _gate_bundle_bad 4 "$file is missing or has no x86_64 speed base.apk entry"
                return
            fi
        done
    done

    for step in "${steps[@]}"; do
        case $step in release-*) required+=(release-mapping.txt) ;; esac
        if [[ $step =~ ^(.+)-(keygen|run)[0-9]+$ ]]; then
            required+=(status.txt)
            phase_count=17
            if [[ ${BASH_REMATCH[2]} == keygen ]]; then phase_count=1; fi
            file=$img-$step.txt
            if ! _gate_bundle_record "$dir/$file" WpisnikCheck 'done' "WPISNIK-DONE $phase_count/$phase_count" 2>/dev/null; then
                _gate_bundle_bad 5 "$file is missing or lacks exactly one expected DONE record"
                return
            fi
        elif [[ $step == *-protected ]]; then
            build=${step%-protected}
            file=$img-$build-probe.txt
            if ! _gate_bundle_record "$dir/$file" WpisnikProbe probe '' 2>/dev/null; then
                _gate_bundle_bad 5 "$file is missing or lacks a probe denial record"
                return
            fi
        fi
    done
    for file in "${required[@]}"; do
        if [[ ! -s $dir/$file ]]; then _gate_bundle_bad 5 "$file is missing or empty"; return; fi
    done
    printf 'BUNDLE OK %s\n' "$run"
)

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

# Lifecycle helpers adapted from the emulator fixture.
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
    l=$(bounded 10 ss -Hltn) || { echo LISTENERS=unknown; return; }
    if [[ -z $l ]]; then echo LISTENERS=none; return; fi
    p=$(awk -v r="$1" 'BEGIN { n = split(r, a, " ") }
      NF < 5 || $4 !~ /:[0-9]+$/ { bad = 1; exit }
      { p = $4; sub(/.*:/, "", p); for (i = 1; i < n; i += 2) if (p + 0 >= a[i] && p + 0 <= a[i + 1]) print p + 0 }
      END { exit bad }' <<<"$l") || { echo LISTENERS=unknown; return; }
    p=$(sort -un <<<"$p") || { echo LISTENERS=unknown; return; }
    p=$(paste -sd, - <<<"$p") || { echo LISTENERS=unknown; return; }
    [[ $p =~ ^([0-9]+(,[0-9]+)*)?$ ]] || { echo LISTENERS=unknown; return; }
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
        return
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
        S='' export_evidence "$OUT/export" "$OUT/provenance.txt" || return 2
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
                    case $line in 'CHECK_FAILED '*|'HARNESS_ERROR '*) STAGE_OUTCOME=$line; break ;; esac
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
    local RUN_ID=$1 IMAGE=$2 SOURCE=$3 TREE=$4 DIRTY=clean OUT=$5/out APKS='' FIXTURE_ATTEMPT=no ports=open
    printf '%s\n' 'HARNESS_ERROR interrupted'
    mkdir -m 700 -- "$OUT" || return 2
    scenario_gate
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
    if [[ $# != 4 ]] || ! _gate_id "$1" || [[ $2 != min && $2 != newest ]] ||
        ! _gate_sha "$3" || ! _gate_sha "$4" || ! _gate_run_owned "$root" "$1" ||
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
    local worker='source "$1"; shift; scenario_gate; "$@"'
    local driver=$HERE/run-device-gate.sh
    if [[ $# != 4 || $root != /*/tmp/wpisnik-gate || $HOME != "$root/runs/${1-}/home" ]] ||
        ! _gate_id "$1" || [[ $2 != min && $2 != newest ]] ||
        ! _gate_sha "$3" || ! _gate_sha "$4" || ! _gate_run_owned "$root" "$1" ||
        ! lock_owned "$root/.state" "$1" || ! _gate_dir "$root/runs/$1/src" ||
        [[ $(pwd -P) != "$root/runs/$1/src" || $HERE != "$root/runs/$1/src/tools/emulator" ]] ||
        ! _gate_dir "$HOME/.launch" || ! python3 -IB "$HERE/gate-process.py" handoff "$HOME/.launch" 2>/dev/null ||
        ! mkdir -m 700 -- "$root/runs/$1/out" 2>/dev/null; then
        _gate_harness remote-entry
        return
    fi
    RUN_ID=$1 IMAGE=$2 SOURCE=$3 TREE=$4 DIRTY=clean
    RUN_PATH=$root/runs/$RUN_ID OUT=$root/runs/$RUN_ID/out APKS=$root/runs/$RUN_ID/out/apks
    AVD=wpisnik-gate-$RUN_ID S=$RUN_PATH/servers
    AVD_ATTEMPT=no FIXTURE_ATTEMPT=no STAGE_INTERRUPTED=no STAGE_FINISHING=no STEPS_DONE=no STAGE_OUTCOME=''
    STAGE_BASELINE=not-taken SSH_PORT_SELECTED=- HTTP_PORT_SELECTED=-
    declare -Ag SCOPE_PID=()
    STAGE_OWNER=$BASHPID
    child_start "$STAGE_OWNER" - STAGE_OWNER_START || { _gate_harness setup; return; }
    export RUN_ID IMAGE OUT APKS S AVD STAGE_OWNER STAGE_OWNER_START GATE_SCOPES=$OUT/.scopes GATE_CONTROL=$HOME/.launch
    mkdir -m 700 -- "$GATE_SCOPES" || { _gate_harness setup; return; }
    scenario_gate
    exec {STAGE_STDOUT}>&1 {STAGE_STDERR}>&2
    trap 'stage_finish "$?"' EXIT
    trap 'STAGE_INTERRUPTED=yes' INT TERM HUP
    exec </dev/null
    ulimit -c 0 || stage_die core
    scope_spawn transient cancel-watch 7200 bash -euo pipefail -c "$worker" bash "$driver" watch_cancel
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
    stage_command prepare 120 bash -euo pipefail -c "$worker" bash "$driver" "$PREPARE" >"$OUT/prepare.log" 2>&1 || stage_die build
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

    # Same clean emulator environment as the reference project. All writable locations are
    # inside the run directory; no inherited credentials or emulator options.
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
    stage_command boot 300 bash -euo pipefail -c "$worker" bash "$driver" stage_boot >"$OUT/boot.log" 2>&1 || {
        if [[ $? == 124 || -f $GATE_SCOPES/emulator.result ]]; then stage_die boot; fi
        stage_die adb
    }
    IFS= read -r TRANSPORT_ID <"$GATE_SCOPES/transport" && [[ $TRANSPORT_ID =~ ^[1-9][0-9]*$ ]] || stage_die adb
    export TRANSPORT_ID
    rc=0
    stage_command steps 3600 bash -euo pipefail -c "$worker" bash "$driver" "$STEPS" >"$OUT/steps.log" 2>&1 || rc=$?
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
    local rc=0
    mkfifo -m 600 -- "$LOCAL_TMP/control" || return 2
    # Keep SSH's stdin open without a real terminal and without giving the SSH
    # process a copy of the write end. Host death closes it automatically.
    exec {CONTROL_OUT}<>"$LOCAL_TMP/control" || return 2
    STAGE_SENT=yes
    # shellcheck disable=SC2029 # All interpolated arguments have fixed grammars.
    rsh 7900 "umask 077; cd ~/$REMOTE_DIR/runs/$RUN_ID/src && exec bash tools/emulator/run-device-gate.sh --launch $RUN_ID $IMAGE $SOURCE $TREE" \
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
                    'HARNESS_ERROR remote-entry'|'HARNESS_ERROR core'|'HARNESS_ERROR setup'|'HARNESS_ERROR build'|\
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

    local commit='' top status answer row rc=0 lock_dir=$HOME/.local/state/wpisnik-gate lock_fd git_home
    IMAGE=''
    while (( $# )); do
        case $1 in
            --image)
                if [[ -n $IMAGE || ( ${2-} != min && ${2-} != newest ) ]]; then
                    printf '%s\n' 'refused: --image needs min or newest'; return 2
                fi
                IMAGE=$2 ;;
            --commit)
                if [[ -n $commit ]] || ! _gate_sha "${2-}"; then
                    printf '%s\n' 'refused: --commit needs a full commit id'; return 2
                fi
                commit=$2 ;;
            *) printf '%s\n' 'refused: expected --image min|newest [--commit <sha>]'; return 2 ;;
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
    scenario_gate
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
    run_remote || rc=$?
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
