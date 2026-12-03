#!/usr/bin/env bash
# Device-side gate library. Sourcing it does not start a run.
# The private capture helpers use Bash's dynamically scoped stream variables.
# shellcheck disable=SC2030,SC2031
HERE=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
# shellcheck source=tools/emulator/scan-log.sh
WPISNIK_SCAN_LIB=1 source "$HERE/scan-log.sh" || return 2

# Lifecycle helpers from Apofis tools/emulator/run-e2e.sh.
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
    # Keep the host developer's tag filters out of device evidence.
    bounded "$limit" env -u ANDROID_LOG_TAGS adb -s "$SERIAL" "$@"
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

# The async subshell execs timeout, so $! is the supervisor PID, not a shell
# between us and adb. TERM to timeout ends adb as well; wait reaps the supervisor.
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
    } >"$log" 2>"$log.err"
}

_gate_end_stream() {
    local rc=0 stopping=no
    [[ -n $stream ]] || return 0
    if alive "$stream" && kill -TERM "$stream" 2>/dev/null; then stopping=yes; fi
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
    local stream='' stream_log='' launch_pid=''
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
    local install_status=failed launch_status=- phase_pid=- logs_status=- stream='' stream_log=''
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
    local last_step label
    local -a steps=(install) fields
    package=$(_gate_app)
    if [[ $build == debug && $HOSTADDR == 10.0.2.2 ]]; then steps+=(protected); fi
    steps+=(keygen1 run1 compile keygen2 run2)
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
                    if ! after=$(compile_speed "$build" 2); then result=$after
                    elif ! _gate_reset; then result='HARNESS_ERROR reset'
                    fi
                fi
                ;;
            compile)
                if ! result=$(compile_speed "$build" 1); then :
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

# This task supplies the library, not the driver CLI.
if ! (return 0 2>/dev/null); then
    _gate_harness driver-unavailable
    exit 2
fi
