#!/usr/bin/env bash
set -euo pipefail
source "$GATE_TEST_ROOT/fake-lib.sh"
write_fake_helpers git-servers "$@"

# A phase-driven synthetic site.git. A test that writes device/site-variant gets
# one at start; the fake device's write and send phases then add the commits.
ferry_path=src/content/post/ferry-at-dawn.md rain_path=src/content/post/rain-on-the-pier.md
ferry_body='Ferry at dawn. The harbour was quiet.' rain_body='Rain on the pier. Nobody fished.'

site_variant() {
    local variant=good
    if [[ -f $GATE_TEST_ROOT/device/site-variant ]]; then variant=$(<"$GATE_TEST_ROOT/device/site-variant"); fi
    printf '%s\n' "$variant"
}

site_git() {
    local s=$1
    shift
    env -i PATH="$PATH" HOME="$s/site-home" LC_ALL=C GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null \
        GIT_TERMINAL_PROMPT=0 GIT_NO_REPLACE_OBJECTS=1 GIT_INDEX_FILE="$s/site.index" \
        GIT_AUTHOR_NAME='Ola Example' GIT_AUTHOR_EMAIL=ola@example.org GIT_AUTHOR_DATE='2026-12-07T08:00:00Z' \
        GIT_COMMITTER_NAME='Ola Example' GIT_COMMITTER_EMAIL=ola@example.org GIT_COMMITTER_DATE='2026-12-07T08:00:00Z' \
        git --git-dir="$s/srv/site.git" "$@"
}

# The app's rendering: front matter, one blank line, the body without a final newline.
site_post() {
    printf -- '---\ntitle: "%s"\ndescription: "%s"\npublishDate: 2026-12-07T08:00:00Z\n---\n\n%s' "$1" "$2" "$2"
}

# site_commit <state> <subject> [<path> <content>]...: one commit on top of main.
site_mode=100644
site_commit() {
    local s=$1 subject=$2 parent blob tree commit
    local -a parents=()
    shift 2
    rm -f -- "$s/site.index"
    if parent=$(site_git "$s" rev-parse --verify -q 'refs/heads/main^{commit}'); then
        site_git "$s" read-tree "$parent"
        parents=(-p "$parent")
    fi
    while (( $# )); do
        blob=$(printf '%s' "$2" | site_git "$s" hash-object -w --stdin)
        site_git "$s" update-index --add --cacheinfo "$site_mode,$blob,$1"
        shift 2
    done
    tree=$(site_git "$s" write-tree)
    commit=$(site_git "$s" commit-tree "$tree" "${parents[@]}" -m "$subject")
    site_git "$s" update-ref refs/heads/main "$commit"
    rm -f -- "$s/site.index"
}

site_create() {
    local s=$1 variant
    variant=$(site_variant)
    mkdir -p -- "$s/srv" "$s/site-home"
    if [[ $variant == git-error-start ]]; then return 0; fi
    site_git "$s" init -q --bare -b main --template=
    site_commit "$s" 'Create site' README.md $'# Example site\n\nAn invented site for https://example.org tests.\n' \
        src/content/post/morning-market.md "$(site_post 'Morning market' 'Morning market. Apples were cheap.')"
    if [[ $variant == already-present ]]; then
        site_commit "$s" 'post: Rain on the pier' "$rain_path" "$(site_post 'Rain on the pier' "$rain_body")"
    fi
}

site_ferry() { site_commit "$1" 'post: Ferry at dawn' "$ferry_path" "$(site_post 'Ferry at dawn' "$ferry_body")" "${@:2}"; }
site_rain() { site_commit "$1" 'post: Rain on the pier' "$rain_path" "$(site_post 'Rain on the pier' "$rain_body")"; }
# A ref to an object the repository does not have makes every later read fail.
site_break() { printf '%s\n' 0123456789abcdef0123456789abcdef01234567 >"$1/srv/site.git/refs/heads/main"; }

# What the app would have pushed by the end of each phase.
site_phase() {
    local s=$1 variant
    variant=$(site_variant)
    case $2:$variant in
        send:wrong-body) site_commit "$s" 'post: Ferry at dawn' "$ferry_path" \
            "$(site_post 'Ferry at dawn' 'Ferry at dawn. The harbour was loud.')" ;;
        send:wrong-subject) site_commit "$s" 'post: Ferry at noon' "$ferry_path" "$(site_post 'Ferry at dawn' "$ferry_body")" ;;
        send:extra-path) site_ferry "$s" src/content/post/extra-note.md "$(site_post 'Extra note' 'An extra note.')" ;;
        send:duplicate-commit) site_ferry "$s"; site_commit "$s" 'post: Ferry at dawn' ;;
        send:executable) site_mode=100755 site_ferry "$s" ;;
        send:trailing-newline) site_commit "$s" 'post: Ferry at dawn' "$ferry_path" \
            "$(site_post 'Ferry at dawn' "$ferry_body")"$'\n' ;;
        send:no-blank-line) site_commit "$s" 'post: Ferry at dawn' "$ferry_path" \
            "$(printf -- '---\ntitle: "Ferry at dawn"\n---\n%s' "$ferry_body")" ;;
        send:with-body) site_commit "$s" $'post: Ferry at dawn\n\nWritten on the phone.' "$ferry_path" \
            "$(site_post 'Ferry at dawn' "$ferry_body")" ;;
        send:git-error) site_ferry "$s"; site_break "$s" ;;
        send:*) site_ferry "$s" ;;
        queued:early-push) site_rain "$s" ;;
        queued:git-error-queued) site_break "$s" ;;
        queued:*) ;;
        delivered:early-push) ;;
        delivered:*) site_rain "$s" ;;
        *) exit 99 ;;
    esac
}

case ${1-} in
    start)
        [[ $# == 4 && $3 =~ ^187[0-3][0-9]$ && $4 =~ ^187[0-3][0-9]$ && $3 != "$4" ]] || exit 1
        if [[ ${GATE_FAULT-} == pixel-start-refused ]]; then
            printf '%s\n' 'START refused-before-state'
            exit 1
        fi
        write_fixture_env "$2" "$3" "$4"
        if [[ -f $GATE_TEST_ROOT/device/site-variant ]]; then site_create "$2"; fi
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
    site) [[ $# == 3 && -d $2/srv ]] || exit 1; site_phase "$2" "$3" ;;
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
