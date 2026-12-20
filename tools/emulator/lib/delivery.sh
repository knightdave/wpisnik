# shellcheck shell=bash
# The scheduled-writing scenario uses only the disposable site and this run's emulator.
delivery_steps() {
    # shellcheck disable=SC2034 # Read by _scenario_steps.
    local delivery_fixture=yes
    _posting_steps install compile key read send keyboard withdraw schedule resume immediate together natural arrived
}

_delivery_time() {
    local value
    value=$(sed -nE "s/^.*WPISNIK-CHECK [12] PASS [a-z-]+: $2=([1-9][0-9]{9})$/\\1/p" "$OUT/$IMAGE-scenario-$1.txt") &&
        [[ $value =~ ^[1-9][0-9]{9}$ ]] || return 2
    printf '%s\n' "$value"
}

_delivery_server() {
    local step=$1 proof rc=0
    shift
    proof=$(python3 -IB "$HERE/delivery-fixture.py" "$step" "$SRV/site.git" "$scenario_pin" "$@") || rc=$?
    case $rc in
        0) printf '%s\n' "$proof" >"$OUT/$IMAGE-scenario-$step-server.txt" ||
               { _gate_harness evidence; return; } ;;
        1) _gate_check_failed "$proof"; return ;;
        *) _gate_harness delivery-fixture; return ;;
    esac
}

_delivery_offline() {
    : >"$scenario_dir/airplane" &&
        dadb shell 'cmd connectivity airplane-mode enable' >/dev/null && _write_send_network none ||
        { _gate_harness offline; return; }
}

_delivery_online() {
    dadb shell 'cmd connectivity airplane-mode disable' >/dev/null && _write_send_network online &&
        rm -f -- "$scenario_dir/airplane" || { _gate_harness online; return; }
}

# The observation loop never opens the app or sends it a broadcast. Keep both
# clocks, the process ID and the remote tip together for independent inspection.
_delivery_observe() {
    local due=$1 app=pl.rycerz.wpisnik trace=$OUT/$IMAGE-scenario-wake.txt
    # Android can batch the job for several minutes after its minimum delay.
    # Bound the whole observation separately in case either clock moves back.
    local old pid tip start device host limit=$((SECONDS + 1800)) gone=no
    local stop_by=$((SECONDS + 60))
    local snapshot=0
    local -a times=(0 "$((due + 30))" "$((due + 240))" "$((due + 300))" "$((due + 720))")
    start=$(_gate_server_tip) && old=$(dadb shell 'pidof %s' "$app") &&
        [[ $old =~ ^[1-9][0-9]*$ ]] || { _gate_harness wake-start; return; }
    printf '%s %s %s %s\n' "$due" "$(date +%s)" "$old" "$start" >"$trace" ||
        { _gate_harness evidence; return; }
    (( due - $(date +%s) >= 720 )) || { _gate_harness wake-lead; return; }
    # am kill stops a cached process. A force-stop would cancel its jobs.
    dadb shell 'am kill %s' "$app" >/dev/null || { _gate_harness wake-kill; return; }
    while (( SECONDS < limit )); do
        device=$(dadb shell 'date +%%s') && [[ $device =~ ^[1-9][0-9]{9}$ ]] &&
            pid=$(dadb shell 'pidof %s || echo absent' "$app") && [[ $pid =~ ^(absent|[1-9][0-9]*)$ ]] &&
            tip=$(_gate_server_tip) && host=$(date +%s) || { _gate_harness wake-sample; return; }
        printf '%s %s %s %s\n' "$host" "$device" "$pid" "$tip" >>"$trace" ||
            { _gate_harness evidence; return; }
        (( device - host <= 5 && host - device <= 5 )) || { _gate_harness clock-skew; return; }
        (( host <= due + 900 )) || break
        if [[ $tip != "$start" ]]; then
            (( host >= due && device >= due )) || { _gate_check_failed early; return; }
            [[ $gone == yes && $pid != absent && $pid != "$old" ]] ||
                { _gate_check_failed wake-process; return; }
            return 0
        fi
        if [[ $pid == absent && $device -lt $due ]]; then
            gone=yes
        elif [[ $gone == no && $pid == "$old" ]]; then
            (( SECONDS < stop_by )) || { _gate_harness wake-cached; return; }
            dadb shell 'am kill %s' "$app" >/dev/null || { _gate_harness wake-kill; return; }
        elif [[ $pid != absent && ( $pid == "$old" || $device -lt $due ) ]]; then
            _gate_check_failed wake-process
            return
        fi
        # Record what Android is waiting for after process death and during a late delivery.
        # Reading the scheduler does not start the app or force a job to run.
        if [[ $gone == yes ]] && (( snapshot < ${#times[@]} && host >= times[snapshot] )); then
            {
                printf 'Observed at %s, due %s\n' "$host" "$due" &&
                    dadb shell 'dumpsys jobscheduler %s' "$app" &&
                    dadb shell 'dumpsys alarm' | awk 'index($0, "*job.delay*") { left=5 } left>0 { print; --left }'
            } >>"$OUT/$IMAGE-scenario-jobs.txt" || { _gate_harness wake-jobs; return; }
            snapshot=$((snapshot + 1))
        fi
        sleep 4
    done
    _gate_check_failed wake-timeout
}

_delivery_phase() {
    local phase=$1 result rc=0 later earlier wake now
    [[ $scenario_send == passed ]] || { _gate_harness server-start; return; }
    case $phase in
        keyboard)
            dadb shell 'settings put secure show_ime_with_hard_keyboard 1' >/dev/null ||
                { _gate_harness keyboard; return; } ;;
        withdraw)
            _delivery_server arm || return
            dadb shell 'settings put system time_12_24 24 && svc power stayon true' >/dev/null ||
                { _gate_harness clock-format; return; } ;;
        schedule) _delivery_offline || return ;;
        resume) _write_send_network none || { _gate_harness offline; return; } ;;
        immediate|together|natural|arrived)
            later=$(_delivery_time schedule later) && earlier=$(_delivery_time schedule earlier) &&
                now=$(date +%s) && (( later - earlier == 60 && later - now <= 420 )) ||
                { _gate_harness schedule-times; return; }
            if [[ $phase == together ]]; then
                _write_send_network none || { _gate_harness offline; return; }
                if (( now < later + 3 )); then sleep "$((later + 3 - now))"; fi
            fi
            if [[ $phase == immediate || $phase == together ]]; then _delivery_online || return; fi ;;
        *) _gate_harness step; return ;;
    esac
    result=$(setup_read_phase "$phase" DeliveryScenario) || rc=$?
    if (( rc == 0 )); then
        case $phase in
            withdraw)
                local withdrawn
                withdrawn=$(_gate_server_tip) || { _gate_harness withdrawal-tip; return; }
                [[ $withdrawn == "$scenario_pin" ]] || { _gate_check_failed withdrawal-published; return; }
                printf '%s\n' "$withdrawn" >"$OUT/$IMAGE-scenario-withdraw-server.txt" ||
                    { _gate_harness evidence; return; } ;;
            schedule|resume) _write_send_network none || { _gate_harness offline; return; } ;;
            immediate)
                _delivery_server immediate "$later" "$earlier" || return
                _delivery_offline || return ;;
            together) _delivery_server due "$later" "$earlier" || return ;;
            natural)
                wake=$(_delivery_time natural wake) || { _gate_harness wake-time; return; }
                _delivery_observe "$wake" || rc=$?
                if (( rc == 0 )); then sleep 10; fi
                dadb logcat -b events -d -v epoch -s am_proc_start:I >"$OUT/$IMAGE-scenario-processes.txt" &&
                    dadb logcat -b main -b system -b crash -d -v epoch >"$OUT/$IMAGE-scenario-wake-log.txt" ||
                    { _gate_harness wake-events; return; }
                if (( rc != 0 )); then return "$rc"; fi
                _delivery_server natural "$later" "$earlier" "$wake" || return
                mv "$OUT/$IMAGE-scenario-natural-server.txt" "$OUT/$IMAGE-scenario-awake-server.txt" ||
                    { _gate_harness evidence; return; } ;;
            arrived)
                wake=$(_delivery_time natural wake) || { _gate_harness wake-time; return; }
                _scenario_unreverse || return
                _delivery_server natural "$later" "$earlier" "$wake" || return
                cmp -s "$OUT/$IMAGE-scenario-"{awake,natural}-server.txt ||
                    { _gate_check_failed wake-duplicate; return; }
                compile_speed scenario 2 pl.rycerz.wpisnik || return ;;
        esac
    fi
    printf '%s\n' "$result" || return 2
    return "$rc"
}
