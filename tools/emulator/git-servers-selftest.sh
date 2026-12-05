#!/usr/bin/env bash
set -Eeuo pipefail
umask 077
export LC_ALL=C

here=$(cd -- "$(dirname -- "$0")" && pwd -P)
servers=$here/git-servers.sh
mkdir -p "$HOME/tmp"
t=$(mktemp -d "$HOME/tmp/wpisnik-servers-selftest.XXXXXX")
mkdir "$t/home" "$t/client"
declare -a states=() frozen=() helpers=() stop_attempts=()
n=0 name=setup
stat_tail() { local stat; IFS= read -r stat <"/proc/$1/stat" || return; printf '%s\n' "${stat##*) }"; }
alive() { local stat; stat=$(stat_tail "$1" 2>/dev/null) || return 1; [[ ${stat%% *} != Z ]]; }
pid_record() {
    local stat
    local -a fields
    stat=$(stat_tail "$1") || return 1
    read -ra fields <<< "$stat"
    [[ ${fields[19]:-} =~ ^[0-9]+$ ]] || return 1
    printf '%s %s\n' "$1" "${fields[19]}"
}
supervisor_code=$here/supervise.py
remember() { local record; record=$(pid_record "$1"); helpers+=("$record"); }
# Forward stdout byte-for-byte before any caller can delete the private state.
report_stop() {
    local state=$1 rc=$2 output=$3
    printf 'stop %s (exit %s)\n' "$state" "$rc" || return 1
    cat -- "$output" || return 1
    [[ $rc == 0 ]] || return 1
    tail -n 1 -- "$output" | cmp -s - <(printf '%s\n' STOPPED) ||
        tail -n 1 -- "$output" | cmp -s - <(printf '%s\n' 'STOPPED fixture')
}
# A directory without a forwarded marker may still contain the only copy of a
# stop diagnostic. EXIT retries allocate their own directories.
start_stop_attempt() {
    stop_attempt=$(mktemp -d "$t/stop-${1##*/}.XXXXXX") || return 1
    stop_attempts+=("$stop_attempt")
}
stop_fixture() {
    local rc=0
    start_stop_attempt "$1" || return 1
    bash "$servers" stop "$1" >"$stop_attempt/stdout" || rc=$?
    printf '%s\n' "$rc" >"$stop_attempt/status" || return 1
    report_stop "$1" "$rc" "$stop_attempt/stdout" || return 1
    touch "$stop_attempt/forwarded"
}
# Only signal the exact process the selftest recorded, including during an EXIT trap.
signal_record() {
    local pid ticks
    read -r pid ticks <<< "$2"
    python3 -I - "$1" "$pid" "$ticks" <<'PY'
import os, signal, sys
sig, pid, start = sys.argv[1:]
try:
    fd = os.pidfd_open(int(pid))
    with open(f'/proc/{pid}/stat') as f:
        if f.read().rsplit(') ', 1)[1].split()[19] == start:
            signal.pidfd_send_signal(fd, getattr(signal, 'SIG' + sig))
except (ProcessLookupError, FileNotFoundError):
    pass
PY
}
cleanup() {
    local rc=$? result=0 state record attempt
    trap - EXIT ERR INT TERM HUP
    set +e
    for record in "${frozen[@]}"; do signal_record CONT "$record" || result=1; done
    for record in "${helpers[@]}"; do signal_record TERM "$record" || result=1; done
    for state in "${states[@]}"; do
        # A refused start against an occupied port should not create a state directory.
        [[ -e $state ]] || continue
        stop_fixture "$state" || result=1
    done
    for record in "${helpers[@]}"; do await_helper "$record" || result=1; done
    for attempt in "${stop_attempts[@]}"; do
        if [[ ! -f $attempt/forwarded || -L $attempt/forwarded || -L $attempt ]]; then
            printf 'Retained stop evidence: %s\n' "$attempt" >&2
            result=1
        fi
    done
    if (( result == 0 )); then
        find "$t" -depth ! -type d -delete && find "$t" -depth -type d -delete || result=1
    fi
    if (( result != 0 )); then printf 'KEPT %s\n' "$t"; exit 1; fi
    exit "$rc"
}
trap cleanup EXIT
trap 'exit 1' INT TERM HUP
trap 'printf "FAIL %s %s (line %s)\n" "$n" "$name" "$LINENO" >&2' ERR
begin() { n=$1 name=$2; }
ok() { printf 'ok %s %s\n' "$n" "$name"; }
git_clean() {
    env -i PATH="$PATH" HOME="$t/home" LC_ALL=C GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CEILING_DIRECTORIES="$t" GIT_TERMINAL_PROMPT=0 git -C "$t/client" "$@"
}
commit() { git_clean -C "$1" -c user.name=Fixture -c user.email=fixture@example.invalid -c commit.gpgsign=false commit -qm "$2"; }
new_state() { state=$t/$1; states+=("$state"); }
fail_status() { local expected=$1 rc=0; shift; "$@" || rc=$?; [[ $rc == "$expected" ]]; }
no_match() { local rc=0; grep -q -- "$1" "$2" || rc=$?; [[ $rc == 1 ]]; }
empty_port() { local listeners; listeners=$(ss -Hltn "sport = :$1") && [[ -z $listeners ]]; }
pick_ports() {
    local p out
    ports=()
    for ((p=18740; p<=18759; ++p)); do
        out=$(ss -Hltn "sport = :$p")
        if [[ -z $out ]]; then ports+=("$p"); fi
        if (( ${#ports[@]} == 2 )); then return 0; fi
    done
    return 1
}
listener() {
    local state=$1 name=$2 port=$3 line spid start tail child address sockets
    local one_owner='^users:\(\("[^"]+",pid=([0-9]+),fd=[0-9]+\)\)$'
    local -a fields
    read -r spid start 2>/dev/null <"$state/pids/$name" || return 1
    line=$(ss -Hltnp "sport = :$port") || return 1
    read -r _ _ _ address _ sockets <<< "$line"
    [[ $line != *$'\n'* && $address == "127.0.0.1:$port" && $sockets =~ $one_owner ]] || return 1
    child=${BASH_REMATCH[1]}
    tail=$(stat_tail "$child") || return 1
    [[ ${tail#* } == "$spid "* ]] || return 1
    tail=$(stat_tail "$spid") || return 1
    read -ra fields <<< "$tail"
    [[ ${fields[19]} == "$start" ]]
}
helper_gone() {
    local pid start
    read -r pid start <<< "$1"
    python3 -I "$supervisor_code" --gone "$pid" "$start"
}
await_helper() {
    local pid start
    read -r pid start <<< "$1"
    timeout -k 2 11 python3 -I "$supervisor_code" --wait-gone "$pid" "$start" 10
}
wait_until() {
    local i
    for ((i=0; i<50; i++)); do
        if "$@"; then return 0; fi
        sleep 0.2
    done
    return 1
}
proc_tree() {
    python3 -I - "$supervisor_code" "$@" <<'PY'
import runpy, sys
proc = runpy.run_path(sys.argv[1])
for record in sys.argv[2:]:
    pid, start = record.split()
    if proc['gone'](pid, start):
        sys.exit(1)
    print(record)
    for child, ticks in proc['descendants'](int(pid)):
        print(child, ticks)
    if proc['gone'](pid, start):
        sys.exit(1)
PY
}
records_gone() {
    local record
    for record; do helper_gone "$record" || return 1; done
}
verify_reaped() {
    local state=$1 service record
    shift
    for service; do
        record=$(<"$state/pids/$service")
        [[ -n $record && $(<"$state/lifecycle/$service.reaped") == "$record ACK" ]] || return 1
        records_gone "$record" || return 1
    done
}

begin 1 startup
pick_ports
ssh_port=${ports[0]} http_port=${ports[1]}
new_state s1
s1=$state
git_clean init --bare -q -b main --template= "$t/outside.git"
git_clean init -q -b main --template= "$t/outside-work"
printf 'Synthetic outside fixture\n' >"$t/outside-work/README"
git_clean -C "$t/outside-work" add README
commit "$t/outside-work" fixture
git_clean -C "$t/outside-work" push -q "$t/outside.git" main
printf '[uploadpack]\nallowFilter = false\n' >"$t/hostile.gitconfig"
GIT_DIR="$t/outside.git" GIT_CONFIG_GLOBAL="$t/hostile.gitconfig" bash "$servers" start "$s1" "$ssh_port" "$http_port"
# shellcheck disable=SC1091
source "$s1/env"
[[ ${SSH_PORT:?missing fixture SSH port} == "$ssh_port" && ${HTTP_PORT:?missing fixture HTTP port} == "$http_port" ]]
[[ $HTTP_USER == gate && $POSTS == 12 ]]
listener "$s1" sshd "$ssh_port"
listener "$s1" http "$http_port"
wait_until grep -Fxq 'READY HTTPS' "$s1/http.log"
[[ $(stat -c %a "$s1") == 700 ]]
for f in "$s1/env" "$s1/http.pass" "$s1/pp_ed25519" "$s1/sshd/host_ed25519" "$s1/tls/server.key"; do
    [[ $(stat -c %a "$f") == 600 ]]
done
# shellcheck disable=SC2016
printf '#!/usr/bin/env bash\nexec head -n 1 -- "$HTTP_PASSWORD_FILE"\n' >"$t/askpass"
chmod 700 "$t/askpass"
https() {
    # Git/libcurl with GSSAPI can otherwise prefer Negotiate over Basic. The
    # device checks exercise JGit's own policy, not this CLI setting.
    timeout -k 5 45 env -i PATH="$PATH" HOME="$t/home" LC_ALL=C GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CEILING_DIRECTORIES="$t" GIT_TERMINAL_PROMPT=0 \
        GIT_ASKPASS="$t/askpass" HTTP_PASSWORD_FILE="${PASS_FILE:-$HTTP_PASSWORD_FILE}" git -C "$t/client" \
        -c http.proactiveAuth=basic -c http.followRedirects=false "$@"
}
tls_git() { https -c "http.sslCAInfo=$CA_PEM" "$@"; }
base="https://gate@127.0.0.1:$http_port"
site="$base/site.git"
read -r type key _ <"$s1/sshd/host_ed25519.pub"
printf '[127.0.0.1]:%s %s %s\n' "$ssh_port" "$type" "$key" >"$t/known"
hermetic=(-F /dev/null -o IdentityAgent=none -o IdentitiesOnly=yes -o BatchMode=yes -o PasswordAuthentication=no
    -o KbdInteractiveAuthentication=no -o "UserKnownHostsFile=$t/known" -o GlobalKnownHostsFile=/dev/null
    -o StrictHostKeyChecking=yes -o LogLevel=VERBOSE -o ConnectTimeout=5)
ssh_to() {
    local keyfile=$1; shift
    timeout -k 5 30 env -u SSH_AUTH_SOCK ssh "${hermetic[@]}" -i "$keyfile" -p "$ssh_port" "$GIT_USER@127.0.0.1" "$@"
}
ssh_git() {
    local keyfile=$1 ssh_command; shift
    printf -v ssh_command '%q ' ssh "${hermetic[@]}" -i "$keyfile"
    timeout -k 5 30 env -i PATH="$PATH" HOME="$t/home" LC_ALL=C GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CEILING_DIRECTORIES="$t" GIT_TERMINAL_PROMPT=0 \
        GIT_SSH_COMMAND="$ssh_command" git -C "$t/client" "$@"
}
ssh_site="ssh://$GIT_USER@127.0.0.1:$ssh_port$SRV/site.git"
# Run from a synthetic checkout with an inert local setting. Only an explicit
# fixture worktree should supply repository-local configuration to the clients.
git_clean -C "$t/outside-work" config fixture.caller visible
(
    cd -- "$t/outside-work"
    [[ $(git_clean -C "$t/outside-work" config --get fixture.caller) == visible ]]
    fail_status 1 git_clean config --get fixture.caller
    fail_status 1 tls_git config --get fixture.caller
    fail_status 1 ssh_git "$s1/pp_ed25519" config --get fixture.caller
)
ok

begin 2 'partial clone and fixture shape'
tls_git clone -q --bare --depth 1 --filter=blob:limit=102400 "$site" "$t/partial.git"
[[ $(git_clean -C "$t/partial.git" rev-list --objects --missing=print main | grep -c '^?') == 3 ]]
[[ $(git_clean -C "$t/partial.git" ls-tree --name-only main astro.config.mjs) == astro.config.mjs ]]
git_clean -C "$t/partial.git" show main:src/content/post/post-12.md >"$t/post"
grep -qx 'title: "Post 12"' "$t/post"
grep -qx 'publishDate: 2026-01-12T10:00:00Z' "$t/post"
[[ $(git_clean -C "$SRV/site.git" diff --name-only preview main) == src/content/post/post-12.md ]]
git_clean -C "$SRV/site.git" ls-tree -r --name-only main public/media/ >"$t/media"
mapfile -t images <"$t/media"
[[ ${#images[@]} == 3 ]]
for image in "${images[@]}"; do
    sha=${image##*/}; sha=${sha%.webp}
    [[ $sha =~ ^[a-f0-9]{64}$ && $image == "public/media/${sha:0:2}/${sha:2:2}/${sha:4:2}/$sha.webp" ]]
    [[ $(git_clean -C "$SRV/site.git" cat-file -s "main:$image") == 300000 ]]
    hash=$(git_clean -C "$SRV/site.git" show "main:$image" | sha256sum)
    [[ ${hash%% *} == "$sha" ]]
done
ok

begin 3 'wrong password'
printf 'synthetic wrong password\n' >"$t/wrong"
PASS_FILE="$t/wrong" fail_status 128 tls_git clone --bare --depth 1 --filter=blob:limit=102400 "$site" "$t/wrong.git" >"$t/out" 2>&1
grep -q 'Authentication failed' "$t/out"
ok

begin 4 'nofilter fallback'
tls_git clone -q --bare --depth 1 --filter=blob:limit=102400 "$base/nofilter.git" "$t/nofilter.git" 2>"$t/out"
grep -q 'filtering not recognized by server' "$t/out"
ok

begin 5 'authorized SSH clone and push'
ssh-keygen -q -t ed25519 -N '' -C device -f "$t/device"
bash "$servers" authorize "$s1" "$(<"$t/device.pub")"
ssh_git "$t/device" clone -q "$ssh_site" "$t/work" 2>"$t/out"
printf 'Synthetic SSH change\n' >"$t/work/ssh-change"
git_clean -C "$t/work" add ssh-change
commit "$t/work" 'SSH change'
ssh_git "$t/device" -C "$t/work" push -q origin main main:refs/heads/junk 2>"$t/out"
pp=$t/pp
printf '%s' "$PP_KEY" | base64 -d >"$pp"
ssh-keygen -q -p -P 'right horse' -N '' -f "$pp" >"$t/out"
ssh_git "$pp" ls-remote "$ssh_site" >"$t/refs" 2>"$t/out"
grep -q 'refs/heads/junk$' "$t/refs"
ok

begin 6 'ordinary SSH scope denials'
refs=$(git_clean -C "$t/outside.git" show-ref)
accepted=$(grep -c 'Accepted publickey' "$s1/sshd/sshd.log")
ln -s site.git "$SRV/link.git"
for original in id "git-upload-pack '$t/outside.git'" "git-receive-pack '$t/outside.git'" \
    "git-upload-pack '$SRV/link.git'" "git-upload-pack '$SRV/site.git' extra" "git-upload-pack '$SRV/../srv/site.git'"; do
    fail_status 1 ssh_to "$t/device" "$original" >"$t/stdout" 2>"$t/out"
    awk '/Authenticated to 127\.0\.0\.1/{auth=1} /wpisnik-gate: refused/{if(auth) ok=1} END{exit !ok}' "$t/out"
    ((accepted+=1))
    [[ $(grep -c 'Accepted publickey' "$s1/sshd/sshd.log") == "$accepted" ]]
done
fail_status 128 ssh_git "$t/device" ls-remote "ssh://$GIT_USER@127.0.0.1:$ssh_port$t/outside.git" >"$t/stdout" 2>"$t/out"
awk '/Authenticated to 127\.0\.0\.1/{auth=1} /wpisnik-gate: refused/{if(auth) ok=1} END{exit !ok}' "$t/out"
[[ $(grep -c 'Accepted publickey' "$s1/sshd/sshd.log") == "$((accepted+1))" ]]
[[ $(git_clean -C "$t/outside.git" show-ref) == "$refs" ]]
[[ $(git_clean -C "$t/outside.git" for-each-ref --format='%(refname)') == refs/heads/main ]]
ssh-keygen -q -t ed25519 -N '' -C unknown -f "$t/unknown"
fail_status 255 ssh_to "$t/unknown" id >"$t/stdout" 2>"$t/out"
grep -Fq 'Permission denied (publickey).' "$t/out"
no_match 'Authenticated to' "$t/out"
ok

begin 7 'public line validation'
keys=$s1/sshd/authorized_keys
cp -f "$keys" "$t/keys"
fail_status 1 bash "$servers" authorize "$s1" "command=\"sh\" $(<"$t/device.pub")"
fail_status 1 bash "$servers" authorize "$s1" "$(<"$t/device.pub")"$'\n'"$(<"$t/unknown.pub")"
cmp "$keys" "$t/keys"
ok

begin 8 'keys and trust material'
fingerprint=$(ssh-keygen -lf "$s1/sshd/host_ed25519.pub")
read -r _ fp _ <<< "$fingerprint"
[[ $fp == "$HOST_FP" ]]
printf '%s' "$PP_KEY" | base64 -d >"$t/locked"
[[ $(ssh-keygen -y -P 'right horse' -f "$t/locked") == "$PP_PUB" ]]
fail_status 255 ssh-keygen -y -P '' -f "$t/locked" >"$t/out" 2>&1
openssl verify -CAfile "$CA_PEM" "$s1/tls/server.pem" >"$t/out"
fail_status 2 openssl verify -CAfile "$OTHER_CA_PEM" "$s1/tls/server.pem" >"$t/out" 2>&1
ok

begin 9 'TLS trust and HTTP push framing'
tls_git ls-remote "$site" >"$t/refs"
fail_status 128 https ls-remote "$site" >"$t/stdout" 2>"$t/out"
grep -qi 'certificate' "$t/out"
fail_status 128 https -c "http.sslCAInfo=$OTHER_CA_PEM" ls-remote "$site" >"$t/stdout" 2>"$t/out"
grep -qi 'certificate' "$t/out"
openssl x509 -in "$s1/tls/server.pem" -noout -ext subjectAltName >"$t/out"
grep -Fq 'IP Address:127.0.0.1' "$t/out"
grep -Fq 'IP Address:10.0.2.2' "$t/out"
python3 -I - "$http_port" "$CA_PEM" "$HTTP_PASSWORD_FILE" <<'PY'
import base64, http.client, ssl, sys
from contextlib import closing
from pathlib import Path
port, cafile, password = sys.argv[1:]
with closing(http.client.HTTPSConnection('127.0.0.1', int(port), context=ssl.create_default_context(cafile=cafile), timeout=5)) as conn:
    conn.request('GET', '/site.git/info/refs?service=git-upload-pack')
    response = conn.getresponse()
    assert response.status == 401
    assert response.headers.get_all('WWW-Authenticate') == ['Negotiate', 'Basic realm="git"']
    response.read()
    token = base64.b64encode(b'gate:' + Path(password).read_bytes().strip()).decode('ascii')
    for path in ('/outside.git/info/refs?service=git-upload-pack', '/site.git/HEAD'):
        conn.request('GET', path, headers={'Authorization': 'Basic ' + token})
        response = conn.getresponse()
        assert response.status == 404
        response.read()
PY
tls_git clone -q "$site" "$t/http-work"
printf 'Synthetic HTTPS change\n' >"$t/http-work/http-change"
git_clean -C "$t/http-work" add http-change
commit "$t/http-work" small
tls_git -C "$t/http-work" push -q origin main:refs/heads/junk-http
remote_tip=$(git_clean -C "$SRV/site.git" rev-parse junk-http)
local_tip=$(git_clean -C "$t/http-work" rev-parse main)
[[ $remote_tip == "$local_tip" ]]
[[ $(grep -c 'POST /site.git/git-receive-pack 200 gate framing=length$' "$s1/http.log") == 1 ]]
no_match 'POST /site.git/git-receive-pack .*framing=chunked' "$s1/http.log"
head -c 300000 /dev/urandom >"$t/http-work/large"
git_clean -C "$t/http-work" add large
commit "$t/http-work" large
tls_git -C "$t/http-work" -c http.postBuffer=65536 push -q origin main:refs/heads/junk-http
remote_tip=$(git_clean -C "$SRV/site.git" rev-parse junk-http)
local_tip=$(git_clean -C "$t/http-work" rev-parse main)
[[ $remote_tip == "$local_tip" ]]
# Git can send a length-framed probe before the chunked request.
[[ $(grep -c 'POST /site.git/git-receive-pack 200 gate framing=chunked$' "$s1/http.log") == 1 ]]
ok

begin 10 reset
head -n 1 "$keys" >"$t/pp-key-line"
cp -f "$s1/pids/sshd" "$s1/pids/http" "$t"
git_clean -C "$SRV/nofilter.git" branch before-reset main
bash "$servers" reset "$s1"
[[ $(git_clean -C "$SRV/nofilter.git" for-each-ref --format='%(refname)') == $'refs/heads/main\nrefs/heads/preview' ]]
tls_git clone -q --bare --depth 1 --filter=blob:limit=102400 "$base/nofilter.git" "$t/after-reset.git" 2>"$t/out"
grep -q 'filtering not recognized by server' "$t/out"
[[ $(git_clean -C "$SRV/site.git" for-each-ref --format='%(refname)') == $'refs/heads/main\nrefs/heads/preview' ]]
tree_entry=$(git_clean -C "$SRV/site.git" ls-tree main -- ssh-change)
[[ -z $tree_entry ]]
fail_status 255 ssh_to "$t/device" "git-upload-pack '$SRV/site.git'" >"$t/stdout" 2>"$t/out"
grep -Fq 'Permission denied (publickey).' "$t/out"
no_match 'Authenticated to' "$t/out"
ssh_git "$pp" ls-remote "$ssh_site" >"$t/refs" 2>"$t/out"
[[ $(ssh-keygen -lf "$s1/sshd/host_ed25519.pub") == "$fingerprint" ]]
head -n 1 "$keys" >"$t/keys"
cmp "$t/pp-key-line" "$t/keys"
cmp "$s1/pids/sshd" "$t/sshd"
cmp "$s1/pids/http" "$t/http"
listener "$s1" sshd "$ssh_port"
listener "$s1" http "$http_port"
tls_git ls-remote "$site" >"$t/refs"
ok

begin 11 'startup failures and interruption'
pick_ports
p=${ports[0]} q=${ports[1]}
for service in sshd http; do
    new_state "failure-$service"
    WPISNIK_GS_FAIL_AFTER=$service fail_status 1 bash "$servers" start "$state" "$p" "$q" >"$t/fault-out" 2>"$t/fault-err"
    # The fault point is after listener ownership was verified. The durable
    # ECHILD acknowledgement covers the entire tree, not just its leader.
    grep -Fxq "wpisnik-servers: injected startup failure: $service" "$t/fault-err"
    verify_reaped "$state" sshd
    if [[ $service == http ]]; then verify_reaped "$state" http; fi
    empty_port "$p"
    empty_port "$q"
    stop_fixture "$state"
done
for service in sshd http; do
    new_state "registration-$service"
    WPISNIK_GS_FAIL_REGISTER=$service fail_status 1 bash "$servers" start "$state" "$p" "$q" >"$t/fault-out" 2>"$t/fault-err"
    grep -Fxq "wpisnik-servers: ownership registration failed: $service" "$t/fault-err"
    gate=$(<"$state/lifecycle/$service.ready")
    [[ $gate =~ ^[1-9][0-9]*\ [0-9]+$ ]]
    [[ $(<"$state/lifecycle/$service.registered") == unlaunched && ! -e $state/pids/$service ]]
    [[ $(<"$state/lifecycle/$service.reaped") == "$gate EOF" ]]
    records_gone "$gate"
    if [[ $service == http ]]; then verify_reaped "$state" sshd; fi
    empty_port "$p"
    empty_port "$q"
    stop_fixture "$state"
done
python3 -I -c 'import pathlib,socket,sys,time; s=socket.socket(); s.bind(("127.0.0.1",int(sys.argv[1]))); s.listen(); pathlib.Path(sys.argv[2]).touch(); time.sleep(60)' "$p" "$t/bound" &
bound=$!; remember "$bound"
wait_until test -f "$t/bound"
new_state busy
fail_status 1 bash "$servers" start "$state" "$p" "$q"
[[ ! -e $state/pids/sshd && ! -e $state/pids/http ]]
alive "$bound"
signal_record TERM "${helpers[-1]}"
await_helper "${helpers[-1]}"
empty_port "$p"
mkdir "$t/existing"
printf 'untouched\n' >"$t/existing/keep"
fail_status 1 bash "$servers" start "$t/existing" "$p" "$q"
[[ $(ls -A "$t/existing") == keep && $(<"$t/existing/keep") == untouched ]]
new_state interrupted
WPISNIK_GS_PAUSE_AFTER=sshd bash "$servers" start "$state" "$p" "$q" &
starting=$!; remember "$starting"
wait_until listener "$state" sshd "$p"
tree=$(proc_tree "$(<"$state/pids/sshd")")
mapfile -t records <<< "$tree"
[[ ${#records[@]} -ge 2 ]]
signal_record TERM "${helpers[-1]}"
await_helper "${helpers[-1]}"
rc=0; wait "$starting" || rc=$?
[[ $rc != 0 ]]
records_gone "${records[@]}"
verify_reaped "$state" sshd
empty_port "$p"
empty_port "$q"
stop_fixture "$state"
ok

begin 12 'foreign, stopped, and orphaned processes'
# A non-dumpable helper is still this UID even if procfs shows its
# directory owned by root. Keep an existing one across the baseline.
spawn_unreadable() {
    python3 -I -c '
import ctypes, sys, time
from pathlib import Path
if ctypes.CDLL(None).prctl(4, 0, 0, 0, 0) != 0:  # PR_SET_DUMPABLE
    sys.exit(1)
Path(sys.argv[1]).touch()
time.sleep(300)
' "$1" &
    unreadable=$!; remember "$unreadable"
    wait_until test -f "$1"
}
spawn_unreadable "$t/unreadable-existing"
preexisting=$unreadable
preexisting_record=${helpers[-1]}
new_state stale
bash "$servers" start "$state" "$p" "$q"
stop_fixture "$state"
baseline_status=0
grep -Fxq "$preexisting_record" "$state/proc-baseline" || baseline_status=$?
if [[ $baseline_status == 0 ]]; then
    tail -n 1 "$stop_attempt/stdout" | cmp -s - <(printf '%s\n' 'STOPPED fixture')
    spawn_unreadable "$t/unreadable-new"
    fail_status 1 bash "$servers" stop "$state" >"$t/out"
    grep -Fxq "LEFT process $unreadable: cwd unreadable" "$t/out"
    [[ -d $state ]]
    alive "$unreadable"
    signal_record TERM "${helpers[-1]}"
    await_helper "${helpers[-1]}"
else
    # Do not silently skip a broken baseline: directly confirm this host can
    # read the non-dumpable helper's cwd (e.g. it has CAP_SYS_PTRACE).
    [[ $baseline_status == 1 ]]
    readlink "/proc/$preexisting/cwd" >/dev/null
    printf '%s\n' 'note: non-dumpable helper cwd is readable on this host'
fi
# This identity is not in the baseline of s1, which remains live until check 13.
signal_record TERM "$preexisting_record"
await_helper "$preexisting_record"
(cd "$state" && exec sleep 300) &
resident=$!; remember "$resident"
resident_cwd() { local dir; dir=$(readlink "/proc/$resident/cwd") && [[ $dir == "$state" ]]; }
wait_until resident_cwd
fail_status 1 bash "$servers" stop "$state" >"$t/out"
grep -Fxq "LEFT process $resident: cwd under state" "$t/out"
alive "$resident"
signal_record TERM "${helpers[-1]}"
await_helper "${helpers[-1]}"
mv "$state/lifecycle/sshd.reaped" "$t/sshd.reaped"
fail_status 1 bash "$servers" stop "$state" >"$t/out"
grep -qx 'LEFT sshd' "$t/out"
[[ -f $state/pids/sshd ]]
mv "$t/sshd.reaped" "$state/lifecycle/sshd.reaped"
sleep 300 &
foreign=$!; remember "$foreign"
read -r _ ticks <"$state/pids/sshd"
if [[ "$foreign $ticks" == "${helpers[-1]}" ]]; then ticks=0; fi
printf '%s %s\n' "$foreign" "$ticks" >"$state/pids/sshd"
stop_fixture "$state"
grep -qx 'STALE sshd' "$stop_attempt/stdout"
alive "$foreign"
# Even a matching start time cannot make an unrelated process a supervisor.
printf '%s\n' "${helpers[-1]}" >"$state/pids/sshd"
stop_fixture "$state"
grep -qx 'STALE sshd' "$stop_attempt/stdout"
alive "$foreign"
mkdir -p "$t/unmarked/pids"
printf '%s\n' "${helpers[-1]}" >"$t/unmarked/pids/sshd"
fail_status 1 bash "$servers" stop "$t/unmarked"
alive "$foreign"
new_state stuck
bash "$servers" start "$state" "$p" "$q"
read -r frozen_pid _ <"$state/pids/sshd"
frozen_record=$(pid_record "$frozen_pid")
frozen+=("$frozen_record")
signal_record STOP "${frozen[-1]}"
cp -f "$state/pids/sshd" "$state/pids/http" "$t"
WPISNIK_GS_STOP_WAIT=3 fail_status 1 bash "$servers" stop "$state" >"$t/out"
grep -qx 'LEFT sshd' "$t/out"
cmp "$state/pids/sshd" "$t/sshd"
cmp "$state/pids/http" "$t/http"
signal_record CONT "${frozen[-1]}"
stop_fixture "$state"
python3 -I "$supervisor_code" "$t/sup.log" -- python3 -I -c '
from pathlib import Path
import subprocess, sys
child = subprocess.Popen(["sleep", "300"])
start = Path(f"/proc/{child.pid}/stat").read_text().rsplit(") ", 1)[1].split()[19]
Path(sys.argv[1]).write_text(f"{child.pid} {start}\n")
' "$t/orphan" &
orphan_supervisor=$!; remember "$orphan_supervisor"
wait_until test -s "$t/orphan"
orphan=$(<"$t/orphan")
for ((i=0; i<50; i++)); do
    rc=0; helper_gone "$orphan" || rc=$?
    if [[ $rc == 0 ]]; then break; fi
    [[ $rc == 1 ]] # Unknown is a failure, not an exited descendant.
    rc=0; helper_gone "${helpers[-1]}" || rc=$?
    if [[ $rc == 0 ]]; then helper_gone "$orphan"; break; fi
    [[ $rc == 1 ]]
    sleep 0.2
done
records_gone "$orphan"
await_helper "${helpers[-1]}"
fail_status 1 wait "$orphan_supervisor"
grep -qx 'LEADER-EXIT 0' "$t/sup.log"
ok

begin 13 'stop closes live sessions'
mkfifo "$t/input"
# Separate children rather than an anonymous pipeline, so cleanup can identify both.
sleep 60 >"$t/input" &
keeper=$!; remember "$keeper"
keeper_record=${helpers[-1]}
env -u SSH_AUTH_SOCK ssh "${hermetic[@]}" -i "$pp" -p "$ssh_port" "$GIT_USER@127.0.0.1" \
    "git-upload-pack '$SRV/site.git'" <"$t/input" >"$t/adv" 2>"$t/ssh-held" &
ssh_client=$!; remember "$ssh_client"
ssh_client_record=${helpers[-1]}
flush_received() { local last; last=$(tail -c 4 "$t/adv" 2>/dev/null) && [[ $last == 0000 ]]; }
wait_until flush_received
start_stop_attempt "$s1"
live_attempt=$stop_attempt
live_rc=0
python3 -I - "$CA_PEM" "$HTTP_PASSWORD_FILE" "$http_port" "$s1" "$servers" "$supervisor_code" "$live_attempt" "$ssh_client_record" <<'PY' || live_rc=$?
import base64, runpy, socket, ssl, subprocess, sys, time
from pathlib import Path

ca, pw, port, state_dir, servers, supervisor, work, ssh_record = sys.argv[1:]
state, temp = Path(state_dir), Path(work)
proc = runpy.run_path(supervisor)
ssh_pid, ssh_start = ssh_record.split()


def remaining(deadline):
    left = deadline - time.monotonic()
    if left <= 0:
        raise TimeoutError('live-session deadline expired')
    return left


ctx = ssl.create_default_context(cafile=ca)
with ctx.wrap_socket(socket.create_connection(('127.0.0.1', int(port)), timeout=5), server_hostname='127.0.0.1') as tls:
    token = base64.b64encode(b'gate:' + Path(pw).read_bytes().strip())
    # Only complete records appended after this request starts can acknowledge it.
    with (state / 'http.log').open('rb') as log:
        cursor = log.seek(0, 2)
        tls.sendall(b'POST /site.git/git-upload-pack HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Basic ' + token +
                    b'\r\nContent-Type: application/x-git-upload-pack-request\r\nContent-Length: 8\r\n\r\n0000')
        barrier = f'BODY-READ /site.git/git-upload-pack peer-port={tls.getsockname()[1]}'.encode()
        ready_deadline = time.monotonic() + 5
        while True:
            log.seek(cursor)
            if barrier in log.read().split(b'\n')[:-1]:
                break
            time.sleep(min(0.05, remaining(ready_deadline)))

    records = []
    for service in ('sshd', 'http'):
        pid, start = (state / 'pids' / service).read_text().split()
        assert not proc['gone'](pid, start), f'{service} supervisor is not live'
        children = list(proc['descendants'](int(pid)))
        records += [(pid, start), *children]
        if service == 'sshd':
            for child, ticks in children:
                args = Path(f'/proc/{child}/cmdline').read_bytes().split(b'\0')
                exe = args[0].rsplit(b'/', 1)[-1]
                if (exe == b'git-upload-pack' or (exe == b'git' and args[1:2] == [b'upload-pack'])) and not proc['gone'](child, ticks):
                    break
            else:
                raise AssertionError('no live SSH upload-pack below its supervisor')

    # The authenticated handler consumed body data. Neither client may have
    # already closed; read readiness alone is not proof of a live TLS peer.
    tls.settimeout(min(0.2, remaining(ready_deadline)))
    try:
        tls.recv(1)
    except TimeoutError:
        pass
    else:
        raise AssertionError('HTTP answered or closed before stop began')
    remaining(ready_deadline)
    assert not proc['gone'](ssh_pid, ssh_start), 'SSH client closed before stop began'

    # One budget covers stop itself and both existing connections closing.
    deadline = time.monotonic() + 10
    with (temp / 'stdout').open('wb') as transcript:
        stop = subprocess.Popen(['bash', servers, 'stop', state_dir], stdout=transcript)
    try:
        tls.settimeout(remaining(deadline))
        try:
            assert tls.recv(1) == b'', 'HTTP answered instead of closing during stop'
        except (ConnectionResetError, ssl.SSLEOFError):
            pass
        while not proc['gone'](ssh_pid, ssh_start):
            time.sleep(min(0.05, remaining(deadline)))
        stop.wait(timeout=remaining(deadline))
        remaining(deadline)
    finally:
        if stop.poll() is None:
            # Only the stop client is ours to interrupt. The EXIT trap separately
            # verifies the fixture supervisors before it may remove their state.
            stop.kill()
            stop.wait(timeout=2)
        (temp / 'status').write_text(str(stop.returncode))
    for pid, start in records:
        assert proc['gone'](pid, start), f'fixture process still live: {pid}'
PY
if [[ -f $live_attempt/stdout ]]; then
    live_status=unknown
    if [[ -f $live_attempt/status ]]; then live_status=$(<"$live_attempt/status"); fi
    report_stop "$s1" "$live_status" "$live_attempt/stdout"
else
    false
fi
[[ $live_rc == 0 ]]
touch "$live_attempt/forwarded"
verify_reaped "$s1" sshd http
signal_record TERM "$keeper_record"
empty_port "$ssh_port"
empty_port "$http_port"
[[ -d $s1 ]]
ok
