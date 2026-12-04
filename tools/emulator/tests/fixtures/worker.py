import os
import signal
import socket
import sys
import time
from pathlib import Path

root = Path(__file__).parent
mode = sys.argv[1]

def identity(pid):
    return (Path('/proc') / str(pid) / 'stat').read_text().rsplit(') ', 1)[1].split()[19]

if mode == 'stop-service':
    pid, start = (root / 'service.worker').read_text().split()
    fd = os.pidfd_open(int(pid))
    assert identity(pid) == start
    signal.pidfd_send_signal(fd, signal.SIGKILL)
    (root / 'service.stopped').touch()
    sys.exit(0)

if mode == 'emulator-sockets':
    servers = [socket.socket() for _ in range(2)]
    for port, server in zip((5554, 5555), servers):
        server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        server.bind(('127.0.0.1', port))
        server.listen()
    (root / 'emulator.ready').write_text(str(os.getpid()))
    while True:
        connections = [servers[1].accept()[0]]
        time.sleep(120)

os.setsid()  # Escape the worker's original process group, including GNU timeout's.
signal.signal(signal.SIGTERM, signal.SIG_IGN)
(root / f'{mode}.worker').write_text(f'{os.getpid()} {identity(os.getpid())}\n')
while True:
    time.sleep(.1)
