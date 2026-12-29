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


PF_KTHREAD = 0x00200000
EXITED = ('Z', 'X', 'x')


def stat(pid):
    fields = (PROC / str(pid) / 'stat').read_text(errors='replace').rsplit(') ', 1)[1].split()
    return fields[0], int(fields[1]), fields[19], int(fields[6])  # state, PPID, starttime, flags


def gone(pid, start, *, exited_ok=True):
    try:
        state, _, ticks, _ = stat(pid)
    except (FileNotFoundError, ProcessLookupError):
        # An absent stat file on a still-present entry is not proof of exit.
        try:
            (PROC / str(pid)).stat()
        except (FileNotFoundError, ProcessLookupError):
            return True
        raise
    return (exited_ok and state in EXITED) or bool(start and ticks != start)


def signal_process(pid, start, sig, identity=()):
    # Pin the kernel process identity before comparing /proc and sending a signal.
    # A PID reused between the comparison and delivery cannot receive the signal.
    try:
        fd = os.pidfd_open(pid)
        try:
            state, _, ticks, _ = stat(pid)
            if ticks != start or state in EXITED:
                return False
            if identity:
                script, log, life = map(os.fsencode, identity)
                args = (PROC / str(pid) / 'cmdline').read_bytes().split(b'\0')
                if args[1:7] != [b'-I', script, log, b'--registered', life, b'--']:
                    if gone(pid, start):
                        return False
                    raise ValueError('supervisor command identity changed')
            signal.pidfd_send_signal(fd, sig)
            return True
        finally:
            os.close(fd)
    except (FileNotFoundError, ProcessLookupError):
        if gone(pid, start):
            return False
        raise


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
                    state, ppid, start, _ = stat(child)
                    same_parent = stat(parent)[2] == parent_start
                except FileNotFoundError:
                    continue
                if ppid == parent and same_parent:
                    seen.add(child)
                    pending.append((child, start))
                    if state not in EXITED:
                        yield child, start


def write_lifecycle(prefix, suffix, text):
    with open(f'{prefix}.{suffix}', 'x', encoding='ascii') as evidence:
        evidence.write(text + '\n')
        if suffix == 'reaped':
            evidence.flush()
            os.fsync(evidence.fileno())


def supervise(log_path, command, registration):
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
        pid = os.getpid()
        identity = f'{pid} {stat(pid)[2]}'
        write_lifecycle(registration, 'ready', identity)
        # The only writer belongs to the starter. EOF before a positive
        # acknowledgement never reaches Popen, including on registration failure.
        disposition = 'ACK' if sys.stdin.buffer.readline(7) == b'LAUNCH\n' else 'EOF'
        leader = None
        own_exit = False
        if not requested and disposition != 'EOF':
            try:
                leader = subprocess.Popen(command, stdin=subprocess.DEVNULL)
            except OSError:
                own_exit = True
        deadline = None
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
                if leader is not None and pid == leader.pid and leader.returncode is None:
                    leader.returncode = os.waitstatus_to_exitcode(status)
                    if not requested:
                        own_exit = True
                        note(f'LEADER-EXIT {leader.returncode}')
            if no_children:
                # Unlike a sample of /proc, ECHILD from this subreaper proves
                # that its backend and all adopted descendants have been reaped.
                write_lifecycle(registration, 'reaped', f'{identity} {disposition}')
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


def numeric_entries(directory):
    return [p.name for p in directory.iterdir() if p.name.isascii() and p.name.isdecimal()]


def require_unfiltered_proc():
    # A filtered listing is not a successful scan, even if every listed cwd is readable.
    entries = []
    for line in (PROC / 'self/mountinfo').read_text().splitlines():
        mount, _, fs = line.partition(' - ')
        fields = mount.split()
        if fields[4] == str(PROC):
            entries.append((fields, fs.split()))
    if len(entries) > 1:
        raise ValueError('ambiguous stacked /proc mounts')
    if not entries or entries[0][1][0] != 'proc':
        raise ValueError('could not identify /proc mount')
    mount, fs = entries[0]
    options = mount[5].split(',') + fs[2].split(',')
    if any(opt.startswith('hidepid=') and opt not in ('hidepid=0', 'hidepid=off') for opt in options):
        raise ValueError('filtered /proc')


def login_session(pid):
    """Root owns the parent of a new login session. What a test server leaves behind has a parent of ours, or PID 1."""
    try:
        parent = stat(pid)[1]
        return parent > 1 and str(os.getuid()) not in uids(parent)
    except (FileNotFoundError, ProcessLookupError):
        return False


def uids(pid):
    lines = (PROC / str(pid) / 'status').read_text().splitlines()
    fields = next((line.split()[1:] for line in lines if line.startswith('Uid:')), None)
    if fields is None:
        raise ValueError('missing task uid')
    if len(fields) != 4 or not all(uid.isascii() and uid.isdecimal() for uid in fields):
        raise ValueError('invalid task uid')
    return fields


def cwd_checks(state, baseline, snapshot):
    require_unfiltered_proc()
    old = set() if snapshot else set(Path(baseline).read_text().splitlines())
    limited = bad = False
    unresolved = []

    def invisible(pid, start):
        nonlocal limited, bad
        identity = f'{pid} {start}'
        if gone(pid, start):
            return
        # /proc directory ownership can become root for a non-dumpable task.
        # Use the actual credential fields, and don't guess if those are hidden.
        try:
            fields = uids(pid)
        except (FileNotFoundError, ProcessLookupError):
            if gone(pid, start):
                return
            raise
        if gone(pid, start):
            return
        same_uid = str(os.getuid()) in fields
        if snapshot:
            if same_uid:
                print(identity)
        elif same_uid and identity not in old and not login_session(pid):
            print(f'LEFT process {pid}: cwd unreadable')
            bad = True
        else:
            limited = True

    def inspect_cwd(tid, start, *, retry=False):
        nonlocal bad
        try:
            cwd = os.readlink(PROC / tid / 'cwd').removesuffix(' (deleted)')
        except (FileNotFoundError, ProcessLookupError, PermissionError):
            if not gone(tid, start):
                if retry:
                    invisible(tid, start)
                else:
                    unresolved.append((tid, start))
            return
        if not snapshot and (cwd == state or cwd.startswith(state + '/')) and not gone(tid, start):
            print(f'LEFT process {tid}: cwd under state')
            bad = True

    for pid in numeric_entries(PROC):
        try:
            _, _, leader_start, flags = stat(pid)
        except (FileNotFoundError, ProcessLookupError):
            if gone(pid, ''):
                continue
            raise
        if flags & PF_KTHREAD:
            continue  # Kernel tasks have no userspace cwd.
        try:
            tasks = numeric_entries(PROC / pid / 'task')
        except (FileNotFoundError, ProcessLookupError):
            # A zombie leader can still have running threads. An unverifiable
            # task listing is a scan failure, not a limited cwd observation.
            if gone(pid, leader_start, exited_ok=False):
                continue
            raise
        for tid in tasks:
            try:
                proc_state, _, start, flags = stat(tid)
            except (FileNotFoundError, ProcessLookupError):
                if gone(tid, ''):
                    continue
                raise
            if proc_state in EXITED or flags & PF_KTHREAD:
                continue
            inspect_cwd(tid, start)
    if unresolved:
        # A task can be between releasing its cwd and becoming a zombie, or
        # in exec. Recheck once, but never infer exit from a cwd error alone.
        time.sleep(0.02)
        for tid, start in unresolved:
            if not gone(tid, start):
                inspect_cwd(tid, start, retry=True)
    return 1 if bad else 3 if limited else 0


def main(args):
    if len(args) in (3, 6) and args[0] == '--term':
        pid = int(args[1])
        if pid <= 1:
            return 2
        return 0 if signal_process(pid, args[2], signal.SIGTERM, args[3:]) else 3
    if len(args) in (3, 4) and args[0] in ('--gone', '--wait-gone'):
        pid, start = args[1:3]
        deadline = time.monotonic() + (float(args[3]) if len(args) == 4 else 0)
        while not gone(int(pid), start):
            if time.monotonic() >= deadline:
                return 1
            time.sleep(0.05)
        return 0
    if len(args) == 3 and args[0] == '--child':
        try:
            return int(stat(int(args[1]))[1] != int(args[2]))
        except FileNotFoundError:
            return 1
    if len(args) == 2 and args[0] == '--cwd-snapshot':
        return cwd_checks(args[1], None, snapshot=True)
    if len(args) == 3 and args[0] == '--cwd-check':
        return cwd_checks(args[1], args[2], snapshot=False)
    if len(args) >= 5 and args[1] == '--registered' and args[3] == '--':
        log, registration, command = args[0], args[2], args[4:]
    else:
        return 2
    if command:
        # Fail before spawning if the kernel or Python does not support pidfds.
        try:
            os.close(os.pidfd_open(os.getpid()))
        except OSError as exc:
            if exc.errno == errno.ENOSYS:
                print('wpisnik-supervisor: pidfd unavailable', file=sys.stderr)
                return 1
            raise
        return supervise(log, command, registration)
    return 2


if __name__ == '__main__':
    try:
        sys.exit(main(sys.argv[1:]))
    except (OSError, ValueError, IndexError, AttributeError):
        print('wpisnik-supervisor: process check failed', file=sys.stderr)
        sys.exit(2)
