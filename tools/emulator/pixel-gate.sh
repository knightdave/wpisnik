#!/usr/bin/env bash
# Run the two-build device gate on one owner-authorized physical Android device.
# The invoked shell owns the per-run state and its EXIT trap.
# The sourced emulator helpers also assign these path names in their own subshells.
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

# For cleanup, distinguish an absent source (1) from a changed or unreadable
# mapping (2). Only an exact source and destination may be removed.
pixel_reverse_check() {
    local mode=$1 listing
    listing=$(dadb reverse --list 2>&1) || return 2
    LC_ALL=C awk -v mode="$mode" -v one="tcp:$2" -v two="tcp:${3-}" '
        NF == 0 { next }
        NF != 3 || $2 !~ /^[^:]+:.+$/ || $3 !~ /^[^:]+:.+$/ { bad = 1; next }
        $2 == one { sources++; if ($3 == one) exact++ }
        $2 == one || $2 == two || $3 == one || $3 == two { present = 1 }
        END {
            if (bad) exit 2
            if (mode == "absent") exit (present ? 1 : 0)
            if (!sources) exit 1
            if (sources != 1 || exact != 1) exit 2
        }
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
        cp -- "$mapping" "$OUT/release-mapping.txt" || return 2
    local version id check variant
    version=$(sed -n 's/^buildTools = "\([0-9.]*\)"$/\1/p' "$CHECKOUT/gradle/libs.versions.toml") &&
        [[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || return 2
    [[ -n ${ANDROID_HOME-} ]] || { printf '%s\n' 'Android SDK location is missing'; return 2; }
    check=$ANDROID_HOME/build-tools/$version/aapt2
    for variant in debug release; do
        id=$(bounded 30 "$check" dump packagename "$APKS/devicetest-$variant.apk") ||
            { printf '%s APK manifest could not be read\n' "$variant"; return 2; }
        [[ $id == "$app" ]] ||
            { printf '%s APK has an unexpected application ID\n' "$variant"; return 2; }
    done
    # A successful cmp means both builds produced the same artifact.
    local cmp_rc=0
    cmp -s -- "$APKS/devicetest-debug.apk" "$APKS/devicetest-release.apk" || cmp_rc=$?
    case $cmp_rc in
        0) printf '%s\n' 'debug and release APKs are identical'; return 2 ;;
        1) return 0 ;;
        *) printf '%s\n' 'could not compare debug and release APKs'; return 2 ;;
    esac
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

# Only a missing entry under an opened parent proves absence. A lookup error
# or an existing entry, including a dangling symlink, requires inspection.
pixel_fixture_absent() {
    bounded 5 python3 -I - "$1" <<'PY_FIXTURE_ENTRY'
import os
import sys

parent, entry = os.path.split(sys.argv[1])
try:
    directory = os.open(parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        os.lstat(entry, dir_fd=directory)
    except FileNotFoundError:
        sys.exit(0)
    finally:
        os.close(directory)
except OSError:
    pass
sys.exit(1)
PY_FIXTURE_ENTRY
}

pixel_stop_servers() {
    bounded 240 "$HERE/git-servers.sh" stop "$S" >"$OUT/servers-stop.txt" 2>"$OUT/servers-stop.err" || return 2
    # The fixture can report stale identities before the final success line.
    # Keep both stdout (including the precise scope) and stderr as evidence.
    tail -n 1 -- "$OUT/servers-stop.txt" | cmp -s -- - <(printf 'STOPPED\n') ||
        tail -n 1 -- "$OUT/servers-stop.txt" | cmp -s -- - <(printf 'STOPPED fixture\n')
}

pixel_bundle_ok() {
    local dir=$1 build step middle count path line key digest
    local -A fields=()
    local -a summary=()
    _gate_evidence_integrity "$dir" >/dev/null || return 1
    while IFS= read -r line; do
        key=${line%%=*}
        [[ $line == *=* && $key =~ ^[A-Z][A-Za-z0-9_]*$ && ! ${fields[$key]+set} ]] || return 1
        fields[$key]=${line#*=}
    done <"$dir/provenance.txt"
    for line in "RUN_ID=$RUN_ID" "SOURCE=$SOURCE" "TREE=$TREE" "SERIAL=$SERIAL" DIRTY=clean OUTCOME=PASS \
        PACKAGE=absent REVERSES=removed SERVERS=absent; do
        key=${line%%=*}
        [[ ${fields[$key]-} == "${line#*=}" ]] || return 1
    done
    for build in debug release; do
        [[ ${fields[SHA256_$build]-} =~ ^[0-9a-f]{64}$ ]] || return 1
    done
    [[ ${fields[SHA256_debug]} != "${fields[SHA256_release]}" ]] || return 1
    for path in status.txt sshd.log http.log release-mapping.txt servers-stop.txt; do
        [[ -s $dir/$path ]] || return 1
    done
    digest=$(sha256sum <"$dir/release-mapping.txt") &&
        [[ ${fields[SHA256_mapping]-} == "${digest%% *}" ]] || return 1
    for build in "${builds[@]}"; do
        [[ ${fields[INSTALLED_$build]-} == "${fields[SHA256_$build]}" ]] || return 1
        middle=reset
        if [[ $build == release ]]; then
            middle=compile
            for path in "$dir/pixel-release-dexopt-1.txt" "$dir/pixel-release-dexopt-2.txt"; do
                [[ -s $path ]] || return 1
            done
        fi
        for step in install keygen1 run1 "$middle" keygen2 run2; do
            summary+=("pixel-$build-$step PASS")
            case $step in
                keygen*) count=1 ;;
                run*) count=17 ;;
                *) continue ;;
            esac
            _gate_bundle_record "$dir/pixel-$build-$step.txt" WpisnikCheck 'done' "WPISNIK-DONE $count/$count" || return 1
        done
    done
    printf '%s\n' "${summary[@]}" | cmp -s -- - "$dir/summary.txt"
}

pixel_export() (
    local target=$1 listing stage dest
    local -a files
    # Check evidence in a private directory on the destination filesystem.
    # Only a checked PASS or a failure receipt can become visible to the owner.
    stage=$(mktemp -d -- "${target%/*}/.pixel-export.XXXXXXXX") || return 2
    trap 'find -P "$stage" -depth -delete' EXIT
    dest=$stage/evidence
    if [[ -z $S ]] || { [[ $fixture_ready == no ]] && _gate_dir "$S" && [[ ! -e $S/env && ! -L $S/env ]]; }; then
        [[ $outcome != PASS ]] && S='' export_evidence "$dest" "$OUT/provenance.txt" || return 2
    else
        _gate_dir "$S" && { [[ ! -e $S/sshd && ! -L $S/sshd ]] || _gate_dir "$S/sshd"; } &&
            listing=$(evidence_files) && [[ -n $listing ]] && mapfile -t files <<<"$listing" &&
            export_evidence "$dest" "${files[@]}" || return 2
    fi
    if [[ $outcome == PASS ]]; then pixel_bundle_ok "$dest" || return 2; fi
    mv -T --update=none-fail -- "$dest" "$target"
)

pixel_finish() {
    local rc=$1 package=absent reverses=removed servers=absent p mapping dest exported=no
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
        mapping=0
        pixel_reverse_check exact "$p" || mapping=$?
        case $mapping in
            0) dadb reverse --remove "tcp:$p" >/dev/null 2>&1 || reverses=left ;;
            1) ;;  # Already absent.
            *) reverses=left ;;
        esac
    done
    if (( ${#attempted[@]} )) && ! pixel_reverse_check absent "${attempted[@]}"; then reverses=left; fi
    if [[ -n $S ]] && ! { _gate_dir "$S" && pixel_stop_servers; }; then servers=present; fi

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
    if [[ $rc != 3 && $exported == yes && $keep_private == no ]] && ! remove_tree "$T"; then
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

pixel_main() {
    set -euo pipefail
    shopt -u nocasematch
    umask 077
    ulimit -c 0
    export LC_ALL=C
    # Use the serial-selected library transport, never the emulator transport.
    unset GATE_SCOPES WPISNIK_GIT_SERVERS_LIB
    local only='' lock_dir=$HOME/.local/state/wpisnik-gate lock_path lock_fd listing p rc=0 worst=0 build
    local fixture_ready=no keep_private=no in_sequence=no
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
    trap 'interrupted=yes; if [[ $in_sequence == yes ]]; then pixel_die interrupted; fi' HUP INT TERM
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
    pixel_reverse_check absent "${ports[@]}" || pixel_die 'fixture reverse ports not verified free'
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
        >"$T/build.log" 2>&1 || { keep_private=yes; pixel_die build; }
    pixel_interrupted
    pixel_clean_head && [[ $(pixel_git rev-parse --verify 'HEAD^{commit}') == "$SOURCE" ]] || pixel_die 'checkout changed during build'
    pixel_prepare >"$T/prepare.log" 2>&1 || { keep_private=yes; pixel_die apk-validation; }

    pixel_interrupted
    S=$T/servers
    rc=0
    (exec {lock_fd}>&-; exec timeout -k 5 180 "$HERE/git-servers.sh" start "$S" "${ports[@]}") \
        >"$T/servers-start.out" 2>"$T/servers-start.log" || rc=$?
    if (( rc != 0 )); then
        keep_private=yes
        if [[ $rc == 1 ]] && cmp -s -- "$T/servers-start.out" <(printf 'START refused-before-state\n') &&
            pixel_fixture_absent "$S"; then
            S=''
        fi
        pixel_die servers-start
    fi
    fixture_ready=yes
    pixel_interrupted
    listing=$(pixel_server_ports "${ports[@]}" 2>"$T/servers-env.log") && mapfile -t reversed_ports <<<"$listing" &&
        [[ ${#reversed_ports[@]} == 2 ]] || pixel_die servers-env
    for p in "${reversed_ports[@]}"; do
        pixel_interrupted
        attempted+=("$p")
        dadb reverse --no-rebind "tcp:$p" "tcp:$p" >/dev/null 2>&1 || pixel_die reverse
        created+=("$p")
        pixel_interrupted
    done

    for build in "${builds[@]}"; do
        rc=0
        in_sequence=yes
        pixel_interrupted
        build_sequence "$build" 2>>"$T/steps.err" || rc=$?
        in_sequence=no
        pixel_interrupted
        if (( rc > worst )); then worst=$rc; fi
        # A harness failure can mean transport or ownership is uncertain.
        # Do not attempt another install on that phone in the same run.
        if [[ $rc == 2 ]]; then break; fi
    done
    if [[ $worst == 0 ]]; then
        outcome=PASS
    elif [[ $worst == 1 ]]; then outcome='CHECK_FAILED steps'
    else outcome='HARNESS_ERROR steps'; fi
    exit "$worst"
}

if [[ ${BASH_SOURCE[0]} == "$0" || ${WPISNIK_PIXEL_LIB:-0} != 1 ]]; then
    pixel_main "$@"
fi
