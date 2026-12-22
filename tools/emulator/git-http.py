#!/usr/bin/env python3
"""Loopback TLS smart Git HTTP for the two synthetic repositories."""

import base64
import hashlib
import hmac
import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import os
from pathlib import Path
import re
import ssl
import subprocess
import sys
import time


# The largest fixture push is much smaller than this limit.
MAX_BODY = 16 * 1024 * 1024
SERVICES = ('git-upload-pack', 'git-receive-pack')
REPOS = ('site.git', 'nofilter.git')
ROUTES = {}
for repo in REPOS:
    for service in SERVICES:
        route = f'/{repo}/info/refs'
        ROUTES['GET', f'{route}?service={service}'] = (repo, route, f'service={service}', '')
        route = f'/{repo}/{service}'
        ROUTES['POST', route] = (repo, route, '', f'application/x-{service}-request')


class BadBody(Exception):
    pass


class Handler(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'
    timeout = 15
    route = '-'
    framing = 'none'
    user = '-'

    def log_message(self, _format, *_args):
        # The default logger prints the raw request line and parser errors.
        pass

    def reply(self, status, headers=(), body=b''):
        method = self.command if self.command in ('GET', 'POST') else '-'
        self.server.log.write(f'{time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())} '
                              f'{method} {self.route} {status} {self.user} framing={self.framing}\n')
        self.close_connection = True
        self.send_response(status)
        for name, value in headers:
            self.send_header(name, value)
        self.send_header('Content-Length', str(len(body)))
        self.send_header('Connection', 'close')
        self.end_headers()
        if body:
            self.wfile.write(body)

    def send_error(self, code, message=None, explain=None):
        self.reply(code)

    def read_exact(self, size):
        buf = self.rfile.read(size)
        if len(buf) != size:
            raise BadBody
        return buf

    def read_body(self):
        enc = self.headers.get_all('Transfer-Encoding', [])
        lengths = self.headers.get_all('Content-Length', [])
        if enc:
            if [x.lower() for x in enc] != ['chunked'] or lengths:
                raise BadBody
            self.framing = 'chunked'
            out = bytearray()
            while True:
                line = self.rfile.readline(1025)
                match = re.fullmatch(rb'([0-9A-Fa-f]{1,8})(?:;[^\r\n]*)?\r\n', line)
                if not match or len(line) > 1024:
                    raise BadBody
                size = int(match[1], 16)
                if size == 0:
                    budget = 8192
                    while budget > 0:
                        trailer = self.rfile.readline(budget + 1)
                        if not trailer.endswith(b'\r\n') or len(trailer) > budget:
                            raise BadBody
                        if trailer == b'\r\n':
                            return out
                        budget -= len(trailer)
                    raise BadBody
                if size > MAX_BODY - len(out):
                    raise BadBody
                out.extend(self.read_exact(size))
                if self.read_exact(2) != b'\r\n':
                    raise BadBody
        if len(lengths) != 1 or not re.fullmatch(r'[0-9]{1,8}', lengths[0]):
            raise BadBody
        self.framing = 'length'
        size = int(lengths[0])
        if size > MAX_BODY:
            raise BadBody
        if not size:
            return b''
        first = self.read_exact(1)
        # Correlate a live connection with a server-side body read, not just
        # a sent client packet. The peer port and fixed route are not secrets.
        self.server.log.write(f'BODY-READ {self.route} peer-port={self.client_address[1]}\n')
        return first + self.read_exact(size - 1)

    def authenticated(self):
        auth = self.headers.get_all('Authorization', [])
        if len(auth) != 1:
            return False
        scheme, _, token = auth[0].partition(' ')
        return scheme.lower() == 'basic' and hmac.compare_digest(token.encode('latin-1'), self.server.token)

    def photo(self, state):
        """One upload for the disposable site. No Git credential belongs here."""
        if self.headers.get_all('Authorization') or self.headers.get_all('Cookie'):
            self.reply(403)
            return
        try:
            body = self.read_body()
            with (state / 'events').open('a') as events:
                if self.command == 'POST' and self.path == '/photos/objects/batch':
                    request = json.loads(body)
                    item, = request['objects']
                    oid, size = item['oid'], item['size']
                    if (not re.fullmatch('[a-f0-9]{64}', oid) or type(size) is not int or
                            not 0 < size <= MAX_BODY or request['operation'] != 'upload' or
                            request['transfers'] != ['basic'] or request['ref']['name'] != 'refs/heads/main'):
                        raise BadBody
                    if not (state / 'available').is_file():
                        print('missing', file=events, flush=True)
                        self.reply(404)
                        return
                    with (state / 'request').open('x') as pending:
                        print(oid, size, file=pending)
                    print('batch', file=events, flush=True)
                    href = f'https://127.0.0.1:{self.server.server_port}/photos/{oid}'
                    row = dict(oid=oid, size=size, actions={'upload': {'href': href}})
                    payload = json.dumps(dict(transfer='basic', objects=[row])).encode()
                    self.reply(200, [('Content-Type', 'application/vnd.git-lfs+json')], payload)
                elif self.command == 'PUT' and self.path == '/photos/' + hashlib.sha256(body).hexdigest():
                    oid = hashlib.sha256(body).hexdigest()
                    if (state / 'request').read_text() != f'{oid} {len(body)}\n':
                        raise BadBody
                    with (state / 'photo').open('xb') as output:
                        output.write(body)
                    print('put', oid, len(body), file=events, flush=True)
                    self.reply(200)
                else:
                    self.reply(404)
        except (BadBody, KeyError, TypeError, ValueError, RecursionError):
            self.reply(400)
        except OSError:
            self.reply(500)

    def handle_git(self):
        state = self.server.root / 'publishing'
        if self.path.startswith('/photos/') and state.is_dir():
            self.photo(state)
            return
        route = ROUTES.get((self.command, self.path))
        if route:
            self.route = route[1]
        if not self.authenticated():
            self.reply(401, [('WWW-Authenticate', 'Negotiate'), ('WWW-Authenticate', 'Basic realm="git"')])
            return
        self.user = self.server.user
        if not route:
            self.reply(404)
            return
        repo, _, query, content_type = route
        target = self.server.root / repo
        try:
            available = target.resolve(strict=True) == target and target.is_dir()
        except (OSError, RuntimeError):
            available = False
        if not available:
            self.reply(404)
            return
        body = b''
        if self.command == 'POST':
            if self.headers.get_all('Content-Type', []) != [content_type]:
                self.reply(415)
                return
            try:
                body = self.read_body()
            except BadBody:
                self.reply(400)
                return

        env = {
            'PATH': os.environ['PATH'], 'HOME': self.server.home, 'LC_ALL': 'C',
            'GIT_CONFIG_NOSYSTEM': '1', 'GIT_CONFIG_GLOBAL': '/dev/null', 'GIT_TERMINAL_PROMPT': '0',
            'GIT_PROJECT_ROOT': str(self.server.root), 'GIT_HTTP_EXPORT_ALL': '1',
            'REQUEST_METHOD': self.command, 'QUERY_STRING': query, 'PATH_INFO': self.route,
            'CONTENT_TYPE': content_type, 'CONTENT_LENGTH': str(len(body)),
            'REMOTE_USER': self.user, 'REMOTE_ADDR': self.client_address[0],
        }
        encoding = self.headers.get_all('Content-Encoding', [])
        if encoding:
            if len(encoding) != 1 or encoding[0] not in ('gzip', 'x-gzip', 'identity'):
                self.reply(415)
                return
            env['HTTP_CONTENT_ENCODING'] = encoding[0]
        proto = self.headers.get_all('Git-Protocol', [])
        if len(proto) == 1 and re.fullmatch(r'version=[012]', proto[0]):
            env['GIT_PROTOCOL'] = proto[0]
        try:
            # Do not log stdout/stderr from CGI. They can contain client data.
            result = subprocess.run(['git', 'http-backend'], input=body, stdout=subprocess.PIPE,
                                    stderr=subprocess.DEVNULL, env=env, timeout=30, check=True)
            status, headers, payload = cgi_response(result.stdout)
        except (OSError, subprocess.SubprocessError, ValueError):
            self.reply(502)
            return
        self.reply(status, headers, payload)

    do_GET = do_POST = handle_git

    def do_PUT(self):
        if self.path.startswith('/photos/'):
            self.handle_git()
        else:
            self.reply(501)


def cgi_response(data):
    head, sep, body = data.partition(b'\r\n\r\n')
    if not sep:
        head, sep, body = data.partition(b'\n\n')
    if not sep:
        raise ValueError('missing CGI headers')
    status = 200
    headers = []
    for line in head.decode('latin-1').splitlines():
        name, sep, value = line.partition(':')
        if not sep:
            raise ValueError('malformed CGI header')
        if name.lower() == 'status':
            status = int(value.split()[0])
            if not 200 <= status <= 599:
                raise ValueError('invalid CGI status')
        elif name.lower() in ('content-type', 'cache-control', 'expires', 'pragma', 'last-modified'):
            headers.append((name, value.strip()))
    return status, headers, body


class Server(ThreadingHTTPServer):
    allow_reuse_address = True

    def handle_error(self, _request, _client_address):
        # TLS disconnects and socket/parse exceptions must not print request data.
        pass


def main(root, port, user, password_file, tls, home):
    root = Path(root)
    if root != root.resolve(strict=True) or not re.fullmatch(r'[a-z][a-z0-9-]*', user):
        raise ValueError('invalid fixture configuration')
    password = Path(password_file).read_bytes().rstrip(b'\n')
    if not re.fullmatch(rb'[A-Za-z0-9]{20}', password):
        raise ValueError('invalid fixture password')
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.load_cert_chain(Path(tls) / 'server.pem', Path(tls) / 'server.key')
    with open(root.parent / 'http.log', 'a', buffering=1, encoding='ascii') as log:
        with Server(('127.0.0.1', int(port)), Handler) as server:
            server.root, server.user, server.home, server.log = root, user, home, log
            server.token = base64.b64encode(user.encode('ascii') + b':' + password)
            # Each worker handles its own handshake; one idle connection cannot
            # block accept() for all other clients.
            server.socket = ctx.wrap_socket(server.socket, server_side=True, do_handshake_on_connect=False)
            log.write('READY HTTPS\n')
            server.serve_forever()


if __name__ == '__main__':
    try:
        main(*sys.argv[1:])
    except (OSError, ValueError, TypeError):
        print('wpisnik-http: fixture server startup failed', file=sys.stderr)
        sys.exit(1)
