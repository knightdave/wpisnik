# shellcheck shell=bash
# The real fixture servers, on this private network: whom they let in, and whose processes they leave alone.
# The other groups use a stand-in for them. Sourced variables come from the runner and from the servers' env file.
# shellcheck disable=SC2154
gate_selftest_ready || exit 99
check=34
servers=$here/git-servers.sh state=$t/real-servers log=$t/real-servers.log
# A command that must fail, and say why.
refused() {
    local label=$1 reason=$2 rc=0
    shift 2
    "$@" >"$log" 2>&1 </dev/null || rc=$?
    [[ $rc != 0 ]] && grep -q -- "$reason" "$log" || fail_case "$label (exit $rc)"
}
"$servers" start "$state" 18711 18712 >"$log" 2>&1 || { cat "$log"; fail_case 'servers did not start'; }
# shellcheck disable=SC1091
source "$state/env"

ssh-keygen -q -t ed25519 -N '' -C device -f "$t/device"
ssh-keygen -q -t ed25519 -N '' -C stranger -f "$t/stranger"
device=$(<"$t/device.pub") keys=$state/sshd/authorized_keys
cp -- "$keys" "$t/keys"
refused 'key line with an option' 'invalid public key line' "$servers" authorize "$state" "command=\"sh\" $device"
refused 'two key lines' 'invalid public key line' "$servers" authorize "$state" "$device"$'\n'"$(<"$t/stranger.pub")"
cmp -s "$keys" "$t/keys" || fail_case 'a refused key line changed the authorized keys'
"$servers" authorize "$state" "$device" >"$log" 2>&1 || fail_case 'authorize'

read -r type key _ <"$state/sshd/host_ed25519.pub"
printf '[127.0.0.1]:%s %s %s\n' "$SSH_PORT" "$type" "$key" >"$t/known"
as() { # <key> <remote command>
    timeout -k 5 20 ssh -F /dev/null -o IdentityAgent=none -o IdentitiesOnly=yes -o BatchMode=yes -o ConnectTimeout=5 \
        -o StrictHostKeyChecking=yes -o "UserKnownHostsFile=$t/known" -o GlobalKnownHostsFile=/dev/null \
        -i "$t/$1" -p "$SSH_PORT" "$GIT_USER@127.0.0.1" "$2"
}
as device "git-upload-pack '$SRV/site.git'" </dev/null >"$t/refs" 2>"$log" || : # it waits for a request
grep -aq refs/heads/main "$t/refs" || fail_case 'the device cannot read its site'
git init -q --bare "$t/outside.git"
ln -s site.git "$SRV/link.git"
for command in id "git-upload-pack '$t/outside.git'" "git-receive-pack '$t/outside.git'" "git-upload-pack '$SRV/link.git'" \
    "git-upload-pack '$SRV/site.git' extra" "git-upload-pack '$SRV/../srv/site.git'"; do
    refused "SSH command $command" 'wpisnik-gate: refused' as device "$command"
done
refused 'an unknown key' 'Permission denied' as stranger "git-upload-pack '$SRV/site.git'"

tls() { timeout -k 5 20 openssl s_client -connect "127.0.0.1:$HTTP_PORT" -verify_return_error -CAfile "$1"; }
tls "$CA_PEM" </dev/null >"$log" 2>&1 || fail_case 'the right authority is not trusted'
refused 'another authority' 'verify error' tls "$OTHER_CA_PEM"

# Stopping reports a process that works in the state directory. It never ends one it did not start.
# Outside a container it can also report unrelated new processes of this account, so look at the lines about ours.
stopped() {
    "$servers" stop "$state" >"$log" 2>&1 || :
    ! grep -qE '^LEFT (sshd|http|port)|cwd under state|^LEFT state' "$log"
}
bash -c 'cd -- "$1" && exec sleep 300' bash "$state" &
resident=$!
until [[ $(readlink "/proc/$resident/cwd") == "$state" ]]; do sleep .05; done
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
finish_check
