#!/usr/bin/env python3
"""Audit the real Git history reachable from the commit about to become public."""

import os

os.environ['GIT_NO_REPLACE_OBJECTS'] = '1'
# A missing object is an error, not permission to fetch it from a promisor remote.
os.environ['GIT_NO_LAZY_FETCH'] = '1'
os.environ['GIT_ALLOW_PROTOCOL'] = ''

import argparse
import base64
import hashlib
import re
import stat
import subprocess
import sys
from contextlib import contextmanager
from pathlib import Path
from typing import NamedTuple

APPROVED_SIGNERS_SHA256 = '318535ff9186c7d32d5ce9bdde9b69ffaee1dd61098111d709b04d8f5795b2cb'
SIGNERS = b'release/allowed-signers'
NAME_PATTERN = rb'internal-example|private\.test'
NAME = re.compile(NAME_PATTERN, re.IGNORECASE)
PATTERN_FILES = {b'scripts/readme-test.sh', b'scripts/public-audit.py', b'scripts/public-audit-test.sh'}
# The verbatim texts from the licence inventory, not arbitrary notes under licenses/.
DASH_EXEMPT = {
    b'LICENSE', b'licenses/APACHE-LICENSE-2.0', b'licenses/COMMONS-CODEC-NOTICE',
    b'licenses/EDDSA-CC0-1.0', b'licenses/GPL-3.0', b'licenses/JGIT-EDL-1.0',
    b'licenses/SLF4J-MIT', b'licenses/SSHD-NOTICE',
}
PRIVATE_KEY = re.compile(
    rb'^-----BEGIN ([A-Z0-9 -]*PRIVATE KEY)-----\r?\n'
    rb'(?:[A-Za-z0-9+/]+={0,2}\r?\n)+-----END \1-----\r?$', re.MULTILINE,
)
SAFE_PATH = re.compile(rb'[A-Za-z0-9._/@+\-]+')
HEX = re.compile(rb'[a-f0-9]+')
REGULAR = {b'100644', b'100755'}
MODES = {**dict.fromkeys(REGULAR | {b'120000'}, b'blob'), b'160000': b'commit'}


def require(condition):
    if not condition:
        raise ValueError('invalid audit input')


class Arguments(argparse.ArgumentParser):
    def error(self, message):
        # argparse's default error can print untrusted argument values.
        raise ValueError('invalid arguments')


def git(*args, data=None):
    return subprocess.run(['git', *args], input=data, stdout=subprocess.PIPE,
                          stderr=subprocess.DEVNULL, check=True).stdout


def git_line(*args, data=None):
    result = git(*args, data=data)
    require(result.endswith(b'\n'))
    return result[:-1]


def is_oid(value, width):
    return len(value) == width and HEX.fullmatch(value) is not None


@contextmanager
def batch_objects():
    # Stream one object at a time from the sole batch process. Keep only facts,
    # not a copy of the entire object history (or its sensitive contents).
    with subprocess.Popen(['git', 'cat-file', '--batch'], stdin=subprocess.PIPE,
                          stdout=subprocess.PIPE, stderr=subprocess.DEVNULL) as process:
        def read(oid, kind):
            process.stdin.write(oid + b'\n')
            process.stdin.flush()
            line = process.stdout.readline()
            require(line.endswith(b'\n'))
            fields = line[:-1].split(b' ')
            require(len(fields) == 3 and fields[:2] == [oid, kind] and fields[2].isdigit())
            size = int(fields[2])
            content = process.stdout.read(size)
            require(len(content) == size and process.stdout.read(1) == b'\n')
            return content

        try:
            yield read
            process.stdin.close()
            require(process.stdout.read(1) == b'' and process.wait() == 0)
        except BaseException:
            process.kill()
            raise


def tree_entries(commit, width):
    output = git('ls-tree', '-r', '-z', '--full-tree', commit)
    if not output:
        return
    records = output.split(b'\0')
    require(records.pop() == b'')
    paths = set()
    for record in records:
        info, tab, path = record.partition(b'\t')
        mode, kind, oid = info.split(b' ')
        require(tab and path and path not in paths and MODES.get(mode) == kind and is_oid(oid, width))
        paths.add(path)
        yield path, oid, mode, kind


def regular_bytes(path):
    # No symlinks or special files, and no wait on a FIFO substituted for a file.
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, 'rb') as stream:
        require(stat.S_ISREG(os.fstat(stream.fileno()).st_mode))
        return stream.read()


class Signing:
    def __init__(self, directory, width):
        self.hashes = set()
        self.needles = ()
        if directory is not None:
            root = Path(directory)
            require(stat.S_ISDIR(root.lstat().st_mode))
            values = {}
            for path in root.iterdir():
                content = regular_bytes(path)
                oid = git_line('hash-object', '--stdin', data=content)
                require(is_oid(oid, width))
                self.hashes.add(oid)
                if path.name in {'keystore-password.txt', 'wpisnik-release.jks'}:
                    values[path.name] = content
            password, keystore = values['keystore-password.txt'], values['wpisnik-release.jks']
            require(password and keystore)
            self.needles = (password, base64.b64encode(keystore))

    def matches(self, content):
        return any(needle in content for needle in self.needles)


class BlobFacts(NamedTuple):
    private_key: bool
    keystore: bool
    sha256: str
    name: bool
    name_without_pattern: bool
    signing: bool
    dash: bool


def text_has_dash(content):
    # Repository text is UTF-8. Do not treat coincident UTF-8 bytes in binaries as text.
    if b'\0' in content or (b'\xe2\x80\x93' not in content and b'\xe2\x80\x94' not in content):
        return False
    try:
        content.decode('utf-8')
    except UnicodeDecodeError:
        return False
    return True


def blob_facts(content, oid, signing):
    name = bool(NAME.search(content))
    return BlobFacts(
        bool(PRIVATE_KEY.search(content)), content.startswith(b'\xfe\xed\xfe\xed'),
        hashlib.sha256(content).hexdigest(), name,
        name and bool(NAME.search(content.replace(NAME_PATTERN, b''))),
        oid in signing.hashes or signing.matches(content), text_has_dash(content),
    )


def audit(commit, signing_dir, approved):
    # Reject overrides rather than letting them hide the actual repository markers.
    require('GIT_GRAFT_FILE' not in os.environ and 'GIT_SHALLOW_FILE' not in os.environ)
    require(git_line('rev-parse', '--is-shallow-repository') == b'false')
    grafts = git_line('rev-parse', '--git-path', 'info/grafts')
    require(grafts)
    try:
        os.lstat(grafts)
    except FileNotFoundError:
        pass
    else:
        raise ValueError('grafted history')

    tip = git_line('rev-parse', '--verify', '--end-of-options', commit + '^{commit}')
    width = len(tip)
    require(width in (40, 64) and is_oid(tip, width))
    commits = git_line('rev-list', tip).split(b'\n')
    require(commits[0] == tip and all(is_oid(c, width) for c in commits))
    signing = Signing(signing_dir, width)
    cached = {}
    findings = set()
    signer_oid, signer_ok = b'0' * 40, False
    with batch_objects() as read:
        for c in commits:
            _, separator, message = read(c, b'commit').partition(b'\n\n')
            require(separator)
            if PRIVATE_KEY.search(message):
                findings.add(('private-key', c, 'commit'))
            if NAME.search(message):
                findings.add(('name', c, 'commit'))
            if signing.matches(message):
                findings.add(('signing', c, 'commit'))
            for path, oid, mode, kind in tree_entries(c, width):
                path_name, path_signing = bool(NAME.search(path)), signing.matches(path)
                shown = (path.decode('ascii') if SAFE_PATH.fullmatch(path) and not (path_name or path_signing)
                         else 'sha256:' + hashlib.sha256(path).hexdigest())
                if (path.partition(b'/')[0] in {b'.private-notes', b'.private-plans', b'mock'}
                        or path.endswith((b'.jks', b'.keystore', b'.p12', b'.pfx', b'.apk', b'.aab'))):
                    findings.add(('path', oid, shown))
                if path_name:
                    findings.add(('name', oid, shown))
                if path_signing:
                    findings.add(('signing', oid, shown))
                if kind != b'blob':
                    continue  # gitlink targets belong to another repository
                if oid not in cached:
                    cached[oid] = blob_facts(read(oid, b'blob'), oid, signing)
                facts = cached[oid]
                approved_signer = path == SIGNERS and facts.sha256 == approved
                if c == tip and path == SIGNERS:
                    signer_oid, signer_ok = oid, mode in REGULAR and approved_signer
                if facts.private_key:
                    findings.add(('private-key', oid, shown))
                if facts.keystore:
                    findings.add(('keystore', oid, shown))
                if not approved_signer and (facts.name_without_pattern if path in PATTERN_FILES else facts.name):
                    findings.add(('name', oid, shown))
                if facts.signing:
                    findings.add(('signing', oid, shown))
                if c == tip and facts.dash and path not in DASH_EXEMPT:
                    findings.add(('dash', oid, shown))
    if not signer_ok:
        shown_signers = (('sha256:' + hashlib.sha256(SIGNERS).hexdigest()) if signing.matches(SIGNERS)
                         else SIGNERS.decode('ascii'))
        findings.add(('signer', signer_oid, shown_signers))
    return tip, findings


def main():
    parser = Arguments(allow_abbrev=False)
    parser.add_argument('commit')
    parser.add_argument('--signing-dir')
    parser.add_argument('--approved-signers-sha256', default=APPROVED_SIGNERS_SHA256)
    try:
        args = parser.parse_args()
        require(re.fullmatch(r'[a-fA-F0-9]{64}', args.approved_signers_sha256))
        tip, findings = audit(args.commit, args.signing_dir, args.approved_signers_sha256.lower())
    except Exception:
        print('public-audit: unable to complete audit', file=sys.stderr)
        return 2
    for rule, oid, path in sorted(findings):
        print(rule, oid.decode('ascii'), path)
    if findings:
        print(f'public-audit: {len(findings)} findings')
        return 1
    print(f'public-audit: clean {tip.decode("ascii")}')
    return 0


if __name__ == '__main__':
    sys.exit(main())
