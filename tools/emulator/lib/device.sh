# shellcheck shell=bash
# Android package, phase and compilation checks shared by the emulator and Pixel.
_gate_app() { printf '%s\n' pl.rycerz.wpisnik.devicetest; }
_gate_probe() { printf '%s\n' pl.rycerz.wpisnik.gateprobe; }

dadb() {
    local LC_ALL=C limit=60 format rest arg count=0 cmd
    if [[ ${1-} == --timeout ]]; then
        [[ ${2-} =~ ^[1-9][0-9]{0,3}$ ]] || { _gate_harness dadb-timeout; return; }
        limit=$2
        shift 2
    fi
    if [[ ${access_fixture:-no} == yes ]] && (( limit > 60 )); then limit=60; fi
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
            if ($3 !~ /^"[1-9][0-9]*(\.[0-9]+)*"$/) exit 1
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
    shift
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
    dadb --timeout 180 install "$@" -t "$APKS/$file" >/dev/null 2>&1 || { _gate_harness install; return; }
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

# The previous keygen phase created this package-specific directory. The test
# app consumes the file once and verifies the digest before using any field.
_gate_transfer() (
    set +x
    umask 077
    local nonce=$1 file digest
    [[ $nonce =~ ^[0-9A-Za-z-]{1,64}$ ]] || return 2
    file=$(mktemp -- "$S/transfer.XXXXXXXX") || return 2
    trap 'rm -f -- "$file"' EXIT
    run_extras >"$file" && digest=$(sha256sum <"$file") &&
        dadb push "$file" "/sdcard/Android/data/$(_gate_app)/files/$nonce" >/dev/null 2>&1 || return 2
    printf '%s\n' "${digest%% *}"
)

_gate_launch_phase() {
    local kind=$1 nonce=$2 response
    shift 2
    if [[ $kind == keygen ]]; then
        response=$(dadb shell 'am start -W -n pl.rycerz.wpisnik.devicetest/.CheckActivity --es phase %s --es nonce %s' "$kind" "$nonce" 2>&1) || return 2
    else
        response=$(dadb shell 'am start -W -n pl.rycerz.wpisnik.devicetest/.CheckActivity --es phase %s --es nonce %s --es digest %s' \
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
    local observed_pid missed_start=no launch_epoch remaining digest='' pid_rc=0 launch_failure=''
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
        if ! digest=$(_gate_transfer "$nonce") || [[ ! $digest =~ ^[0-9a-f]{64}$ ]]; then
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
    _gate_launch_phase "$kind" "$nonce" "$digest" &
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

# Scenario commands report one outcome whose type agrees with their exit code.
_setup_read_verdict() {
    [[ $2 != *$'\n'* && $2 != *$'\r'* ]] || return 1
    case $1:$2 in
        0:PASS|1:'CHECK_FAILED '[![:space:]]*|2:'HARNESS_ERROR '[![:space:]]*) return 0 ;;
        *) return 1 ;;
    esac
}

# setup_read_phase <phase> [<instrumentation class>]: one instrumented scenario phase.
setup_read_phase() {
    local phase=$1 class=${2:-SetupAndReadScenario} nonce=$RUN_ID-scenario-$1 path=$OUT/$IMAGE-scenario-$1
    local app=pl.rycerz.wpisnik tester=pl.rycerz.wpisnik.devicetest
    local epoch t0 listing app_uid tester_uid result scan_rc=0 instrument_rc=0
    case $class in
        SetupAndReadScenario|WriteAndSendScenario|SharePhotosScenario|EditPostsScenario|DeliveryScenario) ;;
        *) _gate_harness scenario-class; return ;;
    esac
    # A freshly booted emulator can draw the activity behind its lock screen.
    dadb shell 'input keyevent KEYCODE_WAKEUP && wm dismiss-keyguard' >/dev/null ||
        { _gate_harness prepare-screen; return; }
    # shellcheck disable=SC2016 # Expanded by the device shell.
    epoch=$(dadb shell 'e=$(date +%%s); while [ "$(date +%%s)" = "$e" ]; do sleep 0.1; done; echo $e') &&
        [[ $epoch =~ ^[0-9]{1,18}$ ]] || { _gate_harness clock; return; }
    t0=$((10#$epoch + 1)).000
    if ! listing=$(dadb shell 'pm list packages -U %s' "$app") ||
        ! app_uid=$(_gate_uid "$app" <<<"$listing") ||
        ! listing=$(dadb shell 'pm list packages -U %s' "$tester") ||
        ! tester_uid=$(_gate_uid "$tester" <<<"$listing"); then
        _gate_harness uid
        return
    fi

    local host=127.0.0.1
    if [[ ${access_fixture:-no} == yes ]]; then host=10.0.2.2; fi
    local address="ssh://$GIT_USER@$host:$SSH_PORT$SRV/site.git" anchor
    if [[ $class:$phase == SharePhotosScenario:untrusted ]]; then
        address="https://127.0.0.1:$HTTP_PORT"
    elif [[ $class == SharePhotosScenario && ( $phase == missing || $phase == uploaded ) ]]; then
        anchor=$(_gate_b64_file "$CA_PEM") &&
            dadb shell 'am instrument -e nonce %s -e anchor %s pl.rycerz.wpisnik.gateprobe/.FixtureTrust' \
                "$nonce" "$anchor" >/dev/null || { _gate_harness fixture-trust; return; }
    fi
    dadb --timeout 600 shell 'am instrument -w -r -e class pl.rycerz.wpisnik.devicetest.%s#%s -e nonce %s -e address %s -e hostFp %s -e posts %s pl.rycerz.wpisnik.devicetest.test/androidx.test.runner.AndroidJUnitRunner' \
        "$class" "$phase" "$nonce" "$address" "$HOST_FP" "$POSTS" \
        >"$path.instrument.txt" 2>&1 || instrument_rc=$?
    # Only the natural wake must leave the registered job intact.
    if [[ $class:$phase != DeliveryScenario:natural ]]; then
        dadb shell 'am force-stop %s' "$app" >/dev/null || { _gate_harness adb force-stop; return; }
    fi
    if ! dadb logcat -d -v threadtime -T "$t0" "--uid=$app_uid,$tester_uid" >"$path.txt" ||
        ! dadb logcat -d -v threadtime -T "$t0" >"$path.full.txt"; then
        _gate_harness logcat
        return
    fi

    if [[ -n ${anchor:-} ]] && ! grep -Eq "WpisnikFixture: Photo TLS pid=[0-9]+ nonce=$nonce$" "$path.txt"; then
        _gate_harness fixture-trust
        return
    fi

    # read -d '' detects a NUL and preserves trailing newlines on EOF.
    scan_log "$path.txt" "scenario-$phase" "$nonce" >"$path.verdict" || scan_rc=$?
    if [[ ! -r $path.verdict ]] || IFS= read -r -d '' result <"$path.verdict"; then
        _gate_harness scanner-verdict
        return
    fi
    result=${result%$'\n'}
    _setup_read_verdict "$scan_rc" "$result" || { _gate_harness scanner-verdict; return; }
    # A failed check also fails the instrumentation test. Keep the more specific scanner verdict.
    if (( scan_rc == 0 )) &&
        { (( instrument_rc != 0 )) || ! grep -Fxq 'OK (1 test)' "$path.instrument.txt" ||
            ! grep -Fxq 'INSTRUMENTATION_CODE: -1' "$path.instrument.txt"; }; then
        result='CHECK_FAILED instrumentation'
    fi
    printf '%s\n' "$result" || return 2
    outcome_exit "$result"
}

_setup_read_install() {
    local sdk idle windows anr_window='Window #[0-9]+ Window\{[^}]* Application Not Responding: '
    sdk=$(dadb shell 'getprop ro.build.version.sdk') && [[ $sdk == "$WANT_SDK" ]] ||
        { _gate_harness sdk; return; }
    # Boot completion can precede launcher startup. An existing system error dialog
    # takes focus from the app and makes every subsequent UI check misleading.
    idle=$(dadb --timeout 120 shell 'am wait-for-broadcast-idle') && [[ ${idle,,} == *'all broadcast queues are idle'* ]] ||
        { _gate_harness boot-idle; return; }
    windows=$(dadb shell 'dumpsys window windows') && [[ $windows == *'Window #'* ]] ||
        { _gate_harness boot-windows; return; }
    if [[ $windows =~ $anr_window ]]; then _gate_harness boot-anr; return; fi
    # An incremental install can report success for speed compilation while running from the APK.
    if [[ ${publishing_fixture:-no} == yes ]]; then install_measured probe || return; fi
    install_measured app --no-incremental && install_measured devicetest && install_measured instr
}

_setup_read_key() {
    local result key rc=0
    if ! dadb reverse --no-rebind "tcp:$SSH_PORT" "tcp:$SSH_PORT" >/dev/null ||
        ! dadb reverse --no-rebind "tcp:$HTTP_PORT" "tcp:$HTTP_PORT" >/dev/null; then
        _gate_harness reverse
        return
    fi
    result=$(setup_read_phase key) || rc=$?
    if (( rc < 2 )); then
        if ! key=$(pubkey_from_log "$OUT/$IMAGE-scenario-key.txt") || ! _gate_authorize "$key"; then
            _gate_harness authorize
            return
        fi
    fi
    printf '%s\n' "$result" || return 2
    return "$rc"
}

# Remove both reverse port mappings and verify that neither is left.
_scenario_unreverse() {
    local list port="(^|[[:space:]])tcp:($SSH_PORT|$HTTP_PORT)($|[[:space:]])"
    if ! dadb reverse --remove "tcp:$SSH_PORT" >/dev/null ||
        ! dadb reverse --remove "tcp:$HTTP_PORT" >/dev/null ||
        ! list=$(dadb reverse --list) || [[ $list =~ $port ]]; then
        _gate_harness reverse
    fi
}

_setup_read_read() {
    local result rc=0
    result=$(setup_read_phase read) || rc=$?
    if (( rc < 2 )); then _scenario_unreverse || return; fi
    printf '%s\n' "$result" || return 2
    return "$rc"
}

_setup_read_offline() {
    local result rc=0
    result=$(setup_read_phase offline) || rc=$?
    if (( rc < 2 )); then
        compile_speed scenario 2 pl.rycerz.wpisnik || return
    fi
    printf '%s\n' "$result" || return 2
    return "$rc"
}

# _scenario_steps <step runner> <after hook>|- <step>...: run the steps in order
# and record one outcome for each. The hook runs in this shell after each step
# and may replace its result and rc. A harness error ends the scenario.
_scenario_steps() {
    local runner=$1 after=$2 step result rc worst=0
    local SSH_PORT HTTP_PORT SRV HOST_FP POSTS GIT_USER
    shift 2
    # shellcheck source=/dev/null
    source "$S/env" || { _gate_harness servers; return; }
    for step; do
        rc=0
        result=$("$runner" "$step") || rc=$?
        # Install and compile report success through their status alone.
        if [[ $rc == 0 && -z $result && ( $step == install || $step == compile ) ]]; then
            result=PASS
        elif ! _setup_read_verdict "$rc" "$result"; then
            result='HARNESS_ERROR step-result' rc=2
        fi
        if [[ $after != - ]]; then "$after" "$step"; fi
        printf '%s-scenario-%s %s\n' "$IMAGE" "$step" "$result" >>"$OUT/summary.txt" ||
            { _gate_harness evidence; return; }
        if (( rc > worst )); then worst=$rc; fi
        # Edits depend on an unbroken chain of verified server commits. A failed
        # phase cannot supply the parent required by the next one.
        if (( rc == 2 )) || [[ ( ${edit_fixture:-no} == yes || ${publishing_fixture:-no} == yes || ${delivery_fixture:-no} == yes || ${access_fixture:-no} == yes ) && $rc != 0 ]]; then break; fi
    done
    return "$worst"
}

_setup_read_step() {
    case $1 in
        install) _setup_read_install ;;
        compile) compile_speed scenario 1 pl.rycerz.wpisnik ;;
        key) _setup_read_key ;;
        read) _setup_read_read ;;
        offline) _setup_read_offline ;;
        *) _gate_harness step ;;
    esac
}

# One list per scenario. The run follows it and scenario_ok checks it.
# shellcheck disable=SC2086 # One word per step.
setup_read_names='install compile key read offline'
setup_read_steps() { _scenario_steps _setup_read_step - $setup_read_names; }

# The write and send scenario reads the fixture's site.git itself. Every Git
# command runs bounded, with a cleared environment and its own empty HOME.
# A failed command is a harness error, never a failed check.
_gate_server_git() (
    local git_home
    mkdir -p -- "$HOME/tmp" && git_home=$(mktemp -d -- "$HOME/tmp/wpisnik-server-git.XXXXXX") || return 2
    trap 'rmdir -- "$git_home"' EXIT
    bounded 30 env -i PATH="$PATH" HOME="$git_home" LC_ALL=C GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null \
        GIT_TERMINAL_PROMPT=0 GIT_NO_REPLACE_OBJECTS=1 git --git-dir="$SRV/site.git" "$@"
)

_gate_server_oid() { [[ $1 =~ ^([0-9a-f]{40}|[0-9a-f]{64})$ ]]; }

_gate_server_tip() {
    local tip
    tip=$(_gate_server_git rev-parse --verify --end-of-options 'refs/heads/main^{commit}') &&
        _gate_server_oid "$tip" || return 2
    printf '%s\n' "$tip"
}

# _gate_server_absent <commit> <path>...: 0 when a successful tree read lists
# none of the paths, 1 when it lists any, 2 when the read fails.
_gate_server_absent() {
    local listing
    listing=$(_gate_server_git ls-tree "$1" "${@:2}") || return 2
    [[ -z $listing ]]
}

# _gate_server_pinned <commit> <path>: 0 when main is exactly the commit and
# the path is absent from it, 1 when it is not, 2 when a read fails.
_gate_server_pinned() {
    local tip rc=0
    tip=$(_gate_server_tip) || return 2
    _gate_server_absent "$tip" "$2" || rc=$?
    if (( rc == 2 )); then return 2; fi
    (( rc == 0 )) && [[ $tip == "$1" ]]
}

# read -d '' keeps every byte but NUL and succeeds only when it meets a NUL:
# _gate_server_bytes <file> <name> fails on a NUL, else sets <name> to all of it.
# shellcheck disable=SC2034 # A name reference: the read sets the caller's variable.
_gate_server_bytes() {
    local -n bytes=$2
    if IFS= read -r -d '' bytes <"$1"; then return 1; fi
    return 0
}

# The commit object's message must start with exactly this subject paragraph.
_gate_server_subject() {
    local LC_ALL=C object paragraph
    _gate_server_bytes "$1" object || return 1
    [[ $object == *$'\n\n'* ]] || return 1
    paragraph=${object#*$'\n\n'}
    paragraph=${paragraph%%$'\n\n'*}
    [[ ${paragraph%$'\n'} == "$2" ]]
}

# The exact header lines the app writes into each post for this fixture's
# folder, learned from the fixture's posts (mkrepo.sh): title and description
# in double quotes (from PostRules.autoTitle and autoDescription of the body),
# publishDate as a plain iso-z date, tags as an empty inline list; no language
# and no draft key. <date> stands for the date value.
_write_send_header() {
    case $1 in
        src/content/post/ferry-at-dawn.md)
            printf '%s\n' '---' 'title: "Ferry at dawn"' 'description: "Ferry at dawn. The harbour was quiet."' \
                'publishDate: <date>' 'tags: []' '---' '' ;;
        src/content/post/rain-on-the-pier.md)
            printf '%s\n' '---' 'title: "Rain on the pier"' 'description: "Rain on the pier. Nobody fished."' \
                'publishDate: <date>' 'tags: []' '---' '' ;;
        src/content/post/quiet-bay.md)
            printf '%s\n' '---' 'title: "Quiet bay"' 'description: "Quiet bay. Two small boats."' \
                'publishDate: <date>' 'tags: []' '---' '' ;;
        *) return 1 ;;
    esac
}

# _gate_server_body <file> <path> <body>: the file is exactly the header lines
# of that path (LF only, the date in iso-z form) followed by the body bytes.
_gate_server_body() {
    local LC_ALL=C content line expected
    local date='^publishDate: [0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$'
    local -a header
    mapfile -t header < <(_write_send_header "$2") && (( ${#header[@]} == 7 )) || return 1
    _gate_server_bytes "$1" content || return 1
    for expected in "${header[@]}"; do
        [[ $content == *$'\n'* ]] || return 1
        line=${content%%$'\n'*}
        content=${content#*$'\n'}
        if [[ $expected == 'publishDate: <date>' ]]; then
            [[ $line =~ $date ]] || return 1
        else
            [[ $line == "$expected" ]] || return 1
        fi
    done
    [[ $content == "$3" ]]
}

# _gate_server_post <start> <base> <count> <path> <subject> <body> [<handoff>]:
# main is one new commit on <base>, <count> commits after <start>, that adds
# exactly <path> as a regular file with this body. Prints nothing when it holds
# and, given a handoff file, writes the verified commit there for the runner.
_gate_server_post() {
    local start=$1 base=$2 count=$3 path=$4 subject=$5 body=$6 handoff=${7-} tip answer oid
    local blob=$scenario_dir/blob commit=$scenario_dir/commit
    tip=$(_gate_server_tip) || { _gate_harness server-read; return; }
    answer=$(_gate_server_git rev-list --count "$start..$tip") || { _gate_harness server-read; return; }
    [[ $answer == "$count" ]] || { _gate_check_failed server-post; return; }
    answer=$(_gate_server_git rev-list --parents -n 1 "$tip") || { _gate_harness server-read; return; }
    [[ $answer == "$tip $base" ]] || { _gate_check_failed server-post; return; }
    _gate_server_git cat-file commit "$tip" >"$commit" || { _gate_harness server-read; return; }
    _gate_server_subject "$commit" "$subject" || { _gate_check_failed server-post; return; }
    answer=$(_gate_server_git diff-tree -r --no-renames --name-only "$base" "$tip") || { _gate_harness server-read; return; }
    [[ $answer == "$path" ]] || { _gate_check_failed server-post; return; }
    answer=$(_gate_server_git ls-tree "$tip" "$path") || { _gate_harness server-read; return; }
    oid=${answer#100644 blob }
    oid=${oid%%$'\t'*}
    if ! _gate_server_oid "$oid" || [[ $answer != "100644 blob $oid"$'\t'"$path" ]]; then
        _gate_check_failed server-post
        return
    fi
    _gate_server_git cat-file blob "$oid" >"$blob" || { _gate_harness server-read; return; }
    _gate_server_body "$blob" "$path" "$body" || { _gate_check_failed server-post; return; }
    if [[ -n $handoff ]]; then printf '%s\n' "$tip" >"$handoff" || { _gate_harness evidence; return; }; fi
}

# Fixed limit for the emulator's default network to go or come back. The
# selftest redefines this private helper inside a subshell on a fake device.
_write_send_network_limit() { printf '20\n'; }

# _write_send_network none|online: poll dumpsys until the active default
# network is gone or present again, within the limit.
_write_send_network() {
    local want=$1 deadline remaining answer state
    deadline=$((SECONDS + $(_write_send_network_limit)))
    while (( (remaining = deadline - SECONDS) > 0 )); do
        answer=$(dadb --timeout "$remaining" shell 'dumpsys connectivity') || return 1
        state=$(LC_ALL=C awk '
            { sub(/^[[:space:]]+/, ""); sub(/[[:space:]]+$/, "") }
            index($0, "Active default network: ") == 1 { count++; value = substr($0, 25) }
            END { if (count == 1) print value }
        ' <<<"$answer") || return 1
        if [[ $want == none && $state == none ]] || [[ $want == online && $state =~ ^[0-9]+$ ]]; then
            return 0
        fi
        sleep 1
    done
    return 1
}

# A saved commit id from the scenario's directory.
_write_send_saved() {
    local id
    id=$(<"$scenario_dir/$1") && _gate_server_oid "$id" || return 1
    printf '%s\n' "$id"
}

_write_send_send() {
    local result start answer rc=0 ferry=src/content/post/ferry-at-dawn.md
    start=$(_gate_server_tip) || { _gate_harness server-read; return; }
    _gate_server_absent "$start" "$ferry" src/content/post/rain-on-the-pier.md || rc=$?
    case $rc in
        0) ;;
        1) _gate_harness server-start; return ;;
        *) _gate_harness server-read; return ;;
    esac
    printf '%s\n' "$start" >"$scenario_dir/start" || { _gate_harness evidence; return; }
    result=$(setup_read_phase send WriteAndSendScenario) || rc=$?
    if (( rc == 0 )); then
        answer=$(_gate_server_post "$start" "$start" 1 "$ferry" 'post: Ferry at dawn' \
            'Ferry at dawn. The harbour was quiet.' "$scenario_dir/verified") || rc=$?
        if (( rc != 0 )); then
            result=$answer
        elif [[ ${edit_fixture:-no} == yes ]]; then
            local seed verified
            seed=$(_write_send_saved seed) && verified=$(_write_send_saved verified) ||
                { _gate_harness edit-parent; return; }
            [[ $seed == "$start" ]] || { _gate_check_failed edit-premature; return; }
            _edit_history posted "$start" "$verified" send || return
        fi
    fi
    printf '%s\n' "$result" || return 2
    return "$rc"
}

# The runner holds the send's verdict and the commit it verified
# (scenario_send, scenario_pin, set by _write_send_after); nothing is read back
# from a file. Only after a failed send does queued pin the tip it finds, and
# the runner reads that pin once, right after this step. A pinned post
# replaced before the phase is the step's first failure, but the phase still
# runs so delivered meets the state it expects.
_write_send_queued() {
    local result pin verified=yes replaced=no rc=0 pinned=0 rain=src/content/post/rain-on-the-pier.md
    case ${scenario_send-} in
        passed)
            pin=${scenario_pin-}
            _gate_server_oid "$pin" || { _gate_harness server-read; return; } ;;
        failed)
            verified=no
            pin=$(_gate_server_tip) || { _gate_harness server-read; return; } ;;
        *) _gate_harness server-read; return ;;
    esac
    if [[ $verified == no ]]; then
        printf '%s\n' "$pin" >"$scenario_dir/pin" || { _gate_harness evidence; return; }
    else
        # Another child of the start in place of the verified post.
        _gate_server_pinned "$pin" "$rain" || pinned=$?
        if (( pinned == 2 )); then _gate_harness server-read; return; fi
        if (( pinned != 0 )); then replaced=yes pinned=0; fi
    fi
    # Armed before the enable: the scenario's exit switches airplane mode off again.
    : >"$scenario_dir/airplane" || { _gate_harness evidence; return; }
    if ! dadb shell 'cmd connectivity airplane-mode enable' >/dev/null || ! _write_send_network none; then
        _gate_harness offline
        return
    fi
    result=$(setup_read_phase queued WriteAndSendScenario) || rc=$?
    if (( rc == 0 )); then
        _gate_server_pinned "$pin" "$rain" || pinned=$?
        if (( pinned == 2 )); then _gate_harness server-read; return; fi
        if (( pinned != 0 )); then result='CHECK_FAILED sent-offline' rc=1; fi
    fi
    if (( rc < 2 )) && [[ $replaced == yes ]]; then result='CHECK_FAILED server-post' rc=1; fi
    printf '%s\n' "$result" || return 2
    return "$rc"
}

_write_send_delivered() {
    local result start=${scenario_start-} pin=${scenario_pin-} answer rc=0
    if ! _gate_server_oid "$start" || ! _gate_server_oid "$pin"; then
        _gate_harness server-read
        return
    fi
    if ! dadb shell 'cmd connectivity airplane-mode disable' >/dev/null || ! _write_send_network online; then
        _gate_harness online
        return
    fi
    rm -f -- "$scenario_dir/airplane" || { _gate_harness evidence; return; }
    result=$(setup_read_phase delivered WriteAndSendScenario) || rc=$?
    if (( rc == 0 )); then
        answer=$(_gate_server_post "$start" "$pin" 2 src/content/post/rain-on-the-pier.md 'post: Rain on the pier' \
            'Rain on the pier. Nobody fished.') || rc=$?
        if (( rc != 0 )); then result=$answer; fi
    fi
    if (( rc < 2 )); then
        _scenario_unreverse || return
        compile_speed scenario 2 pl.rycerz.wpisnik || return
    fi
    printf '%s\n' "$result" || return 2
    return "$rc"
}

# The six capture paths on the device, for one removal call.
_write_send_captures() {
    printf '%s\n' '/data/local/tmp/wpisnik-frame-1.png /data/local/tmp/wpisnik-frame-2.png /data/local/tmp/wpisnik-frame-3.png /data/local/tmp/wpisnik-frame-4.png /data/local/tmp/wpisnik-frame-5.png /data/local/tmp/wpisnik-frame-6.png'
}

# The first frame: day mode, a verified cold start of the app and six screen
# captures in the same shell call, each read back, decoded in scratch and
# published into the evidence by a rename, then removed from the device.
# Whatever fails is a harness error of this step, never a check failure. A
# marker armed before the burst lets the scenario's exit remove the captures
# when the step itself cannot.
_write_send_frame() {
    local n data file part burst answer launch statuses failure='' app=pl.rycerz.wpisnik
    dadb shell 'cmd uimode night no' >/dev/null || { _gate_harness frame night-mode; return; }
    dadb shell 'input keyevent KEYCODE_WAKEUP && wm dismiss-keyguard' >/dev/null ||
        { _gate_harness frame prepare-screen; return; }
    dadb shell 'am force-stop %s' "$app" >/dev/null || { _gate_harness frame force-stop; return; }
    : >"$scenario_dir/captures" || { _gate_harness evidence; return; }
    # The start does not wait, so the first capture can show the splash. The
    # device returns the start's own output, then one line with the start's
    # and the captures' statuses. A start that exits nonzero, prints an Error
    # or Warning line or never names the component is a refused launch; the
    # captures' status decides only after a good start.
    # shellcheck disable=SC2016 # The device shell expands these.
    burst='l=$(am start -n pl.rycerz.wpisnik/.MainActivity 2>&1); s=$?; { screencap -p /data/local/tmp/wpisnik-frame-1.png && screencap -p /data/local/tmp/wpisnik-frame-2.png && screencap -p /data/local/tmp/wpisnik-frame-3.png && screencap -p /data/local/tmp/wpisnik-frame-4.png && screencap -p /data/local/tmp/wpisnik-frame-5.png && screencap -p /data/local/tmp/wpisnik-frame-6.png; } >/dev/null 2>&1; c=$?;'
    # dadb formats the command with printf: %% and \\ reach the device as % and \.
    burst+=" printf '%%s\\\\n' \"\$l\"; printf 'wpisnik-launch=%%s wpisnik-capture=%%s\\\\n' \"\$s\" \"\$c\""
    if ! answer=$(dadb shell "$burst" 2>&1); then
        failure='frame capture'
    elif ! printf '%s\n' "$answer" >"$OUT/$IMAGE-scenario-launch.txt"; then
        # The start's own output and both statuses, as the device returned them: evidence for the launch check.
        failure='frame evidence'
    else
        statuses=${answer##*$'\n'} launch=${answer%$'\n'*}
        if [[ ! $statuses =~ ^wpisnik-launch=([0-9]+)\ wpisnik-capture=([0-9]+)$ ]]; then
            failure='frame capture'
        elif [[ ${BASH_REMATCH[1]} != 0 ]] || ! LC_ALL=C awk '
                /^(Error|Warning)/ { refused = 1 }
                index($0, "Starting: Intent {") == 1 && $0 ~ / cmp=pl\.rycerz\.wpisnik\/\.MainActivity[ }]/ { started = 1 }
                END { exit !(started && !refused) }
            ' <<<"$launch"; then
            failure='frame launch'
        elif [[ ${BASH_REMATCH[2]} != 0 ]]; then
            failure='frame capture'
        fi
    fi
    for n in 1 2 3 4 5 6; do
        [[ -z $failure ]] || break
        file=$OUT/$IMAGE-scenario-frame-$n.png part=$scenario_dir/frame-$n.png
        if ! data=$(dadb shell 'base64 -w0 /data/local/tmp/wpisnik-frame-%s.png' "$n") ||
            [[ ! $data =~ ^[A-Za-z0-9+/]+=*$ ]]; then
            failure="frame read $n"
        elif ! printf '%s' "$data" | base64 -d >"$part" 2>/dev/null || ! _gate_png "$part"; then
            failure="frame decode $n"
        elif ! mv -f -- "$part" "$file"; then
            failure="frame publish $n"
        elif ! dadb shell 'rm -f /data/local/tmp/wpisnik-frame-%s.png' "$n" >/dev/null; then
            failure="frame remove $n"
        fi
    done
    if [[ -n $failure ]]; then
        rm -f -- "$scenario_dir/frame-"[1-6].png
        if dadb shell "rm -f $(_write_send_captures)" >/dev/null; then
            rm -f -- "$scenario_dir/captures"
        else
            failure+=' (captures may remain)'
        fi
        _gate_harness "$failure"
        return
    fi
    rm -f -- "$scenario_dir/captures" || { _gate_harness evidence; return; }
    # The instrumented phases start the app themselves.
    dadb shell 'am force-stop %s' "$app" >/dev/null || { _gate_harness frame force-stop; return; }
    printf 'PASS\n'
}

# Both offline phases must see exactly the tip verified after the first text post.
_share_photo_offline() {
    local phase=$1 tip result rc=0
    [[ $scenario_send == passed ]] || { _gate_harness server-start; return; }
    if [[ $phase == photos ]]; then
        : >"$scenario_dir/airplane" || { _gate_harness evidence; return; }
        dadb shell 'cmd connectivity airplane-mode enable' >/dev/null || { _gate_harness offline; return; }
    fi
    _write_send_network none || { _gate_harness offline; return; }
    result=$(setup_read_phase "$phase" SharePhotosScenario) || rc=$?
    if (( rc == 0 )); then
        _write_send_network none || { _gate_harness offline; return; }
        tip=$(_gate_server_tip) || { _gate_harness server-read; return; }
        [[ $tip == "$scenario_pin" ]] || { _gate_check_failed sent-offline; return; }
    fi
    printf '%s\n' "$result" || return 2
    return "$rc"
}

# The fixture uses the Astro preset's numbered public/images paths. Only five
# regular files may have been added, in one commit directly on the pinned tip.
_gate_server_photos() {
    local base=$1 tip answer path index status=0 body='Quiet bay. Two small boats.' alt='A blue tile'
    local post=src/content/post/quiet-bay.md
    local -a paths=() additions=()
    tip=$(_gate_server_tip) || { _gate_harness server-read; return; }
    answer=$(_gate_server_git rev-list --parents -n 1 "$tip") || { _gate_harness server-read; return; }
    [[ $answer == "$tip $base" ]] || { _gate_check_failed photo-parent; return; }
    _gate_server_git cat-file commit "$tip" >"$scenario_dir/commit" || { _gate_harness server-read; return; }
    _gate_server_subject "$scenario_dir/commit" 'post: Quiet bay' || { _gate_check_failed photo-subject; return; }
    body+=$'\n'
    for index in 1 2 3 4; do
        path="images/quiet-bay-$index.webp"
        paths+=("public/$path")
        body+=$'\n'"![$alt](/$path)"
        alt=''
    done
    body+=$'\n'
    paths+=("$post")
    for path in "${paths[@]}"; do additions+=($'A\t'"$path"); done
    answer=$(_gate_server_git diff-tree -r --no-renames --name-status "$base" "$tip") ||
        { _gate_harness server-read; return; }
    [[ $answer == "$(printf '%s\n' "${additions[@]}")" ]] || { _gate_check_failed photo-paths; return; }
    for path in "${paths[@]}"; do
        answer=$(_gate_server_git ls-tree "$tip" "$path") || { _gate_harness server-read; return; }
        [[ $answer == "100644 blob "*$'\t'"$path" ]] || { _gate_check_failed photo-mode; return; }
        _gate_server_git cat-file blob "$tip:$path" >"$scenario_dir/${path##*/}" ||
            { _gate_harness server-read; return; }
    done
    _gate_server_body "$scenario_dir/quiet-bay.md" "$post" "$body" || { _gate_check_failed photo-body; return; }
    bounded 10 python3 -IB "$HERE/check-photos.py" "$scenario_dir" >"$OUT/$IMAGE-scenario-photos-server.txt" 2>&1 || status=$?
    case $status in
        0) return 0 ;;
        1) _gate_check_failed photo-bytes ;;
        *) _gate_harness photo-check ;;
    esac
}

_share_photo_published() {
    local result rc=0
    if ! dadb shell 'cmd connectivity airplane-mode disable' >/dev/null || ! _write_send_network online; then
        _gate_harness online
        return
    fi
    rm -f -- "$scenario_dir/airplane" || { _gate_harness evidence; return; }
    result=$(setup_read_phase published SharePhotosScenario) || rc=$?
    if (( rc == 0 )); then _gate_server_photos "$scenario_pin" || return; fi
    if (( rc < 2 )); then
        _scenario_unreverse || return
        compile_speed scenario 2 pl.rycerz.wpisnik || return
    fi
    printf '%s\n' "$result" || return 2
    return "$rc"
}

# Save both the transition and the identity and mode of each changed file.
_edit_history() {
    local operation=$1 parent=$2 tip=$3 step=$4
    {
        printf '%s %s %s\n' "$operation" "$parent" "$tip" &&
            _gate_server_git diff-tree -r --no-renames --no-commit-id --no-abbrev --raw "$parent" "$tip"
    } >"$OUT/$IMAGE-scenario-$step-server.txt" || { _gate_harness evidence; return; }
}

# Only the disposable fixture is changed. Each successful phase leaves its verified tip
# for the next one. Distinguish invalid application history from a broken fixture.
_edit_server() {
    local operation=$1 parent=$2 step=$3 answer status=0
    answer=$(bounded 40 python3 -IB "$HERE/edit-fixture.py" "$operation" "$SRV/site.git" "$parent") || status=$?
    if (( status == 1 )) && [[ $answer =~ ^edit-[a-z]+$ ]]; then _gate_check_failed "$answer"; return; fi
    if (( status != 0 )) || ! _gate_server_oid "$answer"; then _gate_harness edit-fixture; return; fi
    printf '%s\n' "$answer" >"$scenario_dir/$step" || { _gate_harness evidence; return; }
    _edit_history "$operation" "$parent" "$answer" "$step"
}

_edit_post_phase() {
    local phase=$1 parent previous operation result rc=0
    [[ $scenario_send == passed ]] || { _gate_harness server-start; return; }
    case $phase in
        edit)
            parent=$scenario_pin operation=unchanged
            : >"$scenario_dir/airplane" || { _gate_harness evidence; return; }
            dadb shell 'cmd connectivity airplane-mode enable' >/dev/null || { _gate_harness offline; return; }
            _write_send_network none || { _gate_harness offline; return; } ;;
        reopen|conflict|overwrite|delete)
            case $phase in
                reopen) previous=edit operation=advance ;;
                conflict) previous=reopen operation=unrelated ;;
                overwrite) previous=conflict operation=updated ;;
                delete) previous=overwrite operation=deleted ;;
            esac
            parent=$(_write_send_saved "$previous") || { _gate_harness edit-parent; return; }
            if [[ $phase == reopen ]]; then _write_send_network none || { _gate_harness offline; return; }; fi
            if [[ $phase == conflict ]]; then
                dadb shell 'cmd connectivity airplane-mode disable' >/dev/null && _write_send_network online ||
                    { _gate_harness online; return; }
                rm -f -- "$scenario_dir/airplane" || { _gate_harness evidence; return; }
            fi ;;
        *) _gate_harness step; return ;;
    esac
    result=$(setup_read_phase "$phase" EditPostsScenario) || rc=$?
    if (( rc == 0 )); then
        if [[ $phase == edit || $phase == reopen ]]; then
            _write_send_network none || { _gate_harness offline; return; }
        fi
        if [[ $phase == delete ]]; then _scenario_unreverse || return; fi
        _edit_server "$operation" "$parent" "$phase" || return
        if [[ $phase == delete ]]; then compile_speed scenario 2 pl.rycerz.wpisnik || return; fi
    fi
    printf '%s\n' "$result" || return 2
    return "$rc"
}

# Use the emulator's gateway to the loopback fixture. The app must request
# access to this private address itself. No reverse mapping grants it access.
site_access_names='install compile identity enrol repair send'
site_access_steps() {
    local access_fixture=yes installed_at=0
    _posting_steps $site_access_names
}

_access_identity() {
    local result key rc=0
    result=$(setup_read_phase identity) || rc=$?
    if (( rc != 0 )); then printf '%s\n' "$result"; return "$rc"; fi
    key=$(pubkey_from_log "$OUT/$IMAGE-scenario-identity.txt") && _gate_authorize "$key" ||
        { _gate_harness authorize; return; }
    printf '%s\n' "$result"
}

# A new server post must reach the phone only through the approved full transfer.
_access_repair() {
    local start advanced post
    start=$(_gate_server_tip) || { _gate_harness server-read; return; }
    post=$'---\ntitle: "Harbour news"\npublishDate: 2026-01-13T10:00:00Z\n---\n\nThe ferry is back.'
    if ! _gate_server_git config uploadpack.allowFilter false ||
        ! _gate_server_git fast-import --quiet --done <<END
commit refs/heads/main
committer Site <site@example.org> 1768298400 +0000
data 6
Update
from $start
M 100644 inline src/content/post/harbour-news.md
data ${#post}
$post
done
END
    then _gate_harness access-fixture; return; fi
    advanced=$(_gate_server_tip) && [[ $advanced != "$start" ]] &&
        printf '%s %s\n' "$start" "$advanced" >"$scenario_dir/advance" &&
        touch "$S/sshd/slow-read" || { _gate_harness access-fixture; return; }
    setup_read_phase repair
}

_access_audit() {
    local audit rc=0
    audit=$(bounded 45 python3 -IB "$HERE/check-access.py" "$S" "$OUT" \
        "$ANDROID_HOME/build-tools/$(_gate_catalog_version buildTools)/aapt2") || rc=$?
    if (( rc == 1 )) && [[ $audit =~ ^[a-z][a-z\ ]+$ ]]; then
        _gate_check_failed "access-audit $audit"
        return
    fi
    if (( rc != 0 )) || [[ ! $audit =~ ^verified\ [a-f0-9]{64}$ ]]; then
        _gate_harness access-audit
        return
    fi
    printf '%s\n' "$audit" >"$OUT/$IMAGE-scenario-audit.txt" || _gate_harness evidence
}

_access_finish() {
    local start changed tip blob elapsed
    read -r start changed <"$scenario_dir/advance" && _gate_server_oid "$start" && _gate_server_oid "$changed" ||
        { _gate_harness access-fixture; return; }
    compile_speed scenario 2 pl.rycerz.wpisnik || return
    tip=$(_gate_server_tip) && blob=$(_gate_server_git rev-parse "$tip:src/content/post/ferry-at-dawn.md") &&
        _gate_server_oid "$blob" || { _gate_harness server-read; return; }
    [[ $changed == "$scenario_start" && $tip == "$scenario_pin" ]] || { _gate_check_failed access-history; return; }
    _access_audit || return
    elapsed=$((SECONDS - installed_at))
    printf '%s\n' "seconds $elapsed" "advance $start $changed" "publish $changed $tip" \
        "100644 $blob src/content/post/ferry-at-dawn.md" >"$OUT/$IMAGE-scenario-send-server.txt" ||
        { _gate_harness evidence; return; }
    (( elapsed > 0 && elapsed <= 600 )) || { _gate_check_failed access-duration; return; }
}

# On each restart compare the remote state with the last verified receipt.
_publishing_server() {
    local phase=$1 answer status=0
    answer=$(bounded 40 python3 -IB "$HERE/publishing.py" "$phase" "$OUT/$IMAGE-scenario" "$SRV" "${2-}") || status=$?
    if (( status == 1 )) && [[ $answer =~ ^CHECK_FAILED\ publishing-[a-z-]+$ ]]; then
        printf '%s\n' "$answer"
        return 1
    fi
    if (( status != 0 )); then _gate_harness publishing-fixture; return; fi
    if [[ $phase == seed ]]; then
        _gate_server_oid "$answer" && printf '%s\n' "$answer" >"$scenario_dir/seed" ||
            { _gate_harness publishing-seed; return; }
    fi
}

_publishing_phase() {
    local phase=$1 result seed
    if [[ $phase == untrusted ]]; then
        seed=$(_write_send_saved seed) && [[ $seed == "$scenario_start" ]] ||
            { _gate_harness publishing-parent; return; }
        _publishing_server base "$scenario_pin" || return
    fi
    result=$(setup_read_phase "$phase" SharePhotosScenario) || { local rc=$?; printf '%s\n' "$result"; return "$rc"; }
    if [[ $phase == finished ]]; then _scenario_unreverse || return; fi
    _publishing_server "$phase" || return
    if [[ $phase == finished ]]; then compile_speed scenario 2 pl.rycerz.wpisnik || return; fi
    printf '%s\n' "$result"
}

_write_send_step() {
    case $1 in
        install) _setup_read_install ;;
        compile) compile_speed scenario 1 pl.rycerz.wpisnik ;;
        identity) _access_identity ;;
        enrol) setup_read_phase enrol ;;
        repair) _access_repair ;;
        frame) _write_send_frame ;;
        key) _setup_read_key ;;
        # The reverse mappings stay: the app sends through them later.
        read)
            if [[ ${edit_fixture:-no} == yes ]]; then
                local start
                start=$(_gate_server_tip) || { _gate_harness server-read; return; }
                _edit_server seed "$start" seed || return
            elif [[ ${publishing_fixture:-no} == yes ]]; then
                _publishing_server seed "$HTTP_PORT" || return
            fi
            setup_read_phase read ;;
        send) _write_send_send ;;
        queued) _write_send_queued ;;
        delivered) _write_send_delivered ;;
        untrusted|missing|uploaded|paused|finished) _publishing_phase "$1" ;;
        photos|restart) _share_photo_offline "$1" ;;
        published) _share_photo_published ;;
        edit|reopen|conflict|overwrite|delete) _edit_post_phase "$1" ;;
        keyboard|withdraw|schedule|resume|immediate|together|natural|arrived) _delivery_phase "$1" ;;
        *) _gate_harness step ;;
    esac
}

# Runs in the scenario's runner after each step: it reads what the step saved
# once and keeps it in the runner's variables, which later steps inherit.
# The send's verdict is the runner's own; a saved commit that cannot be read
# turns the step into a harness error.
_write_send_after() {
    case $1:$rc in
        install:0) if [[ ${access_fixture:-no} == yes ]]; then installed_at=$SECONDS; fi ;;
        send:0)
            if ! scenario_start=$(_write_send_saved start) || ! scenario_pin=$(_write_send_saved verified); then
                result='HARNESS_ERROR server-read' rc=2
                return
            fi
            scenario_send=passed
            if [[ ${access_fixture:-no} == yes ]]; then
                local failure
                if failure=$(_access_finish); then :; else rc=$? result=$failure; fi
            fi ;;
        send:1)
            scenario_start=$(_write_send_saved start) || { result='HARNESS_ERROR server-read' rc=2; return; }
            scenario_send=failed ;;
        queued:[01])
            if [[ $scenario_send == failed ]] && ! scenario_pin=$(_write_send_saved pin); then
                result='HARNESS_ERROR server-read' rc=2
            fi ;;
    esac
}

# On every way out: the frame captures removed from the device and airplane
# mode switched off again if either may remain, then the scenario's directory
# removed. The EXIT action ignores HUP, INT and TERM before it calls this, so
# no signal cuts the teardown short; every device call is bounded by its
# deadline, and a call that the same signal killed gets one retry. Returning
# normally keeps the status the scenario exits with. None of it changes the
# verdict; what could not be done is said on stderr.
_write_send_leave() {
    [[ -n ${scenario_dir-} ]] || return 0
    if [[ -e $scenario_dir/captures ]] &&
        ! dadb shell "rm -f $(_write_send_captures)" >/dev/null 2>&1 &&
        ! dadb shell "rm -f $(_write_send_captures)" >/dev/null 2>&1; then
        printf '%s\n' 'write-send cleanup: the frame captures could not be removed from the device' >&2
    fi
    if [[ -e $scenario_dir/airplane ]] &&
        ! dadb shell 'cmd connectivity airplane-mode disable' >/dev/null 2>&1 &&
        ! dadb shell 'cmd connectivity airplane-mode disable' >/dev/null 2>&1; then
        printf '%s\n' 'write-send cleanup: airplane mode could not be switched off' >&2
    fi
    # The markers go with the directory: neither is read again.
    if ! bounded 30 find "$scenario_dir" -depth -delete 2>/dev/null || [[ -e $scenario_dir ]]; then
        printf 'write-send cleanup: %s could not be removed\n' "$scenario_dir" >&2
    fi
    return 0
}

# The scenario's scratch files (the start, the verified commit, the pin, Git
# objects read back) live in its own directory, not with the evidence.
# A subshell: its traps and scenario_dir stay inside, and the exit trap sees both.
write_send_names='install compile frame key read send queued delivered'
write_send_steps() { _posting_steps $write_send_names; }
share_photo_names='install compile key read send photos restart published'
share_photo_steps() { _posting_steps $share_photo_names; }
publishing_names='install compile key read send untrusted missing uploaded paused finished'
publishing_steps() {
    local publishing_fixture=yes
    _posting_steps $publishing_names
}

edit_post_names='install compile key read send edit reopen conflict overwrite delete'
edit_post_steps() {
    local edit_fixture=yes
    _posting_steps $edit_post_names
}

_posting_steps() (
    rc=0 scenario_dir='' scenario_start='' scenario_send='' scenario_pin=''
    # Guarded before the directory exists: the cleanup skips what is not there yet.
    trap "trap '' HUP INT TERM; _write_send_leave" EXIT
    trap 'exit 129' HUP
    trap 'exit 130' INT
    trap 'exit 143' TERM
    if ! mkdir -p -- "$HOME/tmp" || ! scenario_dir=$(mktemp -d -- "$HOME/tmp/wpisnik-write-send.XXXXXX"); then
        _gate_harness scratch
        exit 2
    fi
    _scenario_steps _write_send_step _write_send_after "$@" || rc=$?
    exit "$rc"
)
