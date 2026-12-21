#!/usr/bin/env python3
"""Linux lifetime scopes and a pinned adb listener for the device gate."""

import array
import ctypes
import ipaddress
import os
from pathlib import Path
import re
import secrets
import select
import signal
import socket
import struct
import subprocess
import sys
import time

# -I excludes PYTHONPATH and the script directory; import only our archived sibling.
sys.path.insert(0, str(Path(__file__).resolve().parent))
from supervise import EXITED, PROC, PR_SET_CHILD_SUBREAPER, descendants, gone, signal_process, stat

ADB_ADDRESS = ('127.0.0.1', 5037)


def record(prefix, suffix, text):
    path = prefix.with_suffix(suffix)
    temp = prefix.with_suffix(suffix + '.new')
    with temp.open('x') as out:
        out.write(text + '\n')
    temp.rename(path)


def read_record(prefix, suffix):
    return prefix.with_suffix(suffix).read_text().split()


def identity(pid):
    return f'{pid} {stat(pid)[2]}'


def pin(pid, start):
    fd = os.pidfd_open(pid)
    try:
        if gone(pid, start):
            raise ProcessLookupError(pid)
    except BaseException:
        os.close(fd)
        raise
    return fd


def peer_pid(sock):
    return struct.unpack('3i', sock.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12))[0]


def socket_fds(pid):
    for path in (PROC / str(pid) / 'fd').iterdir():
        try:
            yield os.readlink(path)
        except FileNotFoundError:
            continue


def adb_listener():
    listener = socket.socket()
    listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    listener.bind(ADB_ADDRESS)
    listener.listen()
    return listener


def reply_lease(control, listener, leader, leader_start, owner, owner_start):
    try:
        client, _ = control.accept()
    except BlockingIOError:
        return
    with client:
        try:
            # Abstract socket names are observable in procfs. Only a client
            # descended from this stage may acquire its listening descriptor.
            if (member(peer_pid(client), owner, owner_start) and not gone(leader, leader_start) and
                    f'socket:[{os.fstat(listener.fileno()).st_ino}]' in socket_fds(leader) and
                    not gone(leader, leader_start)):
                client.sendmsg([b'L'], [(socket.SOL_SOCKET, socket.SCM_RIGHTS,
                                         array.array('i', [listener.fileno()]))])
        except OSError:
            pass  # Lost client or backend. No lease will be used.


def launch_stopping(directory, requested, exited):
    handoff = directory / 'handoff'
    try:
        if requested and not (directory / 'cancel').exists():
            (directory / 'cancel').touch()
        if requested or exited:
            # Compete with the stage's atomic admission. Once it wins, let
            # it stop its own workers; never signal them from the Nix scope.
            try:
                handoff.symlink_to('stop')
            except FileExistsError:
                pass
        return os.readlink(handoff) == 'stop' if handoff.is_symlink() else False
    except OSError:
        return False  # If handoff cannot be checked, do not signal the tree.


def scope(prefix, owner, owner_start, mode, limit, command):
    owner_fd = pin(owner, owner_start)
    if os.getppid() != owner:
        raise ValueError('scope is not a child of its owner')
    libc = ctypes.CDLL(None, use_errno=True)
    if libc.prctl(PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0) != 0:
        raise OSError(ctypes.get_errno(), 'prctl')
    # Watch the owner even when TERM is ignored during stage cleanup. Request
    # files are scoped to this launch and never cause a signal to a numeric job ID.
    poll = select.poll()
    poll.register(owner_fd, select.POLLIN)
    me = identity(os.getpid())
    record(prefix, '.owner', me)
    deadline = time.monotonic() + limit
    requested_at = cancel_at = None
    cancel_sent = recording_failed = False
    leader = listener = control = None
    sent = set()
    rc = leader_start = None

    def publish(suffix, text):
        nonlocal recording_failed
        try:
            record(prefix, suffix, text)
        except OSError:
            # Loss of evidence is not permission to abandon live children.
            recording_failed = True
    try:
        launch_cancelled = mode == 'launch' and launch_stopping(prefix.parent, (prefix.parent / 'cancel').exists(), False)
        if poll.poll(0) or prefix.with_suffix('.stop').exists() or launch_cancelled:
            raise InterruptedError('owner cancelled before launch')
        if mode == 'adb':
            listener = adb_listener()
            control = socket.socket(socket.AF_UNIX)
            address = 'wpisnik-adb-' + secrets.token_hex(16)
            control.bind('\0' + address)
            control.listen()
            control.setblocking(False)
            leader = subprocess.Popen(['adb', '-L', f'acceptfd:{listener.fileno()}', 'nodaemon', 'server'],
                                      stdin=subprocess.DEVNULL, pass_fds=(listener.fileno(),))
        else:
            leader = subprocess.Popen(command)
    except OSError as exc:
        print(f'wpisnik-gate-process: launch refused: {exc}', file=sys.stderr)
        rc = 2
    if leader is not None:
        # Unreaped direct child, even if it already exited.
        try:
            leader_start = stat(leader.pid)[2]
            publish('.child', f'{leader.pid} {leader_start}')
            if mode == 'adb':
                publish('.lease', f'{me} {address}')
        except (OSError, ValueError, IndexError):
            recording_failed = True
    else:
        publish('.result', str(rc))
    timed_out = False
    while True:
        no_children = False
        while True:
            try:
                pid, status = os.waitpid(-1, os.WNOHANG)
            except ChildProcessError:
                no_children = True
                break
            if pid == 0:
                break
            if leader is not None and pid == leader.pid and rc is None:
                leader.returncode = os.waitstatus_to_exitcode(status)
                rc = 124 if timed_out else (128 - leader.returncode if leader.returncode < 0 else leader.returncode)
                publish('.result', str(rc))
        if no_children:
            # Authoritative tree quiescence, even for double-fork/setsid and
            # short-lived parents. An empty /proc sample is not a substitute.
            if control is not None:
                control.close()
            if listener is not None:
                listener.close()
            publish('.reaped', me)
            return 2 if recording_failed else rc

        now = time.monotonic()
        stop = recording_failed or bool(poll.poll(0)) or prefix.with_suffix('.stop').exists()
        timed_out |= rc is None and now >= deadline
        if mode == 'launch':
            if not launch_stopping(prefix.parent, stop or timed_out or (prefix.parent / 'cancel').exists(), rc is not None):
                time.sleep(.025)
                continue
            stop = True
        if mode == 'fixture' and not stop:
            # The starter is interruptible, but its registered servers live
            # until git-servers stop. Stay their subreaper throughout teardown.
            if rc is None and (timed_out or prefix.with_suffix('.cancel').exists()):
                if cancel_at is None:
                    cancel_at = now
                try:
                    if now >= cancel_at + 15:
                        signal_process(leader.pid, leader_start, signal.SIGKILL)
                    elif not cancel_sent:
                        signal_process(leader.pid, leader_start, signal.SIGTERM)
                        cancel_sent = True
                except (OSError, ValueError, IndexError):
                    pass  # The starter remains unproved. Retry or let the stage refuse export.
        elif stop or rc is not None or timed_out:
            if requested_at is None:
                requested_at = now
            try:
                children = list(descendants(os.getpid()))
            except (OSError, ValueError, IndexError):
                children = []  # Retry; only ECHILD can end the scope.
            for pid, start in children:
                try:
                    if now >= requested_at + 5:
                        signal_process(pid, start, signal.SIGKILL)
                    elif (pid, start) not in sent:
                        signal_process(pid, start, signal.SIGTERM)
                        sent.add((pid, start))
                except (OSError, ValueError, IndexError):
                    pass
        elif control is not None:
            reply_lease(control, listener, leader.pid, leader_start, owner, owner_start)
        time.sleep(.025)


def adb_fixture_reverse(args):
    port = r'tcp:187[0-3][0-9]'
    if args == ['--list']:
        return True
    if len(args) == 2 and args[0] == '--remove':
        return re.fullmatch(port, args[1]) is not None
    return (len(args) == 3 and args[0] == '--no-rebind' and args[1] == args[2] and
            re.fullmatch(port, args[1]) is not None)


def adb_fixture_input(prefix, args):
    if len(args) != 2:
        return False
    run = prefix.parent.parent.parent
    source = Path(args[0])
    target = r'/sdcard/Android/data/pl\.rycerz\.wpisnik\.devicetest/files/'
    return (re.fullmatch(r'[0-9]{8}-[0-9]{6}-[0-9a-f]{4}', run.name) and
            source.parent == run / 'servers' and re.fullmatch(r'transfer\.[a-zA-Z0-9]{8}', source.name) and
            source.is_file() and not source.is_symlink() and
            re.fullmatch(target + re.escape(run.name) + r'-(debug|release)-run[12]', args[1]))


def adb_client(prefix, args):
    discover = args == ['devices', '-l'] or args == ['-s', 'emulator-5554', 'emu', 'avd', 'name']
    selected = (len(args) >= 3 and args[0] == '-t' and re.fullmatch(r'[1-9][0-9]*', args[1]) and
                (args[2] in ('shell', 'install', 'uninstall', 'logcat') or
                 (args[2] == 'push' and adb_fixture_input(prefix, args[3:])) or
                 (args[2] == 'reverse' and adb_fixture_reverse(args[3:]))))
    if not (discover or selected):
        raise ValueError('unsupported scoped adb command')
    pid_text, start, name = read_record(prefix, '.lease')
    pid = int(pid_text)
    owner_fd = pin(pid, start)
    with socket.socket(socket.AF_UNIX) as control:
        control.settimeout(2)
        control.connect('\0' + name)
        if peer_pid(control) != pid or gone(pid, start):
            raise ValueError('adb lease peer changed')
        fds = array.array('i')
        text, metadata, flags, _ = control.recvmsg(1, socket.CMSG_SPACE(fds.itemsize), socket.MSG_CMSG_CLOEXEC)
        if text != b'L' or flags & socket.MSG_CTRUNC or len(metadata) != 1:
            raise ValueError('owned adb server is unavailable')
        level, kind, payload = metadata[0]
        if level != socket.SOL_SOCKET or kind != socket.SCM_RIGHTS or len(payload) != fds.itemsize:
            raise ValueError('invalid adb lease')
        fds.frombytes(payload)
    os.close(owner_fd)
    # This is the actual kernel listener inherited by the foreground daemon.
    # Retain it through the client even if the daemon dies after this check:
    # no replacement can bind the endpoint in the check-to-connect interval.
    with socket.socket(fileno=fds[0]) as listener:
        if listener.getsockname() != ADB_ADDRESS or not listener.getsockopt(socket.SOL_SOCKET, socket.SO_ACCEPTCONN):
            raise ValueError('invalid adb listener')
        # Platform tools treats explicit numeric TCP hosts as remote, disabling
        # implicit local-daemon startup. The held socket also prevents a rebind.
        return subprocess.call(['adb', '-H', ADB_ADDRESS[0], '-P', str(ADB_ADDRESS[1]), *args],
                               pass_fds=(listener.fileno(),))


def member(pid, root, start):
    seen = set()
    while pid > 1 and pid not in seen:
        seen.add(pid)
        state, parent, ticks, _ = stat(pid)
        if state in EXITED:
            return False
        if pid == root:
            return ticks == start
        pid = parent
    return False


def ss_rows(*args):
    return subprocess.check_output(['ss', *args], text=True, timeout=3).splitlines()


def owners(data):
    entry = r'\("[^"\n]*",pid=[1-9][0-9]*,fd=[0-9]+\)'
    match = re.search(rf'users:\({entry}(?:,{entry})*\)', data)
    if match is None:
        raise ValueError('socket owner unavailable')
    return {int(pid) for pid in re.findall(r'pid=([0-9]+),', match[0])}


def loopback(endpoint):
    address = ipaddress.ip_address(endpoint.rsplit(':', 1)[0].strip('[]'))
    return (getattr(address, 'ipv4_mapped', None) or address).is_loopback


def transport(emu, adb):
    root, start = read_record(emu, '.owner')
    root = int(root)
    adb_pid, adb_start = read_record(adb, '.child')
    adb_pid = int(adb_pid)
    with os.fdopen(pin(root, start), 'rb'), os.fdopen(pin(adb_pid, adb_start), 'rb'):
        for port in (5554, 5555):
            rows = ss_rows('-Hltnp', f'sport = :{port}')
            if not rows or not all(all(member(pid, root, start) for pid in owners(row)) for row in rows):
                raise ValueError('emulator listener is not owned')
        # Exactly one established pair for the legacy local emulator transport.
        # Both ends must be owned; a console name alone cannot identify adbd.
        rows = ss_rows('-Htnpe', 'state', 'established', '( sport = :5555 or dport = :5555 )')
        pair = {}
        for row in rows:
            _, _, local, peer, data = row.split(None, 4)
            if not (loopback(local) and loopback(peer)):
                raise ValueError('transport is not on loopback')
            if local.endswith(':5555'):
                if not all(member(pid, root, start) for pid in owners(data)):
                    raise ValueError('foreign emulator connection')
                side = 'emu'
            elif peer.endswith(':5555'):
                if owners(data) != {adb_pid}:
                    raise ValueError('foreign adb connection')
                side = 'adb'
            else:
                raise ValueError('unexpected transport socket')
            inode = re.search(r'\bino:([1-9][0-9]*)\b', data)
            if not inode or side in pair:
                raise ValueError('ambiguous emulator connection')
            pair[side] = (local, peer, inode[1])
        if set(pair) != {'emu', 'adb'} or pair['emu'][:2] != pair['adb'][:2][::-1] or gone(adb_pid, adb_start):
            raise ValueError('emulator transport cannot be verified')
        print(*pair['emu'], pair['adb'][2])


def main(args):
    verb, *params = args
    if verb == 'run':
        path, owner, start, mode, limit, *command = params
        if mode not in ('transient', 'fixture', 'adb', 'launch') or (mode != 'adb' and not command):
            return 2
        return scope(Path(path), int(owner), start, mode, int(limit), command)
    if verb == 'handoff' and len(params) == 1:
        directory = Path(params[0])
        pid, start = read_record(directory / 'nix', '.owner')
        if not member(os.getppid(), int(pid), start):
            return 2
        (directory / 'handoff').symlink_to('stage')
        return 0
    if verb == 'adb':
        return adb_client(Path(params[0]), params[1:])
    if verb == 'transport' and len(params) == 2:
        transport(*map(Path, params))
        return 0
    if verb == 'term' and len(params) == 2:
        pid, start = params
        if int(pid) > 1 and start.isdecimal() and signal_process(int(pid), start, signal.SIGTERM):
            return 0
        return 1
    return 2


if __name__ == '__main__':
    try:
        sys.exit(main(sys.argv[1:]))
    except (OSError, subprocess.SubprocessError, ValueError, IndexError, AttributeError) as exc:
        print(f'wpisnik-gate-process: {type(exc).__name__}: {exc}', file=sys.stderr)
        sys.exit(2)
