#!/usr/bin/env bash
set -euo pipefail
source "$GATE_TEST_ROOT/fake-lib.sh"
write_fake_helpers git-servers "$@"
case ${1-} in
    start)
        [[ $# == 4 && $3 =~ ^187[0-3][0-9]$ && $4 =~ ^187[0-3][0-9]$ && $3 != "$4" ]] || exit 1
        if [[ ${GATE_FAULT-} == pixel-start-refused ]]; then
            printf '%s\n' 'START refused-before-state'
            exit 1
        fi
        write_fixture_env "$2" "$3" "$4"
        mkdir -p "$2/sshd"
        printf 'synthetic sshd log\n' >"$2/sshd/sshd.log"
        printf 'synthetic http log\n' >"$2/http.log"
        if [[ -n ${GATE_TEST_PIXEL-} ]]; then
            if [[ ${GATE_FAULT-} == pixel-term-ports ]]; then
                cat >>"$2/env" <<'ENV_SIGNAL'
if [[ ! -e $GATE_TEST_ROOT/ports-read ]]; then
    touch "$GATE_TEST_ROOT/ports-read" && kill -TERM "$GATE_TEST_PIXEL_DRIVER" || return 1
fi
ENV_SIGNAL
            fi
            if [[ ${GATE_FAULT-} == pixel-partial-state ]]; then
                rm -f -- "$2/env"
                exit 1
            fi
            if [[ ${GATE_FAULT-} == pixel-lost-state ]]; then
                mv -- "$2" "$2.moved"
                exit 1
            fi
            {
                printf '%s\n' 'synthetic password !' 'c3ludGhldGljCg=='
                printf '%s' 'synthetic password !' | base64
            } >>"$2/http.log"
        fi
        if [[ -n ${GATE_TEST_REMOTE-} ]]; then
            : >"$2/.wpisnik-servers"
            printf '%s\n' "$3" >"$2/ssh-port"
            {
                printf '%s\n' 'synthetic password !' 'c3ludGhldGljCg=='
                printf '%s' 'synthetic password !' | base64
            } >>"$2/http.log"
            # A complete filename must be passed as one argument; a newline
            # filename cannot be represented by evidence_files at all.
            printf 'synthetic evidence\n' >"$2/../out/newest-debug-extra line.txt"
            case ${GATE_FAULT-} in
                servers) : >"$2/left-sshd" ;;
                ports) printf 'LISTEN 0 1 127.0.0.1:%s 0.0.0.0:*\n' "$3" >"$GATE_TEST_ROOT/ss.after" ;;
                newline) touch -- "$2/../out/"$'newest-debug-bad\nname.txt' ;;
                linked-log)
                    mv -- "$2/sshd" "$GATE_TEST_ROOT/foreign-log"
                    ln -s -- "$GATE_TEST_ROOT/foreign-log" "$2/sshd" ;;
                partial) rm -f -- "$2/env"; exit 1 ;;
                good)
                    python3 "$GATE_TEST_ROOT/worker.py" service &
                    for ((j=0; j<100; j++)); do
                        [[ ! -s $GATE_TEST_ROOT/service.worker ]] || break
                        sleep .01
                    done
                    [[ -s $GATE_TEST_ROOT/service.worker ]] ;;
                interrupted-fixture)
                    python3 "$GATE_TEST_ROOT/worker.py" fixture &
                    python3 "$GATE_TEST_ROOT/worker.py" service &
                    while :; do sleep .1; done ;;
            esac
        fi
        ;;
    authorize) [[ ! -e $GATE_TEST_ROOT/device/refuse-authorization ]] || exit 1 ;;
    reset) [[ ! -e $GATE_TEST_ROOT/device/refuse-reset ]] || exit 1 ;;
    stop)
        if [[ ${GATE_FAULT-} == stalled-stop ]]; then
            : >"$GATE_TEST_ROOT/teardown.ready"
            while :; do sleep .1; done
        fi
        if [[ ${GATE_FAULT-} == late-interrupt ]]; then
            touch "$GATE_TEST_ROOT/teardown.ready"
            for ((i=0; i<300; i++)); do
                [[ ! -e $GATE_TEST_ROOT/teardown.ready ]] && break
                sleep .1
            done
            [[ ! -e $GATE_TEST_ROOT/teardown.ready ]] || exit 1
        fi
        if [[ -f $2/left-sshd ]]; then printf 'LEFT sshd\n'; exit 1; fi
        case ${GATE_FAULT-} in
            good)
                python3 "$GATE_TEST_ROOT/worker.py" stop-service
                printf 'fixture teardown diagnostic\n' >&2
                printf 'STOPPED fixture\n'
                ;;
            bad-stop-record) printf 'STOPPED\n\n' ;;
            pixel-scope)
                printf 'fixture teardown diagnostic\n' >&2
                printf 'STOPPED fixture\n' ;;
            pixel-wrong-steps) sed -i '1s/debug-install/debug-reset/' "$2/../out/summary.txt"; printf 'STOPPED fixture\n' ;;
            pixel-missing-digest) printf 'INSTALLED_debug=-\n' >>"$2/../out/.measured"; printf 'STOPPED fixture\n' ;;
            pixel-missing-log) rm -f -- "$2/http.log"; printf 'STOPPED fixture\n' ;;
            pixel-servers-left) printf 'LEFT sshd\n' ;; # Even with a zero exit, not a proof.
            interrupted-fixture)
                python3 "$GATE_TEST_ROOT/worker.py" stop-service
                printf 'STOPPED\n' ;;
            *) printf 'STOPPED\n' ;;
        esac
        ;;
    *) exit 99 ;;
esac
