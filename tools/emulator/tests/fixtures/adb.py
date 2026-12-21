#!/usr/bin/env python3
import base64
import datetime
import hashlib
import json
import os
import re
import shlex
import signal
import socket
import struct
import subprocess
import sys
import time
from pathlib import Path

root = Path(os.environ['GATE_TEST_ROOT'])
dev = root / 'device'
args = sys.argv[1:]

def append(file, *fields):
    with file.open('a') as f:
        f.write('\n'.join((*fields, '---', '')))

def event(*fields):
    append(root / 'sequence.calls', *fields)

append(root / 'adb.calls', *args)
event(*args)
serial = 'fake-serial'
if os.environ.get('GATE_TEST_REMOTE'):
    serial = 'emulator-5554'
    if args == ['-P', '5037', 'nodaemon', 'server'] or (args[:1] == ['-L'] and args[2:] == ['nodaemon', 'server']):
        ready_file = root / 'adb.ready'
        listener = socket.socket(fileno=int(args[1].removeprefix('acceptfd:'))) if args[0] == '-L' else None
        def stop(*_):
            ready_file.unlink(missing_ok=True)
            sys.exit(0)
        signal.signal(signal.SIGTERM, stop)
        ready_file.write_text(str(os.getpid()))
        transport = None
        while True:
            if listener is not None and transport is None:
                try:
                    transport = socket.create_connection(('127.0.0.1', 5555), timeout=.1)
                except OSError:
                    pass
            time.sleep(.05)
    protected = args[:4] == ['-H', '127.0.0.1', '-P', '5037']
    if protected:
        args = args[4:]
    if args in (['devices'], ['devices', '-l']):
        print('List of devices attached')
        if (root / 'emulator.ready').exists() and not (root / 'hold-emulator').exists():
            desc = ' product:test model:test device:test transport_id:73' if args[-1] == '-l' else ''
            print(f'{serial}\tdevice{desc}')
        sys.exit(0)
    if args == ['-s', serial, 'emu', 'avd', 'name']:
        name = (root / 'emulator.name').read_text().strip()
        print('wpisnik-gate-foreign' if (root / 'driver-fault').read_text().strip() == 'foreign-avd' else name)
        sys.exit(0)
    if protected:
        assert args[:2] == ['-t', '73'], args
        args[:2] = ['-s', serial]
if os.environ.get('GATE_TEST_PIXEL'):
    serial = 'PX1'
    if args == ['devices']:
        print((dev / 'devices').read_text(), end='')
        sys.exit(0)
assert len(args) >= 3 and args[:2] == ['-s', serial], args
args = args[2:]
app = 'pl.rycerz.wpisnik.devicetest'
probe = 'pl.rycerz.wpisnik.gateprobe'
site_app = 'pl.rycerz.wpisnik'
instr = app + '.test'
other = 'org.example.foreign'
uids = {app: '10123', probe: '10124' if not (dev / 'same-uid').exists() else '10123', site_app: '10125'}

def read(name, default=''):
    p = dev / name
    return p.read_text() if p.exists() else default

def put(name, value=''):
    (dev / name).write_text(value)

def exists(name):
    return (dev / name).exists()

def remove(name):
    (dev / name).unlink(missing_ok=True)

def offline():
    sys.exit('error: device offline')

def base(package):
    return f'/data/app/~~Ab_c-d==/{package}-Xy_Z==/base.apk'

def active():
    data = read('active')
    return json.loads(data) if data else None

def phase_data(a, name):
    return read(f'fixtures/{a["nonce"]}/{name}') if a else ''

def ready(a):
    return time.monotonic() - a['launched'] >= float(phase_data(a, 'delay') or '0')

def crash_dump():
    assert args[1:4] == ['-d', '-b', 'crash'], args
    tail = ['-T', '12-03 14:15:16.000', f'--uid={uids[app]}', '*:V']
    binary = args[4:] == ['-B', *tail]
    # The same entry fixtures feed the old text transport for the red run.
    assert binary or args[4:] == ['-v', 'threadtime', *tail], args
    if exists('refuse-crash-uid'):
        sys.exit('logcat: unrecognised --uid option')
    a = active()
    records = read('old-crash') + phase_data(a, 'crash')
    if a and exists('late-first-start') and time.monotonic() - a['launched'] >= 4:
        records += phase_data(a, 'late-crash')
    if not binary:
        for entry in records.splitlines():
            message, pid, tag, level, tid, millis = json.loads(entry)
            logcat_write(''.join(f'12-03 14:15:16.{millis} {pid:>5} {tid:>5} {level} {tag:<12}: {line}\n'
                                 for line in message.split('\n')))
        return
    def frame(message, pid, tag, level, tid, millis, *, uid=int(uids[app]), lid=4):
        data = bytes([2 + 'VDIWEF'.index(level)]) + tag.encode() + b'\0' + message.encode() + b'\0'
        return struct.pack('<HHiIIIII', len(data), 28, int(pid), int(tid),
                           1796307316, int(millis) * 1_000_000, lid, uid) + data
    for entry in records.splitlines():
        sys.stdout.buffer.write(frame(*json.loads(entry)))
    fault = phase_data(a, 'crash-fault') or read('prelaunch-crash-fault')
    if fault:
        sample = ('extra', '4242', 'AndroidRuntime', 'E', '4244', '123')
        if fault == 'exit':
            sys.exit('logcat: synthetic nonzero exit after complete frames')
        bad = {
            'header': frame(*sample)[:27],
            'payload': frame(*sample)[:-1],
            'terminator': frame(*sample)[:-1] + b'x',
            'uid': frame(*sample, uid=10124),
            'buffer': frame(*sample, lid=0),
        }
        sys.stdout.buffer.write(bad[fault])

def logcat_write(text, pid=None):
    if '-s' in args:
        filters = {'*': 'S'}
        specs = args[args.index('-s') + 1:]
    else:
        filters = {'*': 'V'}
        specs = ['*:V'] if '*:V' in args else os.environ.get('ANDROID_LOG_TAGS', '').split()
    filters.update(spec.split(':', 1) for spec in specs)
    priorities = 'VDIWEFS'
    for line in text.splitlines():
        match = re.match(r'^\S+ \S+ +([0-9]+) +[0-9]+ ([VDIWEF]) ([^:]+): ', line)
        if match:
            record_pid, priority, tag = match.groups()
            if (pid is None or pid == record_pid) and priorities.index(priority) >= priorities.index(filters.get(tag.strip(), filters['*'])):
                print(line)

if args[0] == 'reverse' and (serial == 'PX1' or exists('scenario-fixture')):
    if args == ['reverse', '--list']:
        if exists('reverse-list-fail'):
            offline()
        for path in sorted(dev.glob('reverse-tcp:*')):
            print(f'UsbFfs {path.name.removeprefix("reverse-")} {path.read_text()}')
    elif len(args) == 4 and args[1] == '--no-rebind':
        source, target = args[2:]
        assert re.fullmatch(r'tcp:187[0-3][0-9]', source) and source == target, args
        if exists('reverse-handoff'):
            for first in dev.glob('reverse-tcp:*'):
                first.write_text('tcp:19991')
                sys.exit('synthetic second reverse refused after first mapping was replaced')
        if exists('reverse-' + source) or (exists('reverse-second-fail') and any(dev.glob('reverse-tcp:*'))):
            sys.exit('synthetic reverse refused')
        put('reverse-' + source, target)
    elif len(args) == 3 and args[1] == '--remove':
        if exists('reverse-remove-fail'):
            sys.exit('synthetic remove refused')
        assert exists('reverse-' + args[2]), args
        if not (exists('reverse-stays') and args[2] == read('scenario-ssh')):
            remove('reverse-' + args[2])
    else:
        sys.exit('unrecognised fake reverse operation')
elif args[0] == 'push':
    data = Path(args[1]).read_bytes()
    nonce = args[2].rsplit('/', 1)[-1]
    assert re.fullmatch(r'[0-9A-Za-z-]{1,64}', nonce)
    assert args[2] == f'/sdcard/Android/data/{app}/files/{nonce}'
    fields = data.splitlines()
    assert len(fields) == 11 and fields[6] == b'12'
    put('digest-' + nonce, hashlib.sha256(data).hexdigest())
    put('urls-' + nonce, '\n'.join(base64.b64decode(value).decode() for value in fields[:3]))
elif args[0] == 'install':
    apk = Path(args[-1])
    options = ['--no-incremental', '-t'] if apk.name == 'app-scenario.apk' else ['-t']
    assert args[1:-1] == options, args
    package = {'devicetest-debug.apk': app, 'devicetest-release.apk': app,
               'gateprobe-debug.apk': probe, 'app-scenario.apk': site_app,
               'devicetest-debug-androidTest.apk': instr}[apk.name]
    if exists('install-fail'):
        sys.exit('Failure [synthetic]')
    put(package, '0\n')
    if exists('hold-pixel-install'):
        put('install-in-flight')
        for _ in range(500):
            if exists('release-pixel-install'):
                break
            time.sleep(.02)
        else:
            sys.exit('test did not release install')
    put(f'hash-{package}', hashlib.sha256(apk.read_bytes()).hexdigest())
    put('installed-build', apk.name.removeprefix('devicetest-').removesuffix('.apk'))
    if exists('install-partial'):
        sys.exit('Failure [synthetic partial install]')
    print('Success')
elif args[0] == 'uninstall':
    package = args[1]
    if not exists('uninstall-stays') and not (package == probe and exists('probe-uninstall-stays')):
        remove(package)
        put(f'uninstalled-{package}')
    print('Success')
elif args == ['logcat', '-G', '16M']:
    assert serial == 'emulator-5554'
elif args[0] == 'logcat':
    if 'ANDROID_LOG_TAGS' in os.environ:
        put('inherited-log-tags')
    assert '-c' not in args
    if exists('scenario-fixture'):
        assert args[1:5] == ['-d', '-v', 'threadtime', '-T'], args
        assert args[6:] in ([], [f'--uid={uids[site_app]},{uids[app]}']), args
        if args[6:] and exists('refuse-scenario-uid'):
            sys.exit('logcat: synthetic UID filter refusal')
        assert exists('stopped'), args
        for line in read('scenario-buffer').splitlines():
            stamp = datetime.datetime.strptime('1970-' + line[:18], '%Y-%m-%d %H:%M:%S.%f')
            if (stamp - datetime.datetime(1970, 1, 1)).total_seconds() >= float(args[5]):
                print(line)
    elif '-b' in args:
        crash_dump()
    elif '-d' in args:
        if exists('offline-dump') or ('-s' in args and exists('offline-tag-dump')):
            offline()
        a = active()
        text = phase_data(a, 'dump') + (phase_data(a, 'done') if a and ready(a) else '')
        if exists('stopped'):
            text += phase_data(a, 'late')
        selector = next((arg[6:] for arg in args if arg.startswith('--pid=')), None)
        if selector and exists('slow-final-dump'):
            put('dump-in-progress')
            time.sleep(1)
        if '-s' in args:
            assert args[1:8] == ['-d', '-v', 'threadtime', '-T', '12-03 14:15:16.000', '-s', 'WpisnikCheck:I'], args
            assert selector is None and exists('stopped'), args
            if exists('empty-tag-dump'):
                text = ''
        logcat_write(text, selector)
    else:
        assert args[1:6] == ['-v', 'threadtime', '-T', '12-03 14:15:16.000', '-s'], args
        assert args[6:] in (['WpisnikCheck:I'], ['WpisnikProbe:I', 'WpisnikCheck:I']), args
        fault = root / 'driver-fault'
        if args[6:] == ['WpisnikCheck:I'] and fault.exists() and fault.read_text().strip() == 'interrupted-phase':
            subprocess.Popen([sys.executable, root / 'worker.py', 'phase'])
        while (a := active()) is None:
            time.sleep(.025)
        if exists('late-first-start'):
            time.sleep(3)
        logcat_write(phase_data(a, 'tag'))
        sys.stdout.flush()
        while not ready(a):
            time.sleep(.025)
        if done := phase_data(a, 'done'):
            event('tag-done', a['nonce'])
            logcat_write(done)
            sys.stdout.flush()
        while True:
            if exists('stream-error') or (exists('slow-final-dump') and exists('dump-in-progress')):
                sys.exit(124)
            time.sleep(.05)
elif args[0] == 'shell':
    assert len(args) == 2, args
    cmd = args[1]
    tokens = shlex.split(cmd)
    if cmd == 'e=$(date +%s); while [ "$(date +%s)" = "$e" ]; do sleep 0.1; done; echo $e':
        assert exists('scenario-fixture'), args
        tick = int(read('scenario-tick', '0')) + 1
        put('scenario-tick', str(tick))
        print(1190 + 10 * tick)
    elif cmd == "date +'%m-%d %H:%M:%S.000'":
        remove('active')
        remove('stopped')
        print('12-03 14:15:16.000')
    elif cmd == 'am wait-for-broadcast-idle':
        print('All broadcast queues are idle!')
    elif cmd == 'dumpsys window windows':
        print('  Window #0 Window{abc u0 Launcher}')
    elif cmd == 'input keyevent KEYCODE_WAKEUP && wm dismiss-keyguard':
        assert exists('scenario-fixture'), args
    elif cmd == 'getprop ro.boot.qemu.avd_name' and serial == 'emulator-5554':
        fault = (root / 'driver-fault').read_text().strip()
        print('other-guest' if fault == 'foreign-guest' else (root / 'emulator.name').read_text().strip())
    elif cmd == 'getprop sys.boot_completed' and serial == 'emulator-5554':
        if (root / 'driver-fault').read_text().strip() == 'adb-replaced':
            pid = int((root / 'adb.ready').read_text())
            fd = os.pidfd_open(pid)
            try:
                signal.pidfd_send_signal(fd, signal.SIGTERM)
            finally:
                os.close(fd)
            (root / 'adb-lost').touch()
            for _ in range(100):
                if not (root / 'adb.ready').exists():
                    break
                time.sleep(.01)
            with socket.socket() as replacement:
                replacement.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                try:
                    replacement.bind(('127.0.0.1', 5037))
                except OSError:
                    pass
                else:
                    replacement.listen()
                    (root / 'adb-replacement-bound').touch()
        print('1')
    elif cmd == 'setprop log.tag.adbd S' and serial == 'emulator-5554':
        pass
    elif cmd in ('getprop ro.build.fingerprint', 'getprop ro.product.model') and serial in ('emulator-5554', 'PX1'):
        print('synthetic device')
    elif cmd == 'getprop ro.build.version.sdk':
        print(read('sdk', '37').strip())
    elif cmd == 'getprop ro.product.cpu.abi':
        print(read('abi', 'x86_64').strip())
    elif cmd.startswith('dumpsys package '):
        package = tokens[2].removesuffix(';')
        assert cmd in (f'dumpsys package {package}', f'dumpsys package {package}; echo dumpsys-exit=$?')
        if exists('query-offline'):
            offline()
        if not exists('query-empty'):
            if exists('query-unknown'):
                print("Can't find service: package")
            else:
                print('Packages:')
                print(f'  Package [{other}] (unrelated):')
                if exists(package):
                    print(f'  Package [{package}] (synthetic):')
                    for user in read(package).splitlines():
                        print(f'    User {user}: installed=true')
                    if package == probe and exists('probe-dump-permission'):
                        print('      android.permission.DUMP: granted=true, flags=[ USER_SET ]')
                print('Dexopt state:')
                if not exists(package):
                    print(f'  Unable to find package: {package}')
                else:
                    mode = read('dexopt', 'speed').strip()
                    print(f'  [{package}]')
                    print(f'    path: {base(package)}')
                    if mode == 'verify' or mode == 'wrong-path' or (mode == 'probe-only' and package != probe):
                        print('      x86_64: [status=verify] [reason=install]')
                    elif mode == 'wrong-isa':
                        print('      arm64: [status=speed] [reason=cmdline]')
                    else:
                        isa = 'arm64' if serial == 'PX1' else 'x86_64'
                        print(f'      {isa}: [status=speed] [reason=cmdline]')
                    if mode == 'wrong-path':
                        print(f'    path: {base(package)}/different.apk')
                        print('      x86_64: [status=speed] [reason=cmdline]')
                print('Compiler stats:')
                print(f'  [{other}]')
            if cmd.endswith('echo dumpsys-exit=$?'):
                print('dumpsys-exit=0')
                if not exists(package):
                    event('absent', package)
                    if exists('handoff') and exists(f'uninstalled-{package}') and package == app:
                        put(package, '0\n')
                        event('reinstalled-by-someone-else', package)
    elif match := re.fullmatch(r'p=\$\(pm path ([\w.]+)\) && sha256sum "\$\{p#package:\}"', cmd):
        package = match[1]
        if not exists(package):
            sys.exit(1)
        bad_hash = exists('wrong-sha') or (package == app and exists('wrong-scenario-tester-sha'))
        sha = '0' * 64 if bad_hash else read(f'hash-{package}')
        print(f'{sha}  {base(package)}')
        if serial == 'emulator-5554':
            if exists('scenario-fixture'):
                name = {site_app: 'app', app: 'devicetest', instr: 'instr'}[package]
            else:
                name = 'probe' if package == probe else read('installed-build')
            append(root / 'installed.calls', f'INSTALLED_{name}={sha}')
    elif tokens[:2] == ['pm', 'path']:
        if exists(tokens[2]):
            print(f'package:{base(tokens[2])}')
    elif tokens[:4] == ['pm', 'list', 'packages', '-U']:
        for package in tokens[4:] or (app, probe):
            if exists(package):
                print(f'package:{package} uid:{uids[package]}')
    elif tokens[:2] == ['pm', 'grant']:
        assert tokens == ['pm', 'grant', app, 'android.permission.ACCESS_LOCAL_NETWORK'], tokens
    elif tokens[:2] == ['pidof', 'a']:
        if exists('slow-adb'):
            time.sleep(30)
        print('765')
    elif tokens[0] == 'pidof':
        if exists('pid-offline'):
            offline()
        assert cmd == f'pidof {app}; echo pidof-exit=$?', cmd
        if exists('pid-query-result') and not exists('stopped'):
            result = read('pid-query-result')
            if result == 'malformed':
                print('bad pidof reply')
                sys.exit(0)
            if result == 'noisy':
                print('pidof-exit=1')
                print('unexpected diagnostic', file=sys.stderr)
                sys.exit(0)
            sys.exit(int(result))
        if exists('slow-phase-pidof') and not exists('stopped'):
            time.sleep(10)
        a = active()
        pid = phase_data(a, 'pid').strip()
        if pid and (not exists('stopped') or exists('survive-stop')):
            print(pid)
            print('pidof-exit=0')
        else:
            event('pidof-empty', app)
            print('pidof-exit=1')
    elif tokens[:2] == ['am', 'force-stop'] and tokens[2:] in ([app], [site_app]):
        put('stopped')
    elif tokens[:4] == ['am', 'start', '-W', '-n']:
        assert tokens[4] in (f'{app}/.CheckActivity', f'{probe}/.ProbeActivity'), tokens[:5]
        nonce = tokens[tokens.index('nonce') + 1]
        if tokens[4] == f'{app}/.CheckActivity' and tokens[tokens.index('phase') + 1] == 'run':
            assert tokens[-2:] == ['digest', read('digest-' + nonce)]
        if serial == 'PX1':
            run_id, build, label = nonce.rsplit('-', 2)
            pid = {'keygen1': '4001', 'run1': '4002', 'keygen2': '4003', 'run2': '4004'}[label]
            subprocess.run(['bash', str(root / 'pixel-phase.sh'), run_id, label, tokens[tokens.index('phase') + 1],
                            pid, build], check=True)
        assert (dev / 'fixtures' / nonce).is_dir(), nonce
        put('active.pending', json.dumps({'nonce': nonce, 'launched': time.monotonic()}))
        (dev / 'active.pending').rename(dev / 'active')
        time.sleep(float(read('launch-reply-delay', '0')))
        if exists('launch-exit-error'):
            offline()
        print('Status: ' + read('launch-status', 'ok'))
    elif tokens[:2] == ['am', 'instrument']:
        assert exists('scenario-fixture'), args
        # One clock call precedes each instrumented phase, in the scenario's order.
        phase = read('scenario-phases', 'key read offline').split()[int(read('scenario-tick')) - 1]
        written = phase in ('send', 'queued', 'delivered')
        scenario = 'WriteAndSendScenario' if written else 'SetupAndReadScenario'
        nonce = tokens[9]
        assert re.fullmatch(rf'[0-9]{{8}}-[0-9]{{6}}-[0-9a-f]{{4}}-scenario-{phase}', nonce), nonce
        address = tokens[12]
        match = re.fullmatch(r'ssh://fixture@127[.]0[.]0[.]1:(18[0-9]{3})/(.*)/servers/srv/site[.]git', address)
        assert match and tokens == [
            'am', 'instrument', '-w', '-r',
            '-e', 'class', f'{app}.{scenario}#{phase}',
            '-e', 'nonce', nonce, '-e', 'address', address, '-e', 'hostFp', 'SHA256:dGVzdA==',
            '-e', 'posts', '12', instr + '/androidx.test.runner.AndroidJUnitRunner',
        ], tokens
        put('scenario-ssh', 'tcp:' + match[1])
        mappings = list(dev.glob('reverse-tcp:*'))
        assert len(mappings) == (0 if phase == 'offline' else 2), mappings
        remove('stopped')
        if written:
            # The synthetic app pushes what this phase sends to the fixture's site.git.
            subprocess.run(['bash', str(root / 'repo/tools/emulator/git-servers.sh'), 'site',
                            '/' + match[2] + '/servers', phase], check=True, stdout=subprocess.DEVNULL)
        put('scenario-buffer', read('scenario-buffer') + read(f'{phase}.log').replace('synthetic-nonce', nonce))
        print(read(f'{phase}.instrument'), end='')
    elif cmd == 'cmd uimode night no':
        assert exists('scenario-fixture'), args
        put('night', 'no')
        print('Night mode: no')
    elif cmd == ('l=$(am start -n pl.rycerz.wpisnik/.MainActivity 2>&1); s=$?; { '
                 + ' && '.join(f'screencap -p /data/local/tmp/wpisnik-frame-{n}.png' for n in range(1, 7))
                 + '; } >/dev/null 2>&1; c=$?; printf \'%s\\n\' "$l"; '
                 + 'printf \'wpisnik-launch=%s wpisnik-capture=%s\\n\' "$s" "$c"'):
        # The first frame burst: a cold, day-mode start of the app, then six
        # captures; the start's output and status come back apart from theirs.
        assert exists('scenario-fixture') and read('night') == 'no' and exists('stopped'), args
        launch, launch_status, capture_status = 'Starting: Intent { cmp=pl.rycerz.wpisnik/.MainActivity }', 0, 0
        if exists('frame-launch-alias'):
            # Another component whose name only starts like the app's.
            launch = 'Starting: Intent { cmp=pl.rycerz.wpisnik/.MainActivityAlias }'
        if exists('frame-launch-refused'):
            # A refused launch with a zero status.
            launch += ('\nError type 3\nError: Activity class {pl.rycerz.wpisnik/pl.rycerz.wpisnik.MainActivity}'
                       ' does not exist.')
        if exists('frame-launch-failed'):
            # A start that began, then failed with a nonzero status.
            launch += "\nException occurred while executing 'start':\njava.lang.SecurityException: synthetic"
            launch_status = 255
        if exists('frame-capture-fail'):
            capture_status = 1
        else:
            for n in range(1, 7):
                (dev / f'frame-{n}.png').write_bytes(b'\x89PNG\r\n\x1a\n' + f'synthetic frame {n}'.encode())
        print(launch)
        print(f'wpisnik-launch={launch_status} wpisnik-capture={capture_status}')
    elif match := re.fullmatch(r'base64 -w0 /data/local/tmp/wpisnik-frame-([1-6])[.]png', cmd):
        frame = dev / f'frame-{match[1]}.png'
        if read('frame-read-fail').strip() == match[1] or not frame.exists():
            sys.exit('base64: synthetic read failure')
        data = frame.read_bytes()
        if read('frame-not-png').strip() == match[1]:
            data = b'not a picture'
        print(base64.b64encode(data).decode())
    elif match := re.fullmatch(r'rm -f((?: /data/local/tmp/wpisnik-frame-[1-6][.]png)+)', cmd):
        if len(match[1].split()) == 6 and exists('frame-rm-fail-once'):
            remove('frame-rm-fail-once')
            sys.exit('rm: synthetic removal failure')
        for path in match[1].split():
            remove(path.rsplit('/', 1)[1].removeprefix('wpisnik-'))
    elif tokens[:3] == ['cmd', 'connectivity', 'airplane-mode']:
        assert exists('scenario-fixture') and tokens[3:] in (['enable'], ['disable']), tokens
        put('airplane', tokens[3])
        # The default network follows after the given number of reads.
        put('network-lag', read('network-settle', '0'))
    elif cmd == 'dumpsys connectivity':
        assert exists('scenario-fixture'), args
        lag = int(read('network-lag', '0'))
        put('network-lag', str(max(lag - 1, 0)))
        offline_now = read('airplane') == 'enable'
        if lag > 0 or exists('network-kept'):
            offline_now = read('network-state', 'online') == 'offline'
        else:
            put('network-state', 'offline' if offline_now else 'online')
        print('NetworkProviders for: synthetic')
        print('Active default network: ' + ('none' if offline_now else '100'))
        print('Current Networks:')
    elif tokens[:6] == ['cmd', 'package', 'compile', '-m', 'speed', '-f']:
        assert len(tokens) == 7 and exists(tokens[6]), tokens
        print('Success')
    else:
        sys.exit('unrecognised fake shell operation')
else:
    sys.exit('unrecognised fake adb operation')
