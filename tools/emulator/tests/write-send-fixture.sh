# shellcheck shell=bash
if ! declare -F gate_selftest_ready >/dev/null || ! gate_selftest_ready; then
    printf '%s\n' 'Use run-device-gate-selftest.sh to run the gate tests.' >&2
    if (return 0 2>/dev/null); then return 2; fi
    exit 2
fi

# The fake instrumentation of the write-send scenario, shared by groups 32 and
# 33: the phases in their order, each phase's log and its two result lines.
write_send_phases='key read send queued delivered'

# write_send_log <phase> <nonce> [extra-key]: one phase's synthetic log.
write_send_log() {
    local phase=$1 phase_nonce=$2 variant=${3:-good} i
    local -a phase_names
    case $phase in
        key) phase_names=(add-site-shown key-card trust-dialog key-not-known) ;;
        read) phase_names=(no-second-dialog folders preview home-list search home-after-restart) ;;
        send) phase_names=(composer-open author-asked queued-with-undo sent-row) ;;
        queued) phase_names=(composer-offline waiting-snackbar waiting-chip) ;;
        delivered) phase_names=(sent-after-reconnect both-rows) ;;
        photos) phase_names=(cold-photo share-group photo-description queued-photos) ;;
        restart) phase_names=(offline-restart) ;;
        published) phase_names=(sent-photos other-draft) ;;
        edit) phase_names=(opened-original saved-edit) ;;
        reopen) phase_names=(restored-edit queued-update) ;;
        conflict) phase_names=(conflict-held conflict-choices) ;;
        overwrite) phase_names=(confirm-overwrite site-updated) ;;
        delete) phase_names=(confirm-delete site-deleted) ;;
        untrusted) phase_names=(tracked-photo reject-ca) ;;
        missing) phase_names=(service-missing) ;;
        uploaded) phase_names=(restore-photo send-pointer) ;;
        paused) phase_names=(connect-writing site-refusal) ;;
        finished) phase_names=(resume-site) ;;
    esac
    record 'process starting' AndroidRuntime 4300
    start "scenario-$phase" 4242 "$phase_nonce"
    if [[ $phase == key || $variant == extra-key ]]; then record "$key_record"; fi
    for i in "${!phase_names[@]}"; do record "WPISNIK-CHECK $((i + 1)) PASS ${phase_names[i]}: synthetic"; done
    record "WPISNIK-DONE ${#phase_names[@]}/${#phase_names[@]}"
}

# The fake device answers each instrumented phase with its log, stamped after
# the clock call that precedes it (one tick of 10 s each), and a passing result.
write_send_phase_files() {
    local phase n=0
    touch "$dev/scenario-fixture"
    printf '%s\n' "$write_send_phases" >"$dev/scenario-phases"
    for phase in $write_send_phases; do
        n=$((n + 1))
        write_send_log "$phase" synthetic-nonce | sed "s/^12-03 14:15:16/01-01 00:20:$((n - 1))1/" >"$dev/$phase.log"
        printf '%s\n' 'OK (1 test)' 'INSTRUMENTATION_CODE: -1' >"$dev/$phase.instrument"
    done
}
