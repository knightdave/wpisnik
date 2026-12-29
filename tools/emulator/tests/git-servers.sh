# shellcheck shell=bash
if ! declare -F gate_selftest_ready >/dev/null || ! gate_selftest_ready; then
    printf '%s\n' 'Use run-device-gate-selftest.sh to run the gate tests.' >&2
    if (return 0 2>/dev/null); then return 2; fi
    exit 2
fi

# The real fixture servers, on this private network: whom they let in, and whose processes they leave alone.
# The other groups use a stand-in for them. Sourced variables come from the runner and from the servers' env file.
# shellcheck disable=SC2154
check=34
servers=$here/git-servers.sh own=$t/real-servers
state=$own/state log=$own/log
mkdir "$own"
# The real ss, ssh and stat, not the stand-ins of the other groups.
stand_ins=$PATH
PATH=${PATH#"$fakes":}
# A command that must fail, and say why.
refused() {
    local label=$1 reason=$2 rc=0
    shift 2
    "$@" >"$log" 2>&1 </dev/null || rc=$?
    [[ $rc != 0 ]] && grep -q -- "$reason" "$log" || fail_case "$label (exit $rc)"
}
# Outside a container nothing else would stop them if this group ends early.
trap '"$servers" stop "$state" >/dev/null 2>&1 || :; find "$t" -depth -delete' EXIT
if ! "$servers" start "$state" 18711 18712 >"$log" 2>&1; then
    cat "$log"
    fail_case 'servers did not start'
    PATH=$stand_ins
    finish_check
    return 0
fi
# shellcheck disable=SC1091
source "$state/env"

ssh-keygen -q -t ed25519 -N '' -C device -f "$own/device"
ssh-keygen -q -t ed25519 -N '' -C stranger -f "$own/stranger"
device=$(<"$own/device.pub") keys=$state/sshd/authorized_keys
cp -- "$keys" "$own/keys"
refused 'key line with an option' 'invalid public key line' "$servers" authorize "$state" "command=\"sh\" $device"
refused 'two key lines' 'invalid public key line' "$servers" authorize "$state" "$device"$'\n'"$(<"$own/stranger.pub")"
cmp -s "$keys" "$own/keys" || fail_case 'a refused key line changed the authorized keys'
"$servers" authorize "$state" "$device" >"$log" 2>&1 || fail_case 'authorize'

read -r type key _ <"$state/sshd/host_ed25519.pub"
printf '[127.0.0.1]:%s %s %s\n' "$SSH_PORT" "$type" "$key" >"$own/known"
as() { # <key> <remote command>
    timeout -k 5 20 ssh -F /dev/null -o IdentityAgent=none -o IdentitiesOnly=yes -o BatchMode=yes -o ConnectTimeout=5 \
        -o StrictHostKeyChecking=yes -o "UserKnownHostsFile=$own/known" -o GlobalKnownHostsFile=/dev/null \
        -i "$own/$1" -p "$SSH_PORT" "$GIT_USER@127.0.0.1" "$2"
}
as device "git-upload-pack '$SRV/site.git'" </dev/null >"$own/refs" 2>"$log" || : # it waits for a request
grep -aq refs/heads/main "$own/refs" || fail_case 'the device cannot read its site'
git init -q --bare "$own/outside.git"
ln -s site.git "$SRV/link.git"
for command in id "git-upload-pack '$own/outside.git'" "git-receive-pack '$own/outside.git'" "git-upload-pack '$SRV/link.git'" \
    "git-upload-pack '$SRV/site.git' extra" "git-upload-pack '$SRV/../srv/site.git'"; do
    refused "SSH command $command" 'wpisnik-gate: refused' as device "$command"
done
refused 'an unknown key' 'Permission denied' as stranger "git-upload-pack '$SRV/site.git'"

tls() { timeout -k 5 20 openssl s_client -connect "127.0.0.1:$HTTP_PORT" -verify_return_error -CAfile "$1"; }
tls "$CA_PEM" </dev/null >"$log" 2>&1 || fail_case 'the right authority is not trusted'
refused 'another authority' 'verify error' tls "$OTHER_CA_PEM"
refused 'HTTPS without the password' 'Authentication failed' env GIT_ASKPASS=true timeout -k 5 20 \
    git -c "http.sslCAInfo=$CA_PEM" ls-remote "https://127.0.0.1:$HTTP_PORT/site.git"

# Stopping reports a process that works in the state directory. It never ends one it did not start.
# Outside a container it can also report unrelated new processes of this account, so look at the lines about ours.
stopped() {
    "$servers" stop "$state" >"$log" 2>&1 || :
    ! grep -qE '^LEFT (sshd|http|port)|cwd under state|^LEFT state' "$log"
}
bash -c 'cd -- "$1" && exec sleep 300' bash "$state" &
resident=$!
for ((i = 0; i < 100; i++)); do
    if [[ $(readlink "/proc/$resident/cwd") == "$(realpath "$state")" ]]; then break; fi
    sleep .05
done
refused 'a process in the state directory' "LEFT process $resident: cwd under state" "$servers" stop "$state"
kill -0 "$resident" 2>/dev/null || fail_case 'stop ended a process it did not start'
kill "$resident"; wait "$resident" || :
stopped || fail_case 'stop left a server or a port'
# A reused process id, as if the records of a finished server named another program.
sleep 300 &
foreign=$!
read -r -a fields <"/proc/$foreign/stat"
printf '%s %s\n' "$foreign" "${fields[21]}" | tee "$state/lifecycle/sshd.registered" >"$state/pids/sshd"
refused 'a reused process id' '^LEFT sshd' "$servers" stop "$state"
kill -0 "$foreign" 2>/dev/null || fail_case 'stop ended the program behind a reused process id'
kill "$foreign"; wait "$foreign" || :
# A new process whose folder cannot be read: a login session is not ours. A child of ours, an orphan
# and one whose parent is gone can be.
python3 -IB - "$here/supervise.py" "$own" <<'PY' || fail_case 'unreadable new processes'
import contextlib, importlib.util, io, os, pathlib, sys

spec = importlib.util.spec_from_file_location('supervise', sys.argv[1])
checks = importlib.util.module_from_spec(spec)
spec.loader.exec_module(checks)
own = pathlib.Path(sys.argv[2])
checks.PROC, checks.require_unfiltered_proc = own / 'proc', lambda: None
baseline = own / 'baseline'
baseline.touch()


def process(pid, parent, uid):
    # No cwd link here: reading one fails, as it does for a process that hides it.
    entry = checks.PROC / str(pid)
    (entry / 'task' / str(pid)).mkdir(parents=True)
    (entry / 'stat').write_text(f'{pid} (x) S {parent} ' + '0 ' * 17 + f'{pid}\n')
    (entry / 'status').write_text(f'Uid:\t{uid}\t{uid}\t{uid}\t{uid}\n')


me = os.getuid()
process(1, 0, me + 1)
process(20, 1, me + 1)
for pid, parent, status in ((21, 20, 3), (31, 1, 1), (32, 21, 1), (33, 99, 1)):
    process(pid, parent, me)
    out = io.StringIO()
    with contextlib.redirect_stdout(out):
        assert checks.cwd_checks('/state', baseline, snapshot=False) == status, pid
    assert (f'LEFT process {pid}: cwd unreadable' in out.getvalue()) == (status == 1), out.getvalue()
PY
PATH=$stand_ins
finish_check
