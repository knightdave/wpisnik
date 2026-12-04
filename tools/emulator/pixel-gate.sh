#!/usr/bin/env bash
# Run the two-build device gate on one owner-authorized physical Android device.
# The helpers share run paths with pixel_main's subshell and its EXIT trap.
# shellcheck disable=SC2031
set +x
pixel_here=$(cd -P -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd) || exit 2
# shellcheck source=tools/emulator/run-device-gate.sh
WPISNIK_GATE_LIB=1 source "$pixel_here/run-device-gate.sh" || exit 2

pixel_die() {
    outcome="HARNESS_ERROR $1"
    printf '%s\n' "$outcome"
    if [[ $admitted == no ]]; then
        if [[ -n $only ]]; then printf 'PIXEL GATE PARTIAL %s: FAILED\n' "$only"
        else printf '%s\n' 'PIXEL GATE FAILED'; fi
    fi
    exit 2
}

pixel_serial() {
    local listing
    listing=$(bounded 60 adb devices 2>/dev/null) || return 2
    LC_ALL=C awk '
        { sub(/\r$/, "") }
        NR == 1 { if ($0 != "List of devices attached") bad = 1; next }
        NF {
            count++
            if (NF != 2 || $2 != "device" || $1 ~ /^emulator-/ || $1 !~ /^[A-Za-z0-9._:-]+$/) bad = 1
            serial = $1
        }
        END { if (bad || count != 1) exit 2; print serial }
    ' <<<"$listing"
}

# Verify the listing rather than treating adb failure or diagnostics as empty.
# $1 and $2 are the ports to check; an empty second port is allowed in cleanup.
pixel_reverses_absent() {
    local listing
    listing=$(dadb reverse --list 2>&1) || return 2
    LC_ALL=C awk -v one="tcp:$1" -v two="tcp:${2-}" '
        NF == 0 { next }
        NF != 3 || $2 !~ /^[^:]+:.+$/ || $3 !~ /^[^:]+:.+$/ { bad = 1; next }
        $2 == one || $2 == two || $3 == one || $3 == two { present = 1 }
        END { if (bad) exit 2; if (present) exit 1 }
    ' <<<"$listing"
}

pixel_ports() {
    local p rc
    for ((p=18700; p<=18739; p++)); do
        rc=0
        free_port "$p" >/dev/null || rc=$?
        case $rc in
            0) ports+=("$p"); if (( ${#ports[@]} == 2 )); then return 0; fi ;;
            1) ;;
            *) return 2 ;;
        esac
    done
    return 2
}

pixel_git() { _gate_git "$T/git-home" -C "$CHECKOUT" "$@" 2>/dev/null; }

pixel_clean_head() {
    local top status
    top=$(pixel_git rev-parse --show-toplevel) && [[ $top == "$CHECKOUT" ]] &&
        status=$(pixel_git status --porcelain --untracked-files=all) && [[ -z $status ]]
}

pixel_prepare() {
    local outputs=$CHECKOUT/devicetest/build/outputs file
    local debug=$outputs/apk/debug/devicetest-debug.apk release=$outputs/apk/release/devicetest-release.apk
    local mapping=$outputs/mapping/release/mapping.txt
    for file in "$debug" "$release" "$mapping"; do
        [[ -s $file && -f $file && ! -L $file ]] || return 2
    done
    cp -- "$debug" "$release" "$APKS/" && cp -- "$mapping" "$APKS/release-mapping.txt" &&
        cp -- "$mapping" "$OUT/release-mapping.txt"
}

pixel_measure() {
    local sdk model fingerprint
    sdk=$(dadb shell 'getprop ro.build.version.sdk' 2>/dev/null) && [[ $sdk =~ ^[1-9][0-9]*$ ]] &&
        model=$(dadb shell 'getprop ro.product.model' 2>/dev/null) && [[ -n $model ]] &&
        fingerprint=$(dadb shell 'getprop ro.build.fingerprint' 2>/dev/null) && [[ -n $fingerprint ]] &&
        measure IMAGE - && measure SERIAL "$SERIAL" && measure SDK "$sdk" &&
        measure MODEL "$model" && measure FINGERPRINT "$fingerprint"
}

pixel_server_ports() (
    unset SSH_PORT HTTP_PORT
    [[ -f $S/env && ! -L $S/env ]] || return 2
    # Task 8 creates this private shell file with printf %q.
    # shellcheck source=/dev/null
    source "$S/env" || return 2
    [[ ${SSH_PORT-} == "$1" && ${HTTP_PORT-} == "$2" ]] && printf '%s\n' "$SSH_PORT" "$HTTP_PORT"
)

pixel_stop_servers() {
    bounded 240 "$HERE/git-servers.sh" stop "$S" >"$OUT/servers-stop.txt" 2>"$OUT/servers-stop.err" || return 2
    # The fixture can report stale identities before the final success line.
    # Keep both stdout (including the precise scope) and stderr as evidence.
    tail -n 1 -- "$OUT/servers-stop.txt" | cmp -s -- - <(printf 'STOPPED\n') ||
        tail -n 1 -- "$OUT/servers-stop.txt" | cmp -s -- - <(printf 'STOPPED fixture\n')
}

pixel_export() {
    local dest=$1 listing
    local -a files
    # The only pre-fixture export allowed by the library is provenance alone.
    if [[ -z $S || ( ! -e $S && ! -L $S ) ]]; then
        S='' export_evidence "$dest" "$OUT/provenance.txt"
    else
        # evidence_files excludes leaf symlinks. Check the fixture log's
        # parent too, so no unrelated sshd log can enter the allowlist.
        _gate_dir "$S" && { [[ ! -e $S/sshd && ! -L $S/sshd ]] || _gate_dir "$S/sshd"; } &&
            listing=$(evidence_files) && [[ -n $listing ]] && mapfile -t files <<<"$listing" &&
            export_evidence "$dest" "${files[@]}"
    fi
}

pixel_finish() {
    local rc=$1 package=absent reverses=removed servers=absent p dest exported=no
    trap - EXIT
    trap '' HUP INT TERM PIPE
    set +e
    if [[ $admitted == no ]]; then
        remove_tree "$T" || printf 'RETAINED %s\n' "$T"
        exit "$rc"
    fi

    # uninstall_owned never touches a package unless this run armed it. An
    # independent absence check also detects a new install we do not own.
    if ! uninstall_owned "$app" >"$T/uninstall.log" 2>&1 || ! package_absent "$app"; then package=present; fi
    for p in "${created[@]}"; do
        dadb reverse --remove "tcp:$p" >/dev/null 2>&1 || reverses=left
    done
    if (( ${#attempted[@]} )) && ! pixel_reverses_absent "${attempted[@]}"; then reverses=left; fi
    if [[ -n $S && ( -e $S || -L $S ) ]] && ! pixel_stop_servers; then servers=present; fi

    local -a facts=("PACKAGE=$package" "REVERSES=$reverses" "SERVERS=$servers")
    printf '%s\n' "${facts[*]}"
    if [[ $package != absent || $reverses != removed || $servers != absent ]]; then
        rc=3 outcome='HARNESS_ERROR cleanup'
    fi
    dest=$evidence_root/pixel-$RUN_ID
    if record_provenance "$outcome" "${facts[@]}" && mkdir -p -- "$evidence_root" && pixel_export "$dest"; then
        exported=yes
        printf 'EVIDENCE %s\n' "$dest"
    else
        printf '%s\n' 'HARNESS_ERROR export'
        if [[ $rc != 3 ]]; then rc=2; fi
    fi
    if [[ $rc != 3 && $exported == yes ]] && ! remove_tree "$T"; then
        printf '%s\n' 'HARNESS_ERROR state-removal'
        rc=2
    fi
    if [[ -e $T || -L $T ]]; then
        printf 'RETAINED %s\n' "$T"
        if [[ -n $S ]]; then printf 'FIXTURE %s\n' "$S"; fi
    fi
    if [[ $rc == 3 ]]; then printf '%s\n' 'PIXEL GATE FAILED cleanup'; fi
    if [[ -n $only ]]; then
        if [[ $rc == 0 ]]; then printf 'PIXEL GATE PARTIAL %s: PASSED\n' "$only"
        else printf 'PIXEL GATE PARTIAL %s: FAILED\n' "$only"; fi
    elif [[ $rc == 0 ]]; then printf '%s\n' 'PIXEL GATE PASSED'
    elif [[ $rc != 3 ]]; then printf '%s\n' 'PIXEL GATE FAILED'; fi
    # Print the exported, redacted summary, never the private working copy.
    if [[ $exported == yes && -f $dest/summary.txt ]]; then tail -n +1 -- "$dest/summary.txt"; fi
    exit "$rc"
}

pixel_interrupted() { [[ $interrupted == no ]] || pixel_die interrupted; }

pixel_main() (
    set -euo pipefail
    shopt -u nocasematch
    umask 077
    ulimit -c 0
    export LC_ALL=C
    # Use the serial-selected library transport, never the emulator transport.
    unset GATE_SCOPES WPISNIK_GIT_SERVERS_LIB
    local only='' lock_dir=$HOME/.local/state/wpisnik-gate lock_path lock_fd listing p rc=0 worst=0 build rows
    local admitted=no interrupted=no outcome='HARNESS_ERROR setup' app
    local -a builds=(debug release) ports=() reversed_ports=() attempted=() created=()
    if (( $# )); then
        if [[ $# != 2 || $1 != --only || ( $2 != debug && $2 != release ) ]]; then
            printf '%s\n' 'Usage: pixel-gate.sh [--only debug|release]' >&2
            exit 2
        fi
        only=$2 builds=("$2")
    fi
    CHECKOUT=$(cd -P -- "$HERE/../.." && pwd) || pixel_die checkout
    SERIAL=$(pixel_serial) || pixel_die 'expected one non-emulator device in state device'
    lock_path=$lock_dir/pixel-$SERIAL.lock
    if ! { mkdir -p -- "$lock_dir" && _gate_dir "$lock_dir" &&
        [[ ! -L $lock_path && ( ! -e $lock_path || ( -f $lock_path && -O $lock_path ) ) ]] &&
        exec {lock_fd}>>"$lock_path" && flock -n "$lock_fd"; } 2>/dev/null; then
        pixel_die 'Pixel lock busy or unavailable'
    fi

    mkdir -p -- "$HOME/tmp" || pixel_die state
    T=$(mktemp -d -- "$HOME/tmp/wpisnik-pixel-gate.XXXX") || pixel_die state
    trap 'pixel_finish "$?"' EXIT
    # Defer cleanup until the result of an in-flight setup command is known.
    trap 'interrupted=yes' HUP INT TERM
    if ! { mkdir -- "$T/git-home" && _gate_clear_git_env "$T/git-home" "$CHECKOUT"; }; then pixel_die checkout; fi
    pixel_clean_head || pixel_die 'checkout must be clean'
    if ! { SOURCE=$(pixel_git rev-parse --verify 'HEAD^{commit}') && TREE=$(pixel_git rev-parse --verify "$SOURCE^{tree}") &&
        _gate_sha "$SOURCE" && _gate_sha "$TREE"; }; then pixel_die checkout; fi
    DIRTY=clean

    app=$(_gate_app)
    package_absent "$app" || rc=$?
    case $rc in
        0) ;;
        1) pixel_die 'test package already present' ;;
        *) pixel_die 'test package absence not verified' ;;
    esac
    pixel_ports || pixel_die 'two free fixture ports not found'
    pixel_reverses_absent "${ports[@]}" || pixel_die 'fixture reverse ports not verified free'
    pixel_interrupted

    RUN_ID=$(date +%Y%m%d-%H%M%S)-$(od -An -N2 -tx1 /dev/urandom | tr -d ' \n')
    _gate_id "$RUN_ID" || pixel_die run-id
    local evidence_root=${WPISNIK_EVIDENCE:-$CHECKOUT/build/device-gate}
    if [[ $evidence_root != /* ]]; then evidence_root=$PWD/$evidence_root; fi
    OUT=$T/out APKS=$T/apks S='' IMAGE=pixel WANT_SDK='' HOSTADDR=127.0.0.1
    mkdir -- "$OUT" "$APKS" || pixel_die state
    scenario_gate
    admitted=yes
    printf 'RUN %s\nPIXEL %s\nPORTS ssh=%s http=%s\n' "$RUN_ID" "$SERIAL" "${ports[@]}"
    pixel_measure || pixel_die adb
    pixel_interrupted
    # Do not let a Gradle daemon or fixture supervisor inherit the phone lock.
    (exec {lock_fd}>&-; cd -- "$CHECKOUT" && bounded 2400 ./gradlew :devicetest:assembleDebug :devicetest:assembleRelease) \
        >"$T/build.log" 2>&1 || pixel_die build
    pixel_interrupted
    pixel_clean_head && [[ $(pixel_git rev-parse --verify 'HEAD^{commit}') == "$SOURCE" ]] || pixel_die 'checkout changed during build'
    pixel_prepare >"$T/prepare.log" 2>&1 || pixel_die build

    S=$T/servers
    (exec {lock_fd}>&-; exec timeout -k 5 180 "$HERE/git-servers.sh" start "$S" "${ports[@]}") \
        >"$T/servers-start.log" 2>&1 || pixel_die servers-start
    pixel_interrupted
    listing=$(pixel_server_ports "${ports[@]}" 2>"$T/servers-env.log") && mapfile -t reversed_ports <<<"$listing" &&
        [[ ${#reversed_ports[@]} == 2 ]] || pixel_die servers-env
    for p in "${reversed_ports[@]}"; do
        attempted+=("$p")
        dadb reverse --no-rebind "tcp:$p" "tcp:$p" >/dev/null 2>&1 || pixel_die reverse
        created+=("$p")
        pixel_interrupted
    done

    for build in "${builds[@]}"; do
        rc=0
        build_sequence "$build" 2>>"$T/steps.err" || rc=$?
        pixel_interrupted
        if (( rc > worst )); then worst=$rc; fi
        # A harness failure can mean transport or ownership is uncertain.
        # Do not attempt another install on that phone in the same run.
        if [[ $rc == 2 ]]; then break; fi
    done
    if [[ $worst == 0 ]]; then
        rows=$((6 * ${#builds[@]}))
        awk -v rows="$rows" 'NF != 2 || $2 != "PASS" { bad = 1 } END { exit (bad || NR != rows) }' \
            "$OUT/summary.txt" || pixel_die summary
        outcome=PASS
    elif [[ $worst == 1 ]]; then outcome='CHECK_FAILED steps'
    else outcome='HARNESS_ERROR steps'; fi
    exit "$worst"
)

if [[ ${BASH_SOURCE[0]} == "$0" || ${WPISNIK_PIXEL_LIB:-0} != 1 ]]; then
    pixel_main "$@"
fi
