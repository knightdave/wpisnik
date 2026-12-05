#!/usr/bin/env bash
# Only disposable signing material, local Git fixture repositories and fake transports.
set +x
set -euo pipefail
# Repository, index and config selectors belong to the caller, never the fixtures.
for variable in "${!GIT_@}"; do unset "$variable"; done
umask 077
scripts="$(cd "$(dirname "$0")" && pwd)"
t=$(mktemp -d)
trap 'rm -rf -- "$t"' EXIT
export T=$t HOME="$t/home" GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_TERMINAL_PROMPT=0
export WPISNIK_PRIVATE_TERMS_FILE="$t/private-terms"
printf '%s\n' synthetic-fixture.invalid > "$WPISNIK_PRIVATE_TERMS_FILE"
REAL_GIT=$(command -v git)
export GIT_ALLOW_PROTOCOL='' REAL_GIT
export GIT_AUTHOR_NAME=t GIT_AUTHOR_EMAIL=t@example.invalid GIT_COMMITTER_NAME=t GIT_COMMITTER_EMAIL=t@example.invalid
unset GH_TOKEN GITHUB_TOKEN GH_ENTERPRISE_TOKEN GITHUB_ENTERPRISE_TOKEN GH_DEBUG GH_HOST GH_REPO GIT_NO_REPLACE_OBJECTS
export GH_CONFIG_DIR="$t/gh-config" TMPDIR="$t/tmp"
mkdir "$HOME" "$GH_CONFIG_DIR" "$TMPDIR" "$t/bin"
ln -s -- "$REAL_GIT" "$t/real-git"
export PATH="$t/bin:$PATH"

cat >"$t/bin/git" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
if [[ $* == 'ls-remote https://github.com/knightdave/wpisnik.git' ]]; then
    root=$(cd "$(dirname "$0")/.." && pwd)
    printf 'isolated HTTPS\n' >>"$root/git.calls"
    [[ -z ${GIT_CONFIG_COUNT+x} && -z ${GIT_SSL_NO_VERIFY+x} && -z ${HTTPS_PROXY+x} &&
       -z ${GIT_DIR+x} && ${GIT_CONFIG_NOSYSTEM-} == 1 && ${GIT_ALLOW_PROTOCOL-} == https ]]
    [[ -n ${GIT_CEILING_DIRECTORIES-} && $HOME == "$PWD" ]]
    [[ $("$root/real-git" config --get-urlmatch http.followRedirects https://github.com/knightdave/wpisnik.git) == false ]]
    exec cat "$root/refs"
fi
if [[ ${1-} == ls-remote ]]; then
    [[ $# == 2 && $2 == origin ]]
    printf '%s\n' 'ls-remote origin' >>"$T/git.calls"
    [[ $("$REAL_GIT" config --get-urlmatch http.followRedirects https://github.com/knightdave/wpisnik.git) == false ]]
    exec head -c -0 -- "$T/refs"
fi
exec "$REAL_GIT" "$@"
SH
cat >"$t/bin/gh" <<'SH'
#!/usr/bin/env bash
exec python3 -I "$T/gh.py" "$@"
SH
cat >"$t/gh.py" <<'PY'
import base64
import datetime as dt
import json
import os
import sys
from pathlib import Path

root = Path(os.environ['T'])
args = sys.argv[1:]


def load(name):
    return json.loads((root / name).read_bytes())


def respond(value):
    print(json.dumps(value))


def log(value):
    with (root / 'gh.calls').open('a') as calls:
        print(value, file=calls)


api = ['api', '--hostname', 'github.com']
repo_arg = ['--repo', 'github.com/knightdave/wpisnik']
repo = 'repos/knightdave/wpisnik'
with (root / 'attempts').open('a') as calls:
    print('write' if args[:2] == ['secret', 'set'] else 'other', file=calls)
if args[:2] != ['secret', 'set']:
    log(' '.join(args))
if args[:3] != api and not any(args[i:i+2] == repo_arg for i in range(len(args))):
    if args[-1:] == [repo]:
        print('HTTP/2.0 200 OK\r\n\r\n{"id":999}')
        sys.exit(0)
    sys.exit(1)

if args == api + ['user']:
    respond({'login': (root / 'login').read_text().strip()})
elif args == api + ['-i', repo]:
    status = (root / 'repo.status').read_text().strip()
    count_path = root / 'lookup.count'
    count = int(count_path.read_text()) + 1
    count_path.write_text(str(count))
    body = (root / 'repository.json').read_text()
    if (root / 'id-after').exists():
        after, other_id = map(int, (root / 'id-after').read_text().split())
        if count >= after:
            body = json.dumps({**json.loads(body), 'id': other_id})
    if status:
        sys.stdout.write(f'{status}\r\nContent-Type: application/json\r\n\r\n')
    print(body)
    if status != 'HTTP/2.0 200 OK':
        # stderr is not status evidence and must not reach logs.
        sys.stderr.buffer.write((root / 'sign/keystore-password.txt').read_bytes())
        sys.exit(1)
elif args == api + ['-X', 'POST', 'user/repos', '-f', 'name=wpisnik', '-F', 'private=false',
                    '-f', 'description=Publish Markdown posts and photos to a static site from Android, by git']:
    print((root / 'creation.json').read_text())
elif args == ['run', 'list', *repo_arg, '--workflow', 'ci.yml', '--event', 'push', '--branch', 'main',
              '--commit', (root / 'commit').read_text().strip(), '--json', 'number']:
    print((root / 'runs.json').read_text())
elif args[:2] == ['secret', 'list'] and repo_arg == args[2:4] and args[4:] in (
        ['--json', 'name'], ['--json', 'name,updatedAt']):
    print((root / 'secrets.json').read_text())
elif args[:2] == ['secret', 'set'] and len(args) == 5 and args[3:] == repo_arg:
    names = {
        'WPISNIK_KEYSTORE_BASE64': 'wpisnik-release.jks',
        'WPISNIK_KEYSTORE_PASSWORD': 'keystore-password.txt',
        'WPISNIK_KEY_ALIAS': 'key-alias.txt',
        'WPISNIK_KEY_PASSWORD': 'key-password.txt',
    }
    name = args[2]
    if name not in names:
        sys.exit(1)
    value = sys.stdin.buffer.read()
    log(f'secret set {name} --repo github.com/knightdave/wpisnik stdin={len(value)}')
    expect = (root / 'sign' / names[name]).read_bytes()
    if name == 'WPISNIK_KEYSTORE_BASE64':
        expect = base64.b64encode(expect)
    if not value or value != expect:
        sys.exit(1)
    now = dt.datetime.now(dt.timezone.utc)
    if (root / 'time-offset').exists():
        now += dt.timedelta(minutes=int((root / 'time-offset').read_text()))
    updated = now.strftime('%Y-%m-%dT%H:%M:%SZ')
    secrets = [entry for entry in load('secrets.json') if entry['name'] != name]
    secrets.append({'name': name, 'updatedAt': updated})
    (root / 'secrets.json').write_text(json.dumps(secrets))
    if (root / 'lost-reply').exists():
        sys.exit(1)
else:
    sys.exit(1)
PY
chmod +x "$t/bin/git" "$t/bin/gh"
bash "$scripts/release-key.sh" "$t/sign" "$t/pin" >"$t/key-log" 2>&1

fail=0
check() { if [ "$2" = "$3" ]; then echo "ok   $1"; else echo "FAIL $1 (got '$2', want '$3')"; fail=1; fi; }
new_case() {
    cd "$t"
    local r
    r=$(mktemp -d "$t/repo.XXXXXX")
    git init -q "$r"; cd "$r"
    mkdir release
    cp "$scripts/../release/allowed-signers" release/allowed-signers
    cp "$t/pin" release/signing-cert.sha256
    git add release; git commit -qm init
    git remote add origin https://github.com/knightdave/wpisnik.git
    S=$(git rev-parse HEAD); printf '%s\n' "$S" >"$t/commit"
    printf '%s\n' 'OWNER GO key test' 'OWNER GO public-repo test' "Task 5 publishing $S" >"$t/ledger"
    : >"$t/attempts"; : >"$t/refs"; : >"$t/gh.calls"; : >"$t/git.calls"
    rm -f -- "$t/id-after" "$t/time-offset" "$t/lost-reply"
    printf '0\n' >"$t/lookup.count"
    printf 'knightdave\n' >"$t/login"
    printf 'HTTP/2.0 200 OK\n' >"$t/repo.status"
    printf '%s\n' '{"id":4242,"full_name":"knightdave/wpisnik","owner":{"login":"knightdave"},"html_url":"https://github.com/knightdave/wpisnik","visibility":"public","fork":false,"default_branch":"main"}' >"$t/repository.json"
    cp "$t/repository.json" "$t/creation.json"
    printf '[]\n' >"$t/secrets.json"; printf '[]\n' >"$t/runs.json"
}
run() {
    local label=$1 expected=$2 writes=$3 rc=0
    local -a options=()
    shift 3
    [[ ${TRACE-} != -x ]] || options=(-x)
    : >"$t/attempts"
    bash "${options[@]}" "$scripts/first-publish.sh" "$@" >"$t/out" 2>"$t/err" || rc=$?
    check "$label" "$rc" "$expected"
    check "  attempted writes" "$(awk '$0 == "write" { n++ } END { print n+0 }' "$t/attempts")" "$writes"
    check "  secret set count" "$(grep -c '^secret set ' "$t/gh.calls" || true)" "$writes"
}
post_count() { check "  POST count" "$(grep -c ' -X POST user/repos ' "$t/gh.calls" || true)" "$1"; }
no_gh() { check "  no gh calls" "$(wc -l <"$t/attempts")" 0; }
stdout_is() { check "  exact stdout" "$(grep -cxF "$1" "$t/out" || true):$(wc -l <"$t/out")" '1:1'; }
error_is() { check "  exact refusal suffix" "$(grep -c "^first-publish: .\+; $1$" "$t/err" || true)" 1; }
no_password() {
    local rc=0
    grep -qFf "$t/sign/keystore-password.txt" "$t/gh.calls" "$t/out" "$t/err" || rc=$?
    check "  password not printed or passed as an argument" "$rc" 1
}
all_hosted() { check "  every gh command names its host" "$(grep -cv '^api --hostname github\.com \| --repo github\.com/knightdave/wpisnik\( \|$\)' "$t/gh.calls" || true)" 0; }
secrets() { run "$1" "$2" "$3" secrets "$S" 4242 "${4:-$t/sign}" "$t/ledger"; }
check_repo() { run "$1" "$2" 0 check "$S" 4242; }
main_refs() { printf '%s\tHEAD\n%s\trefs/heads/main\n' "$S" "$S" >"$t/refs"; }
lock_ref() { printf '%s\trefs/locks/publish\n' "${1:-$S}" >>"$t/refs"; }
tag_ref() { printf '%s\trefs/tags/pre-%s\n' "$S" "$1" >>"$t/refs"; }
one_run() { printf '[{"number":5}]\n' >"$t/runs.json"; }
repo_replace() {
    local json
    json=$(<"$t/repository.json")
    printf '%s\n' "${json/"$1"/"$2"}" >"$t/repository.json"
}

new_case; printf 'HTTP/2.0 404 Not Found\n' >"$t/repo.status"
run 'create uses the id from the creation answer' 0 0 create "$S" "$t/ledger"
stdout_is 'first-publish: id 4242'; post_count 1; all_hosted; no_password
new_case; run 'create refuses an existing repository' 1 0 create "$S" "$t/ledger"; post_count 0; all_hosted
new_case; printf 'someone-else\n' >"$t/login"
run 'create refuses another authenticated login' 1 0 create "$S" "$t/ledger"; post_count 0; all_hosted
new_case; check_repo 'check accepts empty remote refs' 0; stdout_is "first-publish: ok $S 4242"; all_hosted
new_case; secrets 'secrets sends the exact four inputs on stdin' 0 4; stdout_is 'first-publish: 4 secrets set'; all_hosted; no_password
check '  writes in order' "$(awk '/^secret set / {print $3}' "$t/gh.calls" | paste -sd ' ' -)" \
    'WPISNIK_KEYSTORE_BASE64 WPISNIK_KEYSTORE_PASSWORD WPISNIK_KEY_ALIAS WPISNIK_KEY_PASSWORD'
check '  nonempty, every write immediately preceded by an id lookup' "$(awk '/^secret set / && pre && /stdin=[1-9][0-9]*$/ {n++} {pre = ($0 == "api --hostname github.com -i repos/knightdave/wpisnik")} END {print n+0}' "$t/gh.calls")" 4
new_case
unset WPISNIK_PRIVATE_TERMS_FILE
secrets 'absent privacy policy refuses all writes' 1 0
export WPISNIK_PRIVATE_TERMS_FILE="$t/private-terms"
new_case; GH_HOST=ghe.example.invalid GH_REPO=other/repo TRACE=-x secrets 'host remains pinned and tracing never leaks a password' 0 4
all_hosted; no_password
new_case; git config url.https://ghe.example.invalid/.insteadOf https://github.com/
secrets 'rewritten fetch URL is refused' 1 0; check '  no remote transport' "$(wc -l <"$t/git.calls")" 0
new_case; git config remote.origin.vcs fixture-helper
secrets 'an inert remote helper is refused before transport' 1 0
check '  remote refs were not requested' "$(wc -l <"$t/git.calls")" 0
new_case; git config remote.origin.vcs fixture-helper
GIT_CONFIG=/dev/null secrets 'a caller-selected config cannot hide a local transport helper' 1 0
check '  remote refs were not requested with the inherited selector' "$(wc -l <"$t/git.calls")" 0
check '  refusal identifies the transport configuration' "$(cat "$t/err")" \
    'first-publish: custom or unreadable origin transport configuration; nothing changed'
existing_case() {
    new_case
    repo_replace '4242' '1482242671'
    main_refs
}
existing_secrets() { run "$1" "$2" "$3" secrets "$S" 1482242671 "$t/sign" "$t/ledger"; }

existing_case
parent=$S
git commit -qm reviewed --allow-empty
S=$(git rev-parse HEAD); printf '%s\n' "$S" >"$t/commit"
sed -i "s/$parent/$S/" "$t/ledger"
main_refs; printf '%s\trefs/heads/m1/reviewed\n%s\trefs/pull/17/head\n' "$parent" "$S" >>"$t/refs"
GIT_SSL_NO_VERIFY=true HTTPS_PROXY=https://example.invalid existing_secrets 'reviewed branch and PR ancestors admitted with isolated HTTPS' 0 4
check '  isolated ref advertisement used' "$(cat "$t/git.calls")" 'isolated HTTPS'
existing_check() { run "$1" "$2" 0 check "$S" 1482242671; }
existing_case; existing_check 'standalone check admits complete development history' 0
stdout_is "first-publish: ok $S 1482242671"
existing_case; : >.git/info/grafts
existing_check 'standalone check refuses local graft metadata' 1
check '  no success output' "$(wc -c <"$t/out")" 0
existing_case; GIT_GRAFT_FILE=/dev/null existing_check 'standalone check refuses a graft file override' 1
existing_case; printf '%s\n' "$S" >.git/shallow
existing_check 'standalone check refuses shallow development history' 1
existing_case; GIT_SHALLOW_FILE=/dev/null existing_check 'standalone check refuses a shallow file override' 1
existing_case; : >"$t/refs"; existing_secrets 'existing repository must advertise its main commit' 1 0
existing_case; git commit --allow-empty -qm unpublished
printf '%s\trefs/heads/topic\n' "$(git rev-parse HEAD)" >>"$t/refs"
existing_secrets 'branch outside the audited history is refused' 1 0
existing_case; printf '%s\trefs/pull/17/merge\n' "$S" >>"$t/refs"
existing_secrets 'unaccounted pull refs refused on adoption' 1 0
existing_case; printf '%s\trefs/heads/tree\n' "$(git rev-parse 'HEAD^{tree}')" >>"$t/refs"
existing_secrets 'non-commit branch targets refused on adoption' 1 0
existing_case; tag_ref 99; existing_secrets 'unexpected release tag still refused on adoption' 1 0

new_case; repo_replace 'https://github.com/' 'https://ghe.example.invalid/'
secrets 'wrong repository host in the response is refused' 1 0
new_case; repo_replace '4242' '4343'; secrets 'wrong repository id is refused' 1 0
new_case; printf '4 4343\n' >"$t/id-after"
secrets 'id changes immediately before the third write' 1 2; error_is 'stopped after 2 secrets'
new_case; lock_ref; secrets 'lock without main is refused' 1 0
new_case; tag_ref 5; one_run; secrets 'tag without main is refused' 1 0
new_case; main_refs; lock_ref; tag_ref 5; one_run; check_repo 'check accepts refs from the one push run' 0
new_case; main_refs; one_run
unrelated=$(printf 'independent fixture root\n' | git commit-tree "$S^{tree}")
lock_ref "$unrelated"; check_repo 'unrelated publish lock is refused' 1
new_case; main_refs; one_run
child=$(printf 'publish lock for fixture run\n' | git commit-tree "$S^{tree}" -p "$S")
lock_ref "$child"; check_repo 'audited publish lock descendant is accepted' 0
new_case; main_refs; one_run
child=$(printf 'lock synthetic-fixture.invalid\n' | git commit-tree "$S^{tree}" -p "$S")
lock_ref "$child"; check_repo 'private metadata on a publish lock is refused' 1
new_case; main_refs; lock_ref; tag_ref 6; one_run; check_repo 'tag naming another run is refused' 1
new_case; main_refs; printf '[{"number":5},{"number":6}]\n' >"$t/runs.json"
check_repo 'multiple runs are refused' 1
new_case; main_refs; printf '%040d\trefs/heads/main\n' 1 >>"$t/refs"
check_repo 'duplicate refs are refused rather than overwritten' 1
new_case; printf '%s\tHEAD\n%040d\trefs/heads/main\n' "$S" 1 >"$t/refs"
check_repo 'main at a different commit is refused' 1
new_case; printf '%s\trefs/heads/main\n' "$S" >"$t/refs"; check_repo 'missing HEAD is refused' 1
new_case; printf '[{"name":"UNRELATED"}]\n' >"$t/secrets.json"; secrets 'unexpected secret name is refused' 1 0
new_case; printf 'HTTP/2.0 500 Server Error\n' >"$t/repo.status"; check_repo 'HTTP 500 is not repository evidence' 1; no_password
new_case; : >"$t/repo.status"; check_repo 'no HTTP status is not repository evidence' 1; no_password
new_case; printf 'HTTP/2.0 4040 Malformed\n' >"$t/repo.status"
run 'an ambiguous 404 must not authorize creation' 1 0 create "$S" "$t/ledger"; post_count 0
new_case; main_refs; check_repo 'resume before the push run appears' 0
new_case; main_refs; one_run; check_repo 'resume after a run without lock or tag' 0
new_case; git config url.https://ghe.example.invalid/.pushInsteadOf https://github.com/
secrets 'rewritten push URL is refused' 1 0; check '  no remote transport' "$(wc -l <"$t/git.calls")" 0
new_case; repo_replace 'public' 'private'; check_repo 'private repository is refused' 1
new_case; repo_replace '"fork":false' '"fork":true'; check_repo 'fork is refused' 1
new_case; repo_replace '"id":4242' '"id":4343,"id":4242'; check_repo 'duplicate JSON identity keys are refused' 1
for line in key public-repo preflight; do
    new_case
    case $line in
        key|public-repo) printf '%s\n' "$(grep -vF "OWNER GO $line " "$t/ledger")" >"$t/ledger";;
        preflight) printf '%s\n' 'OWNER GO key test' 'OWNER GO public-repo test' "Task 5 publishing $(printf '%040d' 1)" >"$t/ledger";;
    esac
    run "create refuses missing or wrong $line evidence" 1 0 create "$S" "$t/ledger"; no_gh
    secrets "secrets refuses missing or wrong $line evidence" 1 0; no_gh
done
new_case; cp -pR "$t/sign" "$t/broken-sign"; printf 'different\n' >"$t/broken-sign/key-password.txt"
secrets 'a changed key password refuses all writes' 1 0 "$t/broken-sign"; error_is 'nothing changed'
# Re-export the same disposable key with new protection. Its certificate still passes.
new_case
mkdir -m 700 "$t/rewrapped"
cp "$t/sign/key-alias.txt" "$t/rewrapped/"
python3 -I -c 'import secrets, sys; sys.stdout.write(secrets.token_hex(20))' >"$t/rewrapped/keystore-password.txt"
cp "$t/rewrapped/keystore-password.txt" "$t/rewrapped/key-password.txt"
keytool -importkeystore -noprompt -srcstoretype PKCS12 -deststoretype PKCS12 \
    -srckeystore "$t/sign/wpisnik-release.jks" -srcstorepass:file "$t/sign/keystore-password.txt" \
    -destkeystore "$t/rewrapped/wpisnik-release.jks" -deststorepass:file "$t/rewrapped/keystore-password.txt" >"$t/rewrap.log" 2>&1
bash "$scripts/release-key.sh" "$t/rewrapped" "$t/pin" >"$t/proof" 2>&1
cp "$t/rewrapped/keystore-password.txt" note.txt
git add note.txt; git commit -qm note
S=$(git rev-parse HEAD); printf '%s\n' "$S" >"$t/commit"
printf '%s\n' 'OWNER GO key test' 'OWNER GO public-repo test' "Task 5 publishing $S" >"$t/ledger"
python3 -I "$scripts/public-audit.py" "$S" --signing-dir "$t/sign" > "$t/original-audit"
secrets 'the original snapshot passed, but the rewrapped password is in history' 1 0 "$t/rewrapped"
check '  refused by the snapshot audit' "$(grep -cxF 'first-publish: signing snapshot failed the history audit; nothing changed' "$t/err" || true)" 1
rc=0
grep -qFf "$t/rewrapped/keystore-password.txt" "$t/out" "$t/err" "$t/gh.calls" || rc=$?
check '  replacement password is never reported' "$rc" 1
new_case; good=$S; printf '%064d\n' 0 >release/signing-cert.sha256; git commit -qam pin
S=$(git rev-parse HEAD); printf '%s\n' "$S" >"$t/commit"
printf '%s\n' 'OWNER GO key test' 'OWNER GO public-repo test' "Task 5 publishing $S" >"$t/ledger"
secrets 'a changed commit pin refuses all writes' 1 0
git replace "$S" "$good"; : >"$t/gh.calls"; printf '0\n' >"$t/lookup.count"
secrets 'a replaced commit cannot hide a changed pin' 1 0
new_case; echo -5 >"$t/time-offset"; secrets 'stale updatedAt fails verification after the writes' 1 4; error_is 'stopped after 4 secrets'
new_case; echo 10 >"$t/time-offset"; secrets 'future updatedAt cannot prove a fresh update' 1 4; error_is 'stopped after 4 secrets'
new_case; printf 'HTTP/2.0 404 Not Found\n' >"$t/repo.status"
printf '{"id":4242,"id":4343}\n' >"$t/creation.json"
run 'a malformed creation response never supplies an id' 1 0 create "$S" "$t/ledger"; post_count 1
error_is 'repository creation outcome unknown'
new_case; : >"$t/lost-reply"
secrets 'an applied write with a lost reply stops before the next secret' 1 1
error_is '0 secret writes confirmed, last write outcome unknown'
no_password
check '  no reported id' "$(wc -c <"$t/out")" 0
new_case; run 'wrong argument count is a usage error' 2 0 secrets "$S" 4242; no_gh
exit "$fail"
