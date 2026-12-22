# shellcheck shell=bash
# Collect, redact and verify gate evidence.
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

# A nonempty file that starts with the PNG signature.
_gate_png() {
    local signature
    [[ -s $1 ]] && signature=$(head -c 8 -- "$1" | od -An -tx1) &&
        [[ ${signature//[[:space:]]/} == 89504e470d0a1a0a ]]
}

_gate_edit_history() {
    local prefix=$1 phase action before after extra last='' i
    local -a phases=(seed send edit reopen conflict overwrite delete)
    local -a actions=(seed posted unchanged advance unrelated updated deleted)
    local -a sizes=(5 2 1 2 2 2 3) lines
    for i in "${!phases[@]}"; do
        phase=${phases[i]}
        mapfile -t lines <"$prefix-$phase-server.txt" || return 1
        [[ ${#lines[@]} == "${sizes[i]}" ]] || return 1
        read -r action before after extra <<<"${lines[0]}" || return 1
        [[ $action == "${actions[i]}" && -z $extra && $before =~ ^[0-9a-f]{40}$ && $after =~ ^[0-9a-f]{40}$ ]] || return 1
        [[ -z $last || $before == "$last" ]] || return 1
        if [[ $action == unchanged ]]; then
            [[ $before == "$after" ]] || return 1
        else
            [[ $before != "$after" ]] || return 1
        fi
        last=$after
    done
}

# Cross-check the receipt against the granted scenario, including the cold read,
# a single new publication on the changed tip and the post-install time limit.
_gate_access_history() {
    local prefix=$1 sdk=$2 answer='no permission needed'
    if (( sdk >= 37 )); then answer='denied then allowed'; fi
    grep -Fq "WPISNIK-CHECK 2 PASS local-access: $answer" "$prefix-enrol.txt" &&
        LC_ALL=C awk '
            function oid(x) { return length(x) == 40 && x ~ /^[a-f0-9]+$/ }
            NR == 1 && NF == 2 && $1 == "seconds" && $2 ~ /^[1-9][0-9]*$/ && $2 <= 600 { ok++ }
            NR == 2 && NF == 3 && $1 == "advance" && oid($2) && oid($3) && $2 != $3 { ok++; initial=$2; parent=$3 }
            NR == 3 && NF == 3 && $1 == "publish" && $2 == parent && oid($3) && $3 != parent && $3 != initial { ok++ }
            NR == 4 && NF == 3 && $1 == "100644" && oid($2) && $3 == "src/content/post/ferry-at-dawn.md" { ok++ }
            END { exit !(NR == 4 && ok == 4) }
        ' "$prefix-send-server.txt"
}

_gate_publishing_history() {
    local prefix=$1 run=$2 phase nonce file
    for phase in untrusted missing uploaded paused finished; do
        nonce=$run-scenario-$phase
        file=$prefix-$phase
        scan_log "$file.txt" "scenario-$phase" "$nonce" >/dev/null &&
            grep -Fxq 'OK (1 test)' "$file.instrument.txt" &&
            grep -Fxq 'INSTRUMENTATION_CODE: -1' "$file.instrument.txt" || return 1
        case $phase in
            missing|uploaded)
                grep -Eq "WpisnikFixture: Photo TLS pid=[0-9]+ nonce=$nonce$" "$file.txt" || return 1 ;;
            *) if grep -Fq 'WpisnikFixture: Photo TLS' "$file.txt"; then return 1; fi ;;
        esac
    done
    python3 -IB "$HERE/publishing.py" verify "$prefix"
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
        phase_count=''
        case $step in
            release-*) required+=(release-mapping.txt) ;;
            scenario-install)
                if [[ ${count[BYTES_app]:-0} != 1 || ! ${field[BYTES_app]-} =~ ^[1-9][0-9]*$ ]]; then
                    _gate_bundle_bad 5 'BYTES_app must be a single positive byte count'
                    return
                fi ;;
            scenario-identity) phase_count=1 ;;
            scenario-enrol) phase_count=3 ;;
            scenario-repair)
                phase_count=3
                if ! printf 'verified %s\n' "${field[INSTALLED_app]-}" | cmp -s - "$dir/$img-scenario-audit.txt" ||
                    ! _gate_access_history "$dir/$img-scenario" "$sdk" 2>/dev/null; then
                    _gate_bundle_bad 5 'incomplete site access evidence'
                    return
                fi ;;
            scenario-key) phase_count=4 ;;
            scenario-read) phase_count=6 ;;
            scenario-offline) phase_count=2 ;;
            scenario-send) phase_count=4 ;;
            scenario-queued) phase_count=3 ;;
            scenario-delivered) phase_count=2 ;;
            scenario-photos) phase_count=4 ;;
            scenario-untrusted|scenario-uploaded|scenario-paused) phase_count=2 ;;
            scenario-missing) phase_count=1 ;;
            scenario-finished)
                phase_count=1
                required+=("$img-scenario-"{base,untrusted,missing,uploaded,paused,finished}-server.txt)
                if ! _gate_publishing_history "$dir/$img-scenario" "$run" >/dev/null; then
                    _gate_bundle_bad 5 'incomplete upload or broken repository history'
                    return
                fi ;;
            scenario-edit)
                phase_count=2
                if ! _gate_edit_history "$dir/$img-scenario" 2>/dev/null; then
                    _gate_bundle_bad 5 'incomplete edit history or broken chain of server commits'
                    return
                fi ;;
            scenario-reopen|scenario-conflict|scenario-overwrite|scenario-delete)
                phase_count=2
                required+=("$img-$step-server.txt") ;;
            scenario-keyboard) phase_count=8 ;;
            scenario-withdraw) phase_count=3 ;;
            scenario-arrived|scenario-schedule|scenario-resume|scenario-immediate|scenario-together)
                phase_count=2 ;;
            scenario-natural)
                phase_count=2
                required+=("$img-scenario-"{arm,withdraw,immediate,due,awake,natural}-server.txt "$img-scenario-"{wake,processes,wake-log}.txt)
                if ! python3 -IB "$HERE/check-delivery.py" "$dir/$img-scenario" >/dev/null; then
                    _gate_bundle_bad 5 'incomplete scheduled delivery history or process evidence'
                    return
                fi ;;
            scenario-restart) phase_count=1 ;;
            scenario-published)
                phase_count=2
                required+=("$img-scenario-photos-server.txt") ;;
            scenario-frame)
                for n in 1 2 3 4 5 6; do
                    file=$img-scenario-frame-$n.png
                    if ! _gate_png "$dir/$file" 2>/dev/null; then
                        _gate_bundle_bad 5 "$file is missing, empty or not a PNG file"
                        return
                    fi
                done ;;
        esac
        if [[ -n $phase_count ]]; then
            required+=("$img-$step.full.txt" "$img-$step.instrument.txt")
        elif [[ $step =~ ^(.+)-(keygen|run)[0-9]+$ ]]; then
            required+=(status.txt)
            phase_count=17
            if [[ ${BASH_REMATCH[2]} == keygen ]]; then phase_count=1; fi
        elif [[ $step == *-protected ]]; then
            build=${step%-protected}
            file=$img-$build-probe.txt
            if ! _gate_bundle_record "$dir/$file" WpisnikProbe probe '' 2>/dev/null; then
                _gate_bundle_bad 5 "$file is missing or lacks a probe denial record"
                return
            fi
        fi
        if [[ -n $phase_count ]]; then
            file=$img-$step.txt
            if ! _gate_bundle_record "$dir/$file" WpisnikCheck 'done' "WPISNIK-DONE $phase_count/$phase_count" 2>/dev/null; then
                _gate_bundle_bad 5 "$file is missing or lacks exactly one expected DONE record"
                return
            fi
        fi
    done
    for file in "${required[@]}"; do
        if [[ ! -s $dir/$file ]]; then _gate_bundle_bad 5 "$file is missing or empty"; return; fi
    done
    printf 'BUNDLE OK %s\n' "$run"
)
