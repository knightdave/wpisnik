# shellcheck shell=bash
if ! declare -F gate_selftest_ready >/dev/null || ! gate_selftest_ready; then
    printf '%s\n' 'Use run-device-gate-selftest.sh to run the gate tests.' >&2
    if (return 0 2>/dev/null); then return 2; fi
    exit 2
fi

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
    printf 'synthetic log\n' >"$OUT/gradle.log"
    S='' expect_result build-log-before-fixture 0 '' export_evidence "$OUT/build" "$OUT/provenance.txt" "$OUT/gradle.log"
    cmp -s -- "$OUT/gradle.log" "$OUT/build/gradle.log" || fail_case build-log-content
    S='' expect_result build-log-and-more 2 'HARNESS_ERROR export' \
        export_evidence "$OUT/extra" "$OUT/provenance.txt" "$OUT/gradle.log" "$OUT/status.txt"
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
        source "$1"; shift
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
