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

# Every Git command of the fixture, and of the tests that read its repository:
# bounded, with a cleared environment, no prompt and its own empty HOME.
site_git() {
    local s=$1 home rc=0
    shift
    home=$(mktemp -d -- "$s/site-home.XXXXXX") || return 1
    timeout -k 5 30 env -i PATH="$PATH" HOME="$home" LC_ALL=C GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null \
        GIT_TERMINAL_PROMPT=0 GIT_NO_REPLACE_OBJECTS=1 GIT_INDEX_FILE="$s/site.index" \
        GIT_AUTHOR_NAME='Ola Example' GIT_AUTHOR_EMAIL=ola@example.org GIT_AUTHOR_DATE='2026-12-07T08:00:00Z' \
        GIT_COMMITTER_NAME='Ola Example' GIT_COMMITTER_EMAIL=ola@example.org GIT_COMMITTER_DATE='2026-12-07T08:00:00Z' \
        git --git-dir="$s/srv/site.git" "$@" || rc=$?
    rmdir -- "$home" || return 1
    return "$rc"
}

# The app's rendering: front matter, one blank line, the body without a final newline.
# For this fixture's folder (learned from mkrepo.sh's posts) the header lines are
# title, description, publishDate and tags, in that order.
# site_file <body> <header line>...: ---, the lines, ---, one empty line, the body.
site_file() {
    local body=$1
    shift
    printf -- '---\n' && printf '%s\n' "$@" && printf -- '---\n\n%s' "$body"
}
site_post() {
    site_file "$2" "title: \"$1\"" "description: \"$2\"" 'publishDate: 2026-12-07T08:00:00Z' 'tags: []'
}

# Commit ids the tests check the history against, one "<label> <id>" per line.
site_record() {
    local tip
    tip=$(site_git "$1" rev-parse --verify 'refs/heads/main^{commit}') || return 1
    printf '%s %s\n' "$2" "$tip" >>"$1/site-ids"
}

# site_commit <state> --root|<parent> <subject> [<path> <content>]...: one commit
# on the given parent, which becomes main. Only --root makes a root commit.
site_mode=100644
site_commit() {
    local s=$1 parent=$2 subject=$3 blob tree commit
    local -a parents=()
    shift 3
    rm -f -- "$s/site.index"
    if [[ $parent != --root ]]; then
        parent=$(site_git "$s" rev-parse --verify --end-of-options "$parent^{commit}") || return 1
        site_git "$s" read-tree "$parent" || return 1
        parents=(-p "$parent")
    fi
    while (( $# )); do
        blob=$(printf '%s' "$2" | site_git "$s" hash-object -w --stdin) || return 1
        site_git "$s" update-index --add --cacheinfo "$site_mode,$blob,$1" || return 1
        shift 2
    done
    tree=$(site_git "$s" write-tree) || return 1
    commit=$(site_git "$s" commit-tree "$tree" "${parents[@]}" -m "$subject") || return 1
    site_git "$s" update-ref refs/heads/main "$commit" || return 1
    rm -f -- "$s/site.index"
}

site_create() {
    local s=$1 variant
    variant=$(site_variant) || return 1
    mkdir -p -- "$s/srv" || return 1
    if [[ $variant == git-error-start ]]; then return 0; fi
    site_git "$s" init -q --bare -b main --template= || return 1
    site_commit "$s" --root 'Create site' README.md $'# Example site\n\nAn invented site for https://example.org tests.\n' \
        src/content/post/morning-market.md "$(site_post 'Morning market' 'Morning market. Apples were cheap.')" || return 1
    site_record "$s" start || return 1
    if [[ $variant == already-present ]]; then
        site_commit "$s" main 'post: Rain on the pier' "$rain_path" "$(site_post 'Rain on the pier' "$rain_body")" || return 1
    fi
}

site_ferry() {
    site_commit "$1" main 'post: Ferry at dawn' "$ferry_path" "${2:-$(site_post 'Ferry at dawn' "$ferry_body")}" "${@:3}" &&
        site_record "$1" ferry
}
# The ferry file with these header lines between the fences.
site_ferry_header() { site_ferry "$1" "$(site_file "$ferry_body" "${@:2}")"; }
site_rain() { site_commit "$1" main 'post: Rain on the pier' "$rain_path" "$(site_post 'Rain on the pier' "$rain_body")"; }
# A ref to an object the repository does not have makes every later read fail.
site_break() { printf '%s\n' 0123456789abcdef0123456789abcdef01234567 >"$1/srv/site.git/refs/heads/main"; }

# The ferry commit again, but with a NUL byte after its subject.
site_nul_subject() {
    local s=$1 tree parent commit
    site_ferry "$s" || return 1
    tree=$(site_git "$s" rev-parse --verify 'refs/heads/main^{tree}') || return 1
    parent=$(site_git "$s" rev-parse --verify 'refs/heads/main^1') || return 1
    commit=$(printf 'tree %s\nparent %s\nauthor Ola Example <ola@example.org> 1796630400 +0000\ncommitter Ola Example <ola@example.org> 1796630400 +0000\n\npost: Ferry at dawn\0\n' \
        "$tree" "$parent" | site_git "$s" hash-object -t commit -w --stdin --literally) || return 1
    site_git "$s" update-ref refs/heads/main "$commit"
}

# What the app would have pushed by the end of each phase.
site_phase() {
    local s=$1 variant
    variant=$(site_variant) || return 1
    case $2:$variant in
        send:wrong-body) site_ferry "$s" "$(site_post 'Ferry at dawn' 'Ferry at dawn. The harbour was loud.')" ;;
        send:wrong-subject) site_commit "$s" main 'post: Ferry at noon' "$ferry_path" "$(site_post 'Ferry at dawn' "$ferry_body")" ;;
        send:extra-path) site_ferry "$s" "$(site_post 'Ferry at dawn' "$ferry_body")" \
            src/content/post/extra-note.md "$(site_post 'Extra note' 'An extra note.')" ;;
        send:duplicate-commit) site_ferry "$s" && site_commit "$s" main 'post: Ferry at dawn' ;;
        send:executable) site_mode=100755 site_ferry "$s" ;;
        send:trailing-newline) site_ferry "$s" "$(site_post 'Ferry at dawn' "$ferry_body")"$'\n' ;;
        send:no-blank-line) site_ferry "$s" "$(printf -- '---\ntitle: "Ferry at dawn"\ndescription: "%s"\npublishDate: 2026-12-07T08:00:00Z\ntags: []\n---\n%s' \
            "$ferry_body" "$ferry_body")" ;;
        send:crlf-header) site_ferry_header "$s" $'title: "Ferry at dawn"\r' $'description: "'"$ferry_body"$'"\r' \
            $'publishDate: 2026-12-07T08:00:00Z\r' $'tags: []\r' ;;
        send:open-quote) site_ferry_header "$s" 'title: "Ferry at dawn' "description: \"$ferry_body\"" \
            'publishDate: 2026-12-07T08:00:00Z' 'tags: []' ;;
        send:unknown-escape) site_ferry_header "$s" 'title: "Ferry \q at dawn"' "description: \"$ferry_body\"" \
            'publishDate: 2026-12-07T08:00:00Z' 'tags: []' ;;
        send:escape-title) site_ferry_header "$s" 'title: "Ferry at d\u0061wn"' "description: \"$ferry_body\"" \
            'publishDate: 2026-12-07T08:00:00Z' 'tags: []' ;;
        send:separator-title) site_ferry_header "$s" $'title: "Ferry at\xe2\x80\xa8dawn"' "description: \"$ferry_body\"" \
            'publishDate: 2026-12-07T08:00:00Z' 'tags: []' ;;
        send:extra-field) site_ferry_header "$s" 'title: "Ferry at dawn"' "description: \"$ferry_body\"" \
            'publishDate: 2026-12-07T08:00:00Z' 'tags: []' 'draft: false' ;;
        send:swapped-lines) site_ferry_header "$s" "description: \"$ferry_body\"" 'title: "Ferry at dawn"' \
            'publishDate: 2026-12-07T08:00:00Z' 'tags: []' ;;
        send:nul-subject) site_nul_subject "$s" ;;
        send:with-body) site_commit "$s" main $'post: Ferry at dawn\n\nWritten on the phone.' "$ferry_path" \
            "$(site_post 'Ferry at dawn' "$ferry_body")" ;;
        send:git-error) site_ferry "$s" && site_break "$s" ;;
        send:*) site_ferry "$s" ;;
        queued:early-push) site_rain "$s" ;;
        queued:git-error-queued) site_break "$s" ;;
        queued:*) ;;
        delivered:early-push) ;;
        delivered:*) site_rain "$s" ;;
        # A different child of main's parent, without the ferry file, replaces main.
        sibling:*) site_commit "$s" 'refs/heads/main^1' 'post: Ferry at dawn' && site_record "$s" sibling ;;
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
    git) [[ $# -ge 3 && -d $2/srv ]] || exit 1; site_git "$2" "${@:3}" ;;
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
