#!/usr/bin/env bash
# Read a PID-filtered logcat -v threadtime dump. No device or host calls.

scan_run_names() {
    printf '%s\n' 'key-after-restart ssh-check ssh-sync ssh-hostkey-mismatch http-sync http-wrong-password http-no-filter front-matter image-by-id ssh-publish push-rejected-recovered second-fetch http-publish stale home-isolated passphrase-import no-non-sdk-api'
}

scan_scenario_names() {
    case $1 in
        scenario-identity) printf '%s\n' 'fixture-identity' ;;
        scenario-enrol) printf '%s\n' 'import-file local-access import-connect' ;;
        scenario-repair) printf '%s\n' 'repair-site decline-download approve-download' ;;
        scenario-key) printf '%s\n' 'add-site-shown key-card trust-dialog key-not-known' ;;
        scenario-read) printf '%s\n' 'no-second-dialog folders preview home-list search home-after-restart' ;;
        scenario-offline) printf '%s\n' 'home-offline search-offline' ;;
        scenario-send) printf '%s\n' 'composer-open author-asked queued-with-undo sent-row' ;;
        scenario-queued) printf '%s\n' 'composer-offline waiting-snackbar waiting-chip' ;;
        scenario-delivered) printf '%s\n' 'sent-after-reconnect both-rows' ;;
        scenario-photos) printf '%s\n' 'cold-photo share-group photo-description queued-photos' ;;
        scenario-restart) printf '%s\n' 'offline-restart' ;;
        scenario-published) printf '%s\n' 'sent-photos other-draft' ;;
        scenario-edit) printf '%s\n' 'opened-original saved-edit' ;;
        scenario-reopen) printf '%s\n' 'restored-edit queued-update' ;;
        scenario-conflict) printf '%s\n' 'conflict-held conflict-choices' ;;
        scenario-overwrite) printf '%s\n' 'confirm-overwrite site-updated' ;;
        scenario-delete) printf '%s\n' 'confirm-delete site-deleted' ;;
        scenario-withdraw) printf '%s\n' 'undo-time edit-time still-drafts' ;;
        scenario-schedule) printf '%s\n' 'later-first earlier-second' ;;
        scenario-resume) printf '%s\n' 'timed-restart send-now' ;;
        scenario-immediate) printf '%s\n' 'now-sent times-still-queued' ;;
        scenario-together) printf '%s\n' 'both-sent immediate-kept' ;;
        scenario-natural) printf '%s\n' 'timed-wake app-background' ;;
        scenario-arrived) printf '%s\n' 'wake-sent wake-single' ;;
        scenario-untrusted) printf '%s\n' 'tracked-photo reject-ca' ;;
        scenario-missing) printf '%s\n' 'service-missing' ;;
        scenario-uploaded) printf '%s\n' 'restore-photo send-pointer' ;;
        scenario-paused) printf '%s\n' 'connect-writing site-refusal' ;;
        scenario-finished) printf '%s\n' 'resume-site' ;;
        scenario-keyboard) printf '%s\n' 'software-keys style-word correct-word delete-mark move-cursor edit-link arrow-keys wide-keyboard' ;;
        *) return 2 ;;
    esac
}

outcome_exit() {
    case ${1-} in
        PASS) return 0 ;;
        'CHECK_FAILED '*) return 1 ;;
        *) return 2 ;;
    esac
}

# Both entry points share one reader and the same record grammar. Redirect the
# file onto stdin so even a path that looks like an awk option or assignment is data.
_scan_threadtime() {
    local log=$1 mode=$2 phase=${3-} nonce=${4-} names=${5-} input_error=''
    if [[ ! -f $log ]]; then
        input_error=no-log
    elif [[ ! -r $log ]]; then
        input_error='read'
    fi
    if [[ -n $input_error ]]; then
        [[ $mode == scan ]] || return 1
        printf 'HARNESS_ERROR %s\n' "$input_error"
        return
    fi
    LC_ALL=C WPISNIK_SCAN_NONCE=$nonce awk -v mode="$mode" -v phase="$phase" -v names="$names" '
        function parse_record(line,   fields, body, sep, i) {
            if (!match(line, /^[0-9]{2}-[0-9]{2} [0-9:.]+ +[0-9]+ +[0-9]+ [VDIWEF] /)) return
            split(substr(line, 1, RLENGTH), fields, / +/)
            body = substr(line, RLENGTH + 1)
            sep = index(body, ": ")
            if (!sep) return
            i = ++records
            pid[i] = fields[3]
            tag[i] = substr(body, 1, sep - 1)
            sub(/ +$/, "", tag[i])
            msg[i] = substr(body, sep + 2)
            if (msg[i] ~ /^WPISNIK-START/) starts++
            if (tag[i] != "WpisnikCheck") return
            if (!first_check_record) first_check_record = i
            if (msg[i] ~ /^WPISNIK-/) {
                last_marker = i
                parse_marker(i)
            }
        }

        function parse_marker(i,   text, fields, counts) {
            text = msg[i]
            if (text ~ /^WPISNIK-PUBKEY([[:space:]]|$)/) key_records++
            if (text ~ /^WPISNIK-START/) kind[i] = "start"
            else if (text ~ /^WPISNIK-CHECK [0-9]+ (PASS|FAIL) [a-z0-9-]+: /) {
                split(text, fields, " ")
                kind[i] = fields[3]
                number[i] = fields[2]
                check_name[i] = substr(fields[4], 1, length(fields[4]) - 1)
                if (kind[i] == "PASS") passes++
            } else if (text ~ /^WPISNIK-TRACE [0-9]+ /) kind[i] = "trace"
            else if (text ~ /^WPISNIK-PUBKEY ssh-ed25519 [A-Za-z0-9+\/]+={0,2}( [^[:space:]]+)?$/) {
                split(text, fields, " ")
                keys++
                public_key = fields[2] " " fields[3]
                kind[i] = "pubkey"
            } else if (is_nonsdk(text)) kind[i] = "nonsdk"
            else if (text ~ /^WPISNIK-DONE [0-9]+\/[0-9]+$/) {
                split(substr(text, length("WPISNIK-DONE ") + 1), counts, "/")
                done_records++
                done_index = i
                done_passes = counts[1] + 0
                done_total = counts[2] + 0
                kind[i] = "done"
            } else kind[i] = "malformed"
        }

        function is_nonsdk(text) {
            return text ~ /^WPISNIK-NONSDK( |$)/
        }

        function rule_log() {
            return records ? "" : "HARNESS_ERROR no-log"
        }

        function rule_identity(   i, phase_pid, expected_start) {
            phase_pid = pid[first_check_record]
            expected_start = "WPISNIK-START " phase " pid=" phase_pid " nonce=" ENVIRON["WPISNIK_SCAN_NONCE"]
            if (starts != 1 || !first_check_record || msg[first_check_record] != expected_start)
                return "HARNESS_ERROR start"
            # Compare the PID columns as strings, not awk strnums.
            for (i = 1; i <= records; i++)
                if ((phase !~ /^scenario-/ || tag[i] == "WpisnikCheck") && "p" pid[i] != "p" phase_pid)
                    return "HARNESS_ERROR foreign-pid " pid[i]
            return ""
        }

        function rule_failure(   i, linkage, hidden, nonsdk, failed_check) {
            for (i = 1; i <= records; i++) {
                if (msg[i] ~ /FATAL EXCEPTION/) return "CHECK_FAILED crash"
                if (!linkage && msg[i] ~ /NoClassDefFoundError|NoSuchMethodError|NoSuchFieldError|VerifyError/)
                    linkage = "CHECK_FAILED linkage " msg[i]
                if (!hidden && msg[i] ~ /Accessing hidden|hiddenapi:|hidden API/)
                    hidden = "CHECK_FAILED hidden-api " msg[i]
                if (!nonsdk && is_nonsdk(msg[i]))
                    nonsdk = "CHECK_FAILED nonsdk " msg[i]
                if (!failed_check && kind[i] == "FAIL")
                    failed_check = "CHECK_FAILED check " number[i] " " check_name[i]
            }
            if (linkage) return linkage
            if (hidden) return hidden
            if (nonsdk) return nonsdk
            return failed_check
        }

        function rule_malformed(   i) {
            for (i = 1; i <= records; i++)
                if (kind[i] == "malformed") return "HARNESS_ERROR malformed " msg[i]
            return ""
        }

        function rule_checks(   i, n, seen, ordered) {
            # FAIL has already been handled. Each remaining CHECK must be a
            # named PASS at a distinct number in the expected range.
            for (i = 1; i <= records; i++) {
                if (kind[i] != "PASS") continue
                n = number[i] + 0
                if (n < 1 || n > total) return "HARNESS_ERROR checks out-of-range " number[i]
                if (seen[n]++) return "HARNESS_ERROR checks duplicate " n
                if (check_name[i] != expected[n])
                    return "HARNESS_ERROR checks name " n " " check_name[i] " expected " expected[n]
                if (phase ~ /^scenario-/ && n != ++ordered)
                    return "HARNESS_ERROR checks order " n " expected " ordered
            }
            for (n = 1; n <= total; n++)
                if (!seen[n]) return "HARNESS_ERROR checks missing " n
            return ""
        }

        function rule_completion() {
            if (done_records != 1) return "HARNESS_ERROR done count " (done_records + 0)
            if (done_index != last_marker) return "HARNESS_ERROR done not-last"
            if (done_total != total || done_passes != passes)
                return "HARNESS_ERROR done counts " done_passes "/" done_total " expected " passes "/" total
            return rule_pubkey()
        }

        function rule_pubkey(   expected_keys) {
            # Of the scenario phases, only the key phase records a public key.
            expected_keys = (phase ~ /^scenario-/ && phase != "scenario-key" && phase != "scenario-identity") ? 0 : 1
            if (phase ~ /^scenario-/ && key_records != expected_keys) return "HARNESS_ERROR pubkey"
            return keys == expected_keys ? "" : "HARNESS_ERROR pubkey"
        }

        function outcome(   error) {
            if ((error = rule_log()) != "") return error
            if ((error = rule_identity()) != "") return error
            if ((error = rule_failure()) != "") return error
            if ((error = rule_malformed()) != "") return error
            if ((error = rule_checks()) != "") return error
            if ((error = rule_completion()) != "") return error
            return "PASS"
        }

        { parse_record($0) }
        END {
            if (mode == "pubkey") {
                if (key_records != 1 || keys != 1) exit 1
                print public_key
            } else {
                total = split(names, expected, " ")
                print outcome()
            }
        }
    ' <"$log"
}

pubkey_from_log() {
    local key
    [[ $# == 1 ]] || return 1
    key=$(_scan_threadtime "$1" pubkey) || return 1
    printf '%s\n' "$key"
}

scan_log() {
    local names='' result
    if [[ $# == 3 ]]; then
        case $2 in
            keygen) names=keygen ;;
            run) names=$(scan_run_names) ;;
            scenario-*) names=$(scan_scenario_names "$2") || names='' ;;
        esac
    fi
    if [[ -z $names ]]; then
        result='HARNESS_ERROR usage'
    else
        result=$(_scan_threadtime "$1" scan "$2" "$3" "$names") || result='HARNESS_ERROR parser'
    fi
    printf '%s\n' "$result" || return 2
    outcome_exit "$result"
}

# A top-level return is legal when sourced, regardless of the caller's $0.
# Probe in a subshell so the caller keeps control.
if ! (return 0 2>/dev/null); then
    set -euo pipefail
elif [[ ${WPISNIK_SCAN_LIB:-0} == 1 ]]; then
    return 0
fi
scan_log "$@"
