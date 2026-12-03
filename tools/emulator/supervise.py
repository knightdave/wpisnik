#!/usr/bin/env python3
"""Linux subreaper for one fixture server, plus its /proc lifecycle checks."""

import ctypes
import errno
import os
from pathlib import Path
import signal
import subprocess
import sys
import time


PROC = Path('/proc')
PR_SET_CHILD_SUBREAPER = 36


def stat(pid):
    fields = (PROC / str(pid) / 'stat').read_text(errors='replace').rsplit(') ', 1)[1].split()
    return fields[0], int(fields[1]), fields[19]  # state, PPID, starttime


def signal_process(pid, start, sig, identity=()):
    # Pin the kernel process identity before comparing /proc and sending a signal.
    # A PID reused between the comparison and delivery cannot receive the signal.
    try:
        fd = os.pidfd_open(pid)
        try:
            state, _, ticks = stat(pid)
            if ticks != start or state == 'Z':
                return False
            if identity:
                args = (PROC / str(pid) / 'cmdline').read_bytes().split(b'\0')
                if args[1:5] != [b'-I', *map(os.fsencode, identity), b'--']:
                    return False
            signal.pidfd_send_signal(fd, sig)
            return True
        finally:
            os.close(fd)
    except (FileNotFoundError, ProcessLookupError):
        return False


def descendants(root):
    pending = [(root, stat(root)[2])]
    seen = {root}
    while pending:
        parent, parent_start = pending.pop()
        for path in (PROC / str(parent) / 'task').glob('*/children'):
            try:
                children = path.read_text().split()
            except FileNotFoundError:
                continue
            for child in map(int, children):
                if child in seen:
                    continue
                try:
                    state, ppid, start = stat(child)
                    same_parent = stat(parent)[2] == parent_start
                except FileNotFoundError:
                    continue
                if ppid == parent and same_parent:
                    seen.add(child)
                    pending.append((child, start))
                    if state != 'Z':
                        yield child, start


def supervise(log_path, command):
    requested = False

    def stop(_signal, _frame):
        nonlocal requested
        requested = True

    for sig in (signal.SIGTERM, signal.SIGINT, signal.SIGHUP):
        signal.signal(sig, stop)
    libc = ctypes.CDLL(None, use_errno=True)
    if libc.prctl(PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0) != 0:
        raise OSError(ctypes.get_errno(), 'prctl')

    with open(log_path, 'a', buffering=1, encoding='ascii') as log:
        if requested:
            return 0
        leader = subprocess.Popen(command, stdin=subprocess.DEVNULL)
        deadline = None
        own_exit = False
        sent_term = set()
        next_left = 0

        def note(text):
            try:
                log.write(text + '\n')
            except OSError:
                # Losing diagnostics must not release any owned descendants.
                pass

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
                if pid == leader.pid and leader.returncode is None:
                    leader.returncode = os.waitstatus_to_exitcode(status)
                    if not requested:
                        own_exit = True
                        note(f'LEADER-EXIT {leader.returncode}')
            if no_children:
                return int(own_exit)
            if requested or own_exit:
                now = time.monotonic()
                if deadline is None:
                    deadline = now + 5
                try:
                    children = list(descendants(os.getpid()))
                except (OSError, ValueError, IndexError):
                    children = []
                for pid, start in children:
                    try:
                        if now >= deadline:
                            signal_process(pid, start, signal.SIGKILL)
                        elif (pid, start) not in sent_term:
                            signal_process(pid, start, signal.SIGTERM)
                            sent_term.add((pid, start))
                    except OSError:
                        pass  # Still our child; retry, and never exit on an uncertain teardown.
                if now >= deadline + 0.5 and now >= next_left:
                    ids = ' '.join(str(pid) for pid, _ in children) or 'unresolved'
                    note(f'LEFT {ids}')
                    next_left = now + 1
            time.sleep(0.05)


def cwd_checks(state, baseline, snapshot):
    # Unprivileged /proc cannot show some pre-existing tasks (e.g. systemd's
    # user session). Record only their identities before any server is spawned.
    # A new unreadable same-UID process is NOT accepted as a clean check.
    old = set() if snapshot else set(Path(baseline).read_text().splitlines())
    bad = False
    for entry in PROC.iterdir():
        if not entry.name.isascii() or not entry.name.isdecimal():
            continue
        try:
            proc_state, _, start = stat(entry.name)
            if proc_state == 'Z' or entry.stat().st_uid != os.getuid():
                continue
            identity = f'{entry.name} {start}'
            try:
                cwd = os.readlink(entry / 'cwd').removesuffix(' (deleted)')
            except PermissionError:
                if snapshot:
                    print(identity)
                elif identity not in old:
                    print(f'LEFT process {entry.name}')
                    bad = True
                continue
            if not snapshot and (cwd == state or cwd.startswith(state + '/')):
                print(f'LEFT process {entry.name}')
                bad = True
        except FileNotFoundError:
            continue  # The task exited (or no longer has a working directory).
    return int(bad)


def main(args):
    if len(args) in (3, 5) and args[0] == '--term':
        pid = int(args[1])
        if pid <= 1:
            return 2
        return 0 if signal_process(pid, args[2], signal.SIGTERM, args[3:]) else 3
    if len(args) == 3 and args[0] == '--child':
        try:
            return int(stat(int(args[1]))[1] != int(args[2]))
        except FileNotFoundError:
            return 1
    if len(args) == 2 and args[0] == '--cwd-snapshot':
        return cwd_checks(args[1], None, snapshot=True)
    if len(args) == 3 and args[0] == '--cwd-check':
        return cwd_checks(args[1], args[2], snapshot=False)
    if len(args) >= 3 and args[1] == '--':
        # Fail before spawning if the kernel or Python does not support pidfds.
        try:
            os.close(os.pidfd_open(os.getpid()))
        except OSError as exc:
            if exc.errno == errno.ENOSYS:
                print('wpisnik-supervisor: pidfd unavailable', file=sys.stderr)
                return 1
            raise
        return supervise(args[0], args[2:])
    return 2


if __name__ == '__main__':
    try:
        sys.exit(main(sys.argv[1:]))
    except (OSError, ValueError, IndexError, AttributeError):
        print('wpisnik-supervisor: process check failed', file=sys.stderr)
        sys.exit(2)
