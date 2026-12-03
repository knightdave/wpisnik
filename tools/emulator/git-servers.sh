#!/usr/bin/env bash

# Lifecycle helpers from Apofis tools/emulator/run-e2e.sh, with the polling
# commands bounded here as well. Unlike stop_pid, only the subreaper may KILL.
# Every stop and check command runs under bounded: TERM after <seconds>, KILL 5 s later. Nothing can hang.
bounded() { local t=$1; shift; timeout -k 5 "$t" "$@"; }
# True while process $1 exists and is not a zombie.
alive() { local s; s=$(bounded 2 sed 's/.*) //' "/proc/$1/stat" 2>/dev/null) || return 1; [ "${s%% *}" != Z ]; }
# wait_gone <seconds> <test command...>: polls until the test fails (the thing is gone); bounded.
wait_gone() { local n=$(($1 * 2)); shift; while [ "$n" -gt 0 ]; do "$@" || return 0; bounded 1 sleep 0.5 || return 1; n=$((n - 1)); done; ! "$@"; }
# Removes a directory tree without rm -rf: files with rm -f, then the emptied directories with rmdir, deepest first.
remove_tree() {
    [ -e "$1" ] || return 0
    chmod -R u+w -- "$1" 2>/dev/null
    find "$1" -depth ! -type d -exec rm -f -- {} + 2>/dev/null
    find "$1" -depth -type d -exec rmdir -- {} + 2>/dev/null
    [ ! -e "$1" ]
}

die() { printf 'wpisnik-servers: %s\n' "$1" >&2; exit 1; }
port_ok() { [[ $1 =~ ^[1-9][0-9]{0,4}$ ]] && (( $1 <= 65535 )); }
path_ok() { local LC_ALL=C; [[ $1 =~ ^/[A-Za-z0-9._/\ -]+$ ]]; }
free_port() { local o; o=$(bounded 4 ss -Hltn "sport = :$1") && [[ -z $o ]]; }

login_name() {
    local login LC_ALL=C
    login=$(bounded 4 id -un) && [[ $login =~ ^[A-Za-z0-9._-]+$ && $login != -* ]] || return 1
    printf '%s\n' "$login"
}

sshd_config_text() {
    local s=$1 port=$2 login bash_path realpath_path env_path
    path_ok "$s" && port_ok "$port" || return 1
    login=$(login_name) || return 1
    bash_path=$(type -P bash) && realpath_path=$(type -P realpath) && env_path=$(type -P env) || return 1
    path_ok "$bash_path" && path_ok "$realpath_path" && path_ok "$env_path" || return 1
    # sshd gives a login shell its own default PATH, which on NixOS need not
    # include bash or coreutils. Only the gate uses this PATH, not its Git child.
    printf '%s\n' \
        'AddressFamily inet' 'ListenAddress 127.0.0.1' "Port $port" \
        "HostKey \"$s/sshd/host_ed25519\"" "PidFile \"$s/sshd/sshd.pid\"" \
        "AuthorizedKeysFile \"$s/sshd/authorized_keys\"" "AllowUsers $login" \
        'PasswordAuthentication no' 'KbdInteractiveAuthentication no' 'AuthenticationMethods publickey' \
        'UsePAM no' 'StrictModes no' 'AcceptEnv GIT_PROTOCOL' 'PermitUserEnvironment no' \
        "SetEnv \"PATH=${bash_path%/*}:${realpath_path%/*}:${env_path%/*}\"" \
        'DisableForwarding yes' 'PermitTTY no' 'PermitUserRC no' 'PrintMotd no' 'LogLevel VERBOSE'
}

public_line_ok() {
    local LC_ALL=C
    local pattern='^ssh-ed25519 [A-Za-z0-9+/]+={0,2}( [A-Za-z0-9@._-]+)?$'
    [[ $1 =~ $pattern ]]
}

authorize_line() {
    path_ok "$1" && public_line_ok "$2" || return 1
    # Single quotes belong to the forced command (interpreted by the user's
    # shell); the outer double quotes belong to the authorized_keys option.
    if [[ $1 == *' '* ]]; then
        printf 'restrict,command="\x27%s/sshd/git-ssh-gate\x27" %s\n' "$1" "$2"
    else
        printf 'restrict,command="%s/sshd/git-ssh-gate" %s\n' "$1" "$2"
    fi
}

private_file() { [[ -f $1 && ! -L $1 && -O $1 ]]; }
private_dir() { [[ -d $1 && ! -L $1 && -O $1 ]]; }

open_state() {
    local input=$1 mode inode marker
    input=${input%/}
    private_dir "$input" || die 'not an owned state directory'
    s=$(bounded 4 realpath -e -- "$input")
    if ! path_ok "$s" || ! private_file "$s/.wpisnik-servers" || ! private_file "$s/lock"; then
        die 'missing state marker'
    fi
    mode=$(bounded 4 stat -c %a -- "$s")
    inode=$(bounded 4 stat -c '%d:%i' -- "$s")
    IFS= read -r marker <"$s/.wpisnik-servers" || die 'unreadable state marker'
    [[ $mode == 700 && $marker == "wpisnik-servers $inode" ]] || die 'invalid state marker'
    exec {lock_fd}<>"$s/lock"
    bounded 5 flock -w 4 "$lock_fd" || die 'state busy'
}

read_ports() {
    local extra
    private_file "$s/ports" && read -r ssh_port http_port extra <"$s/ports" && [[ -z $extra ]] &&
        port_ok "$ssh_port" && port_ok "$http_port" && [[ $ssh_port != "$http_port" ]]
}

proc_stat() {
    local raw
    IFS= read -r raw 2>/dev/null <"/proc/$1/stat" || return 1
    read -ra proc_fields <<< "${raw##*) }"
    [[ ${proc_fields[19]:-} =~ ^[0-9]+$ ]]
}

still_running() {
    local -a proc_fields
    # An uninspectable but still-present PID cannot prove the supervisor gone.
    if ! proc_stat "$1"; then [[ -d /proc/$1 ]]; return; fi
    [[ ${proc_fields[19]} == "$2" && ${proc_fields[0]} != Z ]]
}

stop_one() {
    local service=$1 record pid start extra log rc=0
    local -a identity=()
    record=$s/pids/$service
    if [[ ! -e $record && ! -L $record && -z ${spawned_pid[$service]:-} ]]; then return 0; fi
    if [[ -n ${spawned_pid[$service]:-} ]]; then
        pid=${spawned_pid[$service]}
        start=${spawned_start[$service]}
    elif private_file "$record" && read -r pid start extra <"$record" && [[ -z $extra ]]; then
        log=$s/http-supervise.log
        if [[ $service == sshd ]]; then log=$s/sshd/supervise.log; fi
        identity=("$s/supervise.py" "$log")
    else
        printf 'LEFT %s\n' "$service"
        return 1
    fi
    if [[ ! $pid =~ ^[1-9][0-9]*$ || ! $start =~ ^[0-9]+$ ]]; then
        printf 'LEFT %s\n' "$service"
        return 1
    fi
    # No broad kill, no process-group assumption, and no KILL to the subreaper.
    process_check --term "$pid" "$start" "${identity[@]}" || rc=$?
    case $rc in
        0) if wait_gone "$stop_wait" still_running "$pid" "$start"; then return 0; fi ;;
        3) printf 'STALE %s\n' "$service"; return 0 ;;
    esac
    printf 'LEFT %s\n' "$service"
    return 1
}

process_check() { bounded 5 python3 -I "$here/supervise.py" "$@"; }

stop_all() {
    local service failed=0 p
    for service in sshd http; do stop_one "$service" || failed=1; done
    if ! private_file "$s/proc-baseline" || ! process_check --cwd-check "$s" "$s/proc-baseline"; then
        printf 'LEFT cwd-check\n'
        failed=1
    fi
    for p in "$ssh_port" "$http_port"; do
        if ! free_port "$p"; then printf 'LEFT port %s\n' "$p"; failed=1; fi
    done
    if (( failed )); then return 1; fi
    printf 'STOPPED\n'
}

partial_cleanup() {
    trap - EXIT
    trap '' TERM HUP INT
    stop_all || : # Leave the state and diagnostics intact if anything is uncertain.
    exit 1
}

listener_is_child() {
    local service=$1 port=$2 out address owner pid start
    local -a proc_fields
    local one_owner='^users:\(\("[^"]+",pid=([0-9]+),fd=[0-9]+\)\)$'
    out=$(bounded 3 ss -Hltnp "sport = :$port") || return 1
    [[ -n $out && $out != *$'\n'* ]] || return 1
    read -r _ _ _ address _ owner <<< "$out"
    [[ $address == "127.0.0.1:$port" && $owner =~ $one_owner ]] || return 1
    owner=${BASH_REMATCH[1]}
    pid=${spawned_pid[$service]} start=${spawned_start[$service]}
    proc_stat "$pid" && [[ ${proc_fields[19]} == "$start" && ${proc_fields[0]} != Z ]] &&
        process_check --child "$owner" "$pid"
}

check_interrupt() { (( interrupted == 0 )) || die 'startup interrupted'; }

spawn() {
    local service=$1 log=$2 child_log=$3 pid
    local -a proc_fields
    shift 3
    (
        exec {lock_fd}>&-
        cd -- "$s"
        # Do not put a timeout wrapper above the subreaper. The parent records
        # this exec's PID; no job control means setsid need not fork.
        exec setsid env -i PATH="$PATH" HOME="$s/home" LC_ALL=C python3 -I "$s/supervise.py" "$log" -- "$@"
    ) </dev/null >"$child_log" 2>&1 &
    pid=$!
    proc_stat "$pid" || die 'supervisor did not start'
    spawned_pid[$service]=$pid spawned_start[$service]=${proc_fields[19]}
    printf '%s %s\n' "$pid" "${proc_fields[19]}" >"$s/pids/$service"
    check_interrupt
    if [[ ${WPISNIK_GS_FAIL_AFTER:-} == "$service" ]]; then die 'injected startup failure'; fi
    if [[ $service == sshd && ${WPISNIK_GS_PAUSE_AFTER:-} == sshd ]]; then
        local i
        for ((i=0; i<300; i++)); do bounded 2 sleep 0.1; check_interrupt; done
    fi
}

tls_material() {
    local d=$s/tls
    local -a openssl=(env -i "PATH=$PATH" "HOME=$s/home" LC_ALL=C openssl)
    bounded 10 "${openssl[@]}" req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes \
        -subj '/CN=Wpisnik Fixture CA' -days 2 -addext 'basicConstraints=critical,CA:TRUE' \
        -addext 'keyUsage=critical,keyCertSign,cRLSign' -addext 'subjectKeyIdentifier=hash' \
        -keyout "$d/ca.key" -out "$d/ca.pem" || return 1
    bounded 10 "${openssl[@]}" req -new -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes \
        -subj '/CN=Wpisnik Fixture' -keyout "$d/server.key" -out "$d/server.csr" || return 1
    printf '%s\n' 'subjectAltName=IP:127.0.0.1,IP:10.0.2.2' 'extendedKeyUsage=serverAuth' \
        'basicConstraints=critical,CA:FALSE' 'keyUsage=critical,digitalSignature' \
        'subjectKeyIdentifier=hash' 'authorityKeyIdentifier=keyid,issuer' >"$d/server.ext" || return 1
    bounded 10 "${openssl[@]}" x509 -req -in "$d/server.csr" -CA "$d/ca.pem" -CAkey "$d/ca.key" -CAcreateserial \
        -days 2 -extfile "$d/server.ext" -out "$d/server.pem" || return 1
    bounded 5 rm -f -- "$d/ca.key" "$d/ca.srl" "$d/server.csr" "$d/server.ext" || return 1
    bounded 10 "${openssl[@]}" req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes \
        -subj '/CN=Wpisnik Unrelated Fixture CA' -days 2 -addext 'basicConstraints=critical,CA:TRUE' \
        -addext 'keyUsage=critical,keyCertSign,cRLSign' -addext 'subjectKeyIdentifier=hash' \
        -keyout "$d/other-ca.key" -out "$d/other-ca.pem" || return 1
    bounded 5 rm -f -- "$d/other-ca.key"
}

write_env() {
    local fingerprint fp pp_line pp_blob
    fingerprint=$(bounded 5 ssh-keygen -lf "$s/sshd/host_ed25519.pub")
    read -r _ fp _ <<< "$fingerprint"
    [[ $fp == SHA256:* ]] || die 'could not read host fingerprint'
    IFS= read -r pp_line <"$s/pp_ed25519.pub"
    pp_blob=$(bounded 5 base64 -w0 -- "$s/pp_ed25519")
    printf '%s=%q\n' SSH_PORT "$ssh_port" HTTP_PORT "$http_port" HTTP_USER gate HTTP_PASSWORD_FILE "$s/http.pass" \
        HOST_FP "$fp" SRV "$s/srv" POSTS 12 GIT_USER "$login" CA_PEM "$s/tls/ca.pem" \
        OTHER_CA_PEM "$s/tls/other-ca.pem" PP_KEY "$pp_blob" PP_PUB "${pp_line% }" >"$s/env"
}

start_servers() {
    local input=$1 ssh_port=$2 http_port=$3 login sshd git inode pp_line deadline
    local interrupted=0
    input=${input%/}
    [[ -n $input && ! -e $input && ! -L $input ]] || die 'state directory already exists'
    s=$(bounded 5 realpath -m -- "$input")
    path_ok "$s" && [[ -d ${s%/*}/ && ! -e $s && ! -L $s ]] || die 'invalid state path'
    port_ok "$ssh_port" && port_ok "$http_port" && [[ $ssh_port != "$http_port" ]] || die 'invalid ports'
    if ! free_port "$ssh_port" || ! free_port "$http_port"; then die 'port not verified free'; fi
    login=$(login_name) || die 'invalid host login'
    sshd=$(type -P sshd) && git=$(type -P git) && [[ $sshd == /* && $git == /* ]] || die 'sshd or git unavailable'
    bounded 5 mkdir -m 700 -- "$s"
    inode=$(bounded 4 stat -c '%d:%i' -- "$s")
    exec {lock_fd}>"$s/lock"
    bounded 5 flock -w 4 "$lock_fd" || die 'state busy'
    printf '%s %s\n' "$ssh_port" "$http_port" >"$s/ports"
    process_check --cwd-snapshot "$s" >"$s/proc-baseline" || die 'could not inspect /proc'
    printf 'wpisnik-servers %s\n' "$inode" >"$s/.wpisnik-servers"
    bounded 5 mkdir -- "$s/home" "$s/sshd" "$s/tls" "$s/pids"
    bounded 5 python3 -I -c 'import secrets,string; print("".join(secrets.choice(string.ascii_letters+string.digits) for _ in range(20)))' >"$s/http.pass"
    bounded 40 "$here/mkrepo.sh" "$s/srv"
    bounded 5 realpath -e -- "$s/srv/site.git" "$s/srv/nofilter.git" >"$s/sshd/allowed"
    bounded 5 chmod 400 -- "$s/sshd/allowed"
    bounded 5 install -m 500 -- "$here/git-ssh-gate.sh" "$s/sshd/git-ssh-gate"
    printf '%s\n' "$git" >"$s/sshd/git-path"
    bounded 5 install -m 500 -- "$here/supervise.py" "$s/supervise.py"
    bounded 5 install -m 500 -- "$here/git-http.py" "$s/git-http.py"
    tls_material >/dev/null 2>&1 || die 'TLS fixture generation failed'
    bounded 10 ssh-keygen -q -t ed25519 -N 'right horse' -C '' -f "$s/pp_ed25519"
    bounded 10 ssh-keygen -q -t ed25519 -N '' -C '' -f "$s/sshd/host_ed25519"
    sshd_config_text "$s" "$ssh_port" >"$s/sshd/sshd_config" || die 'invalid sshd configuration'
    IFS= read -r pp_line <"$s/pp_ed25519.pub"
    # ssh-keygen appends a blank comment field on some versions.
    pp_line=${pp_line% }
    authorize_line "$s" "$pp_line" >"$s/sshd/authorized_keys"
    printf '# device keys\n' >>"$s/sshd/authorized_keys"

    trap partial_cleanup EXIT
    # Finish recording an in-flight spawn before EXIT is allowed to stop it.
    trap 'interrupted=1' TERM HUP INT
    spawn sshd "$s/sshd/supervise.log" "$s/sshd/sshd.log" "$sshd" -D -e -f "$s/sshd/sshd_config"
    spawn http "$s/http-supervise.log" "$s/http-error.log" python3 -I "$s/git-http.py" \
        "$s/srv" "$http_port" gate "$s/http.pass" "$s/tls" "$s/home"
    deadline=$((SECONDS + 10))
    until listener_is_child sshd "$ssh_port" && listener_is_child http "$http_port"; do
        check_interrupt
        if (( SECONDS >= deadline )) || ! still_running "${spawned_pid[sshd]}" "${spawned_start[sshd]}" ||
            ! still_running "${spawned_pid[http]}" "${spawned_start[http]}"; then
            die 'listeners did not become ready'
        fi
        bounded 2 sleep 0.1
    done
    (( SECONDS <= deadline )) || die 'listeners did not become ready'
    check_interrupt
    write_env
    # Commit the startup only after checking interrupts, with no gap in which
    # the shell can die after dropping cleanup but before returning success.
    trap '' TERM HUP INT
    check_interrupt
    trap - EXIT
}

authorize_device() {
    if ! private_dir "$s/sshd" || ! private_file "$s/sshd/authorized_keys"; then die 'missing authorized keys'; fi
    public_line_ok "$1" || die 'invalid public key line'
    authorize_line "$s" "$1" >>"$s/sshd/authorized_keys"
}

reset_servers() {
    local keys=$s/sshd/authorized_keys pending=$s/sshd/authorized_keys.new first marker path interrupted=0
    if ! private_dir "$s/srv" || ! private_dir "$s/sshd" || ! private_file "$keys"; then die 'missing fixture data'; fi
    for path in "$s/srv.new" "$s/srv.old" "$pending"; do
        [[ ! -e $path && ! -L $path ]] || die 'unfinished reset'
    done
    { IFS= read -r first && IFS= read -r marker; } <"$keys" || die 'unreadable base authorization'
    [[ $marker == '# device keys' ]] || die 'missing device key marker'
    bounded 40 "$here/mkrepo.sh" "$s/srv.new"
    printf '%s\n' "$first" "$marker" >"$pending"
    # Revoke the device keys before making the rebuilt repositories available.
    # Defer an interrupt of the caller until the two renames are complete.
    trap 'interrupted=1' TERM HUP INT
    bounded 5 mv -T -- "$pending" "$keys"
    bounded 5 mv -T -- "$s/srv" "$s/srv.old"
    if ! bounded 5 mv -T -- "$s/srv.new" "$s/srv"; then
        bounded 5 mv -T -- "$s/srv.old" "$s/srv" || die 'reset rollback failed'
        die 'reset swap failed'
    fi
    bounded 15 bash -c "$(declare -f remove_tree); remove_tree \"\$1\"" bash "$s/srv.old" || die 'reset cleanup failed'
    trap - TERM HUP INT
    (( interrupted == 0 )) || die 'reset interrupted'
}

main() {
    local here s lock_fd ssh_port http_port stop_wait=${WPISNIK_GS_STOP_WAIT:-20}
    local -A spawned_pid=() spawned_start=()
    export LC_ALL=C
    set +m
    ulimit -c 0
    here=$(bounded 4 dirname -- "${BASH_SOURCE[0]}")
    here=$(cd -- "$here" && pwd -P)
    [[ $stop_wait =~ ^[1-9][0-9]?$ ]] || die 'invalid stop wait'
    case ${1:-} in
        start) [[ $# == 4 ]] || die 'usage: start <state> <ssh-port> <http-port>'; start_servers "$2" "$3" "$4" ;;
        authorize) [[ $# == 3 ]] || die 'usage: authorize <state> <public-line>'; open_state "$2"; authorize_device "$3" ;;
        reset) [[ $# == 2 ]] || die 'usage: reset <state>'; open_state "$2"; reset_servers ;;
        stop) [[ $# == 2 ]] || die 'usage: stop <state>'; open_state "$2"; read_ports || die 'invalid state ports'; stop_all ;;
        *) die 'expected start, authorize, reset or stop' ;;
    esac
}

if [[ ${WPISNIK_GIT_SERVERS_LIB:-} != 1 ]]; then
    set -euo pipefail
    umask 077
    main "$@"
fi
