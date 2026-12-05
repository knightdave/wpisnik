#!/usr/bin/env bash
# Guard the initial publication. The owner approvals and commit preflight live in the ledger.
set +x
set +v
set -euo pipefail
umask 077
export LC_ALL=C GIT_NO_REPLACE_OBJECTS=1 GIT_NO_LAZY_FETCH=1 GIT_TERMINAL_PROMPT=0 GH_PROMPT_DISABLED=1
unset GH_DEBUG
# GIT_CONFIG redirects only "git config". Inspect the same configuration as ls-remote.
unset GIT_CONFIG

host=github.com
repo=knightdave/wpisnik
# Numeric identity recorded when the development upstream was created.
development_repo_id=1482242671
url=https://github.com/knightdave/wpisnik.git
owner=${repo%/*}
full_repo=$host/$repo
endpoint=repos/$repo
html=${url%.git}
names=(WPISNIK_KEYSTORE_BASE64 WPISNIK_KEYSTORE_PASSWORD WPISNIK_KEY_ALIAS WPISNIK_KEY_PASSWORD)
written=0
pending=

refuse() {
    if [[ $pending == create ]]; then
        printf 'first-publish: %s; repository creation outcome unknown\n' "$1" >&2
    elif [[ $pending == secret ]]; then
        printf 'first-publish: %s; %d secret writes confirmed, last write outcome unknown\n' "$1" "$written" >&2
    elif (( written )); then
        printf 'first-publish: %s; stopped after %d secrets\n' "$1" "$written" >&2
    else
        printf 'first-publish: %s; nothing changed\n' "$1" >&2
    fi
    exit 1
}

usage() {
    printf '%s\n' 'usage: first-publish.sh create <S> <ledger> | check <S> <id> | secrets <S> <id> <signing dir> <ledger>' >&2
    exit 2
}

mode=${1-}
case $mode in
    create|check) [[ $# == 3 ]] || usage ;;
    secrets) [[ $# == 5 ]] || usage ;;
    *) usage ;;
esac
s=$2
[[ $s =~ ^[0-9a-f]{40}$ ]] || usage
if [[ $mode != create ]]; then
    id=$3
    [[ $id =~ ^[1-9][0-9]*$ ]] || usage
fi

require_ledger() {
    local ledger=$1
    [[ -f $ledger && ! -L $ledger ]] || refuse 'ledger is not a regular file'
    {
        grep -q '^OWNER GO key ' <"$ledger" &&
        grep -q '^OWNER GO public-repo ' <"$ledger" &&
        grep -qxF "Task 5 publishing $s" <"$ledger"
    } 2>/dev/null || refuse 'missing owner approval or commit preflight in ledger'
}
case $mode in
    create) require_ledger "$3" ;;
    secrets)
        started=$(date +%s 2>/dev/null) || refuse 'could not read start time'
        require_ledger "$5"
        ;;
esac
work=$(mktemp -d 2>/dev/null) || refuse 'could not create private temporary directory'
trap 'rm -rf -- "$work" 2>/dev/null' EXIT
trap 'refuse "interrupted"' HUP INT TERM

# Parse the captured bytes, not shell substitutions (which discard NUL and strip
# newlines). Print only canonical values validated here, never an upstream error.
parse() {
    python3 -I - "$owner" "$repo" "$html" "$url" "$@" 2>/dev/null <<'PY'
import datetime as dt
import json
import re
import sys
import subprocess
from pathlib import Path

owner, repo, html, url, mode, filename, *args = sys.argv[1:]
raw = Path(filename).read_bytes()


def require(condition):
    if not condition:
        sys.exit(1)


def unique_fields(pairs):
    result = dict(pairs)
    require(len(pairs) == len(result))
    return result


def json_value(data):
    return json.loads(data.decode('utf-8'), object_pairs_hook=unique_fields,
                      parse_constant=lambda _: sys.exit(1))


def http_body(expected):
    headers, blank, body = raw.replace(b'\r\n', b'\n').partition(b'\n\n')
    require(blank)
    status, *fields = headers.split(b'\n')
    match = re.fullmatch(rb'HTTP/[0-9]+(?:\.[0-9]+)? ([0-9]{3})(?: [ -~]*)?', status)
    require(match and match[1] == expected)
    require(all(re.fullmatch(rb"[a-zA-Z0-9!#$%&'*+.^_`|~-]+:[\t -~\x80-\xff]*", field) for field in fields))
    return body


def positive_int(value):
    return type(value) is int and value > 0


def identity(value):
    require(value['full_name'] == repo and value['html_url'] == html and positive_int(value['id']))


def refs(data, sha):
    result = {}
    if not data:
        return result
    lines = data.split(b'\n')
    require(lines.pop() == b'')
    for line in lines:
        oid, ref = line.split(b'\t')
        require(re.fullmatch(rb'[a-f0-9]{40}', oid) and oid != b'0' * 40 and ref not in result)
        result[ref] = oid
    require(result.get(b'HEAD') == result.get(b'refs/heads/main') == sha.encode('ascii'))
    return result


def secret_entries(data, allowed):
    entries = json_value(data)
    require(type(entries) is list)
    found = set()
    for entry in entries:
        name = entry['name']
        require(name in allowed and name not in found)
        found.add(name)
    return entries, found


if mode == 'user':
    require(json_value(raw)['login'] == owner)
elif mode == 'repo404':
    http_body(b'404')
elif mode == 'repo200':
    value = json_value(http_body(b'200'))
    identity(value)
    require(str(value['id']) == args[0] and value['visibility'] == 'public'
            and value['owner']['login'] == owner and value['fork'] is False and value['default_branch'] == 'main')
elif mode == 'created':
    value = json_value(raw)
    identity(value)
    require(value['owner']['login'] == owner)
    print(value['id'])
elif mode == 'urls':
    require(raw == Path(args[0]).read_bytes() == url.encode('ascii') + b'\n')
elif mode == 'refs':
    print(len(refs(raw, args[0])))
elif mode == 'run_refs':
    listing, sha, repository_kind = args
    advertised = refs(Path(listing).read_bytes(), sha)
    allowed = {b'HEAD', b'refs/heads/main'}
    runs = json_value(raw)
    require(type(runs) is list and len(runs) <= 1)
    if runs:
        number = runs[0]['number']
        require(positive_int(number))
        tag = f'refs/tags/pre-{number}'.encode('ascii')
        allowed.update((b'refs/locks/publish', tag))
        require(tag not in advertised or advertised[tag] == sha.encode('ascii'))
    if repository_kind == 'development':
        # These branch and PR tips are covered by the same full-history audit as main.
        checked = set()
        for ref in advertised.keys() - allowed:
            require(ref.startswith(b'refs/heads/') or re.fullmatch(rb'refs/pull/[1-9][0-9]*/head', ref))
            subprocess.run(['git', 'check-ref-format', ref], check=True)
            oid = advertised[ref]
            if oid not in checked:
                require(subprocess.check_output(['git', 'cat-file', '-t', oid]) == b'commit\n')
                subprocess.run(['git', 'merge-base', '--is-ancestor', oid, sha], check=True)
                checked.add(oid)
    else:
        require(advertised.keys() <= allowed)
    if b'refs/locks/publish' in advertised:
        print(advertised[b'refs/locks/publish'].decode('ascii'))
elif mode == 'secrets':
    secret_entries(raw, args)
elif mode == 'updated':
    started, *names = args
    entries, found = secret_entries(raw, names)
    require(found == set(names))
    latest = dt.datetime.now(dt.timezone.utc).timestamp() + 120
    for entry in entries:
        timestamp = entry['updatedAt']
        require(re.fullmatch(r'[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}'
                             r'(?:\.[0-9]+)?(?:Z|[+-](?:[01][0-9]|2[0-3]):[0-5][0-9])', timestamp))
        when = dt.datetime.fromisoformat(timestamp.replace('Z', '+00:00')).replace(microsecond=0)
        require(int(started) - 120 <= when.timestamp() <= latest)
elif mode == 'pin':
    require(re.fullmatch(rb'[a-f0-9]{64}\n', raw))
    print(raw[:-1].decode('ascii'))
else:
    sys.exit(1)
PY
}

capture() {
    local file=$1
    shift
    "$@" 2>/dev/null >"$work/$file"
}

repo_lookup() {
    local expected=$1 rc=0
    capture repo gh api --hostname "$host" -i "$endpoint" || rc=$?
    case $expected in
        404) [[ $rc == 0 || $rc == 1 ]] || return 1 ;;
        200) [[ $rc == 0 ]] || return 1 ;;
    esac
    parse "repo$expected" "$work/repo" "${id-}"
}

require_login() {
    { capture user gh api --hostname "$host" user && parse user "$work/user"; } ||
        refuse 'could not confirm authenticated owner'
}

# A publish lock has its own commit history, outside the branch namespace.
audit_lock() {
    local lock=$1 auditor
    auditor=$(cd -- "$(dirname -- "$0")" && pwd)/public-audit.py || return 1
    if ! git cat-file -e "$lock" 2>/dev/null; then
        local isolated=(env -i HOME="$work" PATH="$PATH" GIT_CONFIG_NOSYSTEM=1 GIT_ALLOW_PROTOCOL=https GIT_TERMINAL_PROMPT=0)
        "${isolated[@]}" git init -q --bare "$work/lock.git" || return 1
        "${isolated[@]}" git -C "$work/lock.git" -c http.followRedirects=false fetch -q --no-tags "$url" refs/locks/publish || return 1
        unset GIT_DIR GIT_WORK_TREE GIT_COMMON_DIR GIT_INDEX_FILE GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES
        cd "$work/lock.git" || return 1
        [[ $(git rev-parse FETCH_HEAD) == "$lock" ]] || return 1
    fi
    [[ $(git cat-file -t "$lock") == commit ]] &&
        python3 -I "$auditor" "$lock" >/dev/null &&
        git merge-base --is-ancestor "$s" "$lock"
}

check_repo() {
    local count lock helper_status=0 repository_kind=fresh
    require_login
    repo_lookup 200 || refuse 'could not confirm the intended public repository'
    {
        capture fetch-url git remote get-url --all origin &&
        capture push-url git remote get-url --all --push origin &&
        parse urls "$work/fetch-url" "$work/push-url"
    } || refuse 'origin fetch or push URL is not the fixed URL'
    # An explicit helper can replace HTTPS even when both expanded URLs are correct.
    git config --get-all remote.origin.vcs >/dev/null 2>&1 || helper_status=$?
    [[ $helper_status == 1 ]] || refuse 'custom or unreadable origin transport configuration'
    # Evidence must come from the checked URL, not a redirected Git endpoint.
    if [[ $id == "$development_repo_id" ]]; then
        repository_kind=development
        # Ancestry evidence is valid only in the complete, ungrafted history.
        python3 -I "$(dirname -- "$0")/public-audit.py" "$s" >/dev/null 2>&1 ||
            refuse 'development history failed the public audit'
        # The public upstream needs no credentials. Exclude local URL rewrites,
        # proxy settings, custom certificate stores and TLS verification overrides.
        (cd "$work" && env -i HOME="$PWD" PATH="$PATH" GIT_CONFIG_NOSYSTEM=1 \
            GIT_CEILING_DIRECTORIES="$(dirname "$PWD")" GIT_ALLOW_PROTOCOL=https GIT_TERMINAL_PROMPT=0 \
            GIT_CONFIG_PARAMETERS="'http.followRedirects'='false'" git ls-remote "$url") >"$work/refs" 2>/dev/null ||
            refuse 'could not read public remote refs'
    else
        GIT_CONFIG_PARAMETERS="${GIT_CONFIG_PARAMETERS:+$GIT_CONFIG_PARAMETERS }'http.$url.followRedirects'='false'" \
            capture refs git ls-remote origin || refuse 'could not read remote refs'
    fi
    count=$(parse refs "$work/refs" "$s") || refuse 'could not verify remote refs'
    [[ $repository_kind == fresh || $count != 0 ]] || refuse 'development main is missing'
    if (( count )); then
        {
            capture runs gh run list --repo "$full_repo" --workflow ci.yml --event push --branch main --commit "$s" --json number &&
            lock=$(parse run_refs "$work/runs" "$work/refs" "$s" "$repository_kind")
        } || refuse 'refs are not explained by the commit and its push run'
        if [[ -n $lock ]]; then
            (audit_lock "$lock") 2>/dev/null || refuse 'publish lock history is unverified'
        fi
    fi
    {
        capture secret-list gh secret list --repo "$full_repo" --json name &&
        parse secrets "$work/secret-list" "${names[@]}"
    } || refuse 'could not confirm the existing secret names'
}

snapshot_signing() {
    # Validate exactly the bytes to be sent, even if the caller's files change
    # after validation. The snapshot itself must meet the release-key contract.
    python3 -I - "$1" "$2" 2>/dev/null <<'PY'
import os
import shutil
import stat
import sys
from pathlib import Path

source, target = map(Path, sys.argv[1:])
names = {'wpisnik-release.jks', 'keystore-password.txt', 'key-alias.txt', 'key-password.txt'}
uid = os.geteuid()
fd = os.open(source, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
try:
    info = os.fstat(fd)
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != uid or stat.S_IMODE(info.st_mode) != 0o700:
        sys.exit(1)
    if set(os.listdir(fd)) != names:
        sys.exit(1)
    target.mkdir(mode=0o700)
    for name in names:
        src = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=fd)
        with os.fdopen(src, 'rb') as stream:
            info = os.fstat(stream.fileno())
            if (not stat.S_ISREG(info.st_mode) or info.st_uid != uid
                    or stat.S_IMODE(info.st_mode) != 0o600 or info.st_size == 0):
                sys.exit(1)
            with (target / name).open('xb') as copy:
                shutil.copyfileobj(stream, copy)
finally:
    os.close(fd)
PY
}

case $mode in
    create)
        require_login
        repo_lookup 404 || refuse 'repository absence was not confirmed'
        pending=create
        {
            capture created gh api --hostname "$host" -X POST user/repos -f name=wpisnik -F private=false \
                -f 'description=Publish Markdown posts and photos to a static site from Android, by git' &&
            created_id=$(parse created "$work/created")
        } || refuse 'could not confirm repository creation'
        printf 'first-publish: id %s\n' "$created_id"
        ;;
    check)
        check_repo
        printf 'first-publish: ok %s %s\n' "$s" "$id"
        ;;
    secrets)
        check_repo
        { capture pin git show "$s:release/signing-cert.sha256" && digest=$(parse pin "$work/pin"); } ||
            refuse 'could not read certificate pin from the commit'
        {
            snapshot_signing "$4" "$work/signing" &&
            bash "$(dirname -- "$0")/release-key.sh" "$work/signing" "$work/pin" >/dev/null 2>&1
        } || refuse 'signing files did not validate against the commit pin'
        printf 'release-key: digest %s\n' "$digest" >&2
        dir=$work/signing
        # The certificate identifies the key. Its serialized bytes and password
        # can change independently, so audit the copy used by all four writes.
        python3 -I "$(dirname -- "$0")/public-audit.py" "$s" --signing-dir "$dir" >/dev/null 2>&1 ||
            refuse 'signing snapshot failed the history audit'
        # Finish encoding before the first write, so a failed producer cannot
        # send an empty or truncated value through a successful secret command.
        capture keystore-base64 base64 -w0 -- "$dir/wpisnik-release.jks" &&
            [[ -s $work/keystore-base64 ]] || refuse 'could not encode keystore'
        files=("$work/keystore-base64" "$dir/keystore-password.txt" "$dir/key-alias.txt" "$dir/key-password.txt")
        for i in "${!names[@]}"; do
            repo_lookup 200 || refuse 'repository identity changed or could not be verified'
            pending=secret
            gh secret set "${names[i]}" --repo "$full_repo" >/dev/null 2>&1 <"${files[i]}" ||
                refuse 'could not set secret'
            written=$((written + 1)) pending=
        done
        {
            capture secret-list gh secret list --repo "$full_repo" --json name,updatedAt &&
            parse updated "$work/secret-list" "$started" "${names[@]}"
        } || refuse 'could not confirm four fresh secrets'
        printf 'first-publish: 4 secrets set\n'
        ;;
esac
