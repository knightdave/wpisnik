#!/usr/bin/env python3
"""Audit a publication candidate, including its annotated tags and commit history."""

import argparse
import base64
import hashlib
import os
import re
import stat
import subprocess
import sys
from contextlib import contextmanager
from pathlib import Path
from typing import NamedTuple

APPROVED_SIGNERS_SHA256 = '318535ff9186c7d32d5ce9bdde9b69ffaee1dd61098111d709b04d8f5795b2cb'
SIGNERS = b'release/allowed-signers'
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
PUBLIC_DOT_DIRS = {b'.github', b'.githooks'}
POLICY_ENV = 'WPISNIK_PRIVATE_TERMS_FILE'
REGULAR = {b'100644', b'100755'}
MODES = {**dict.fromkeys(REGULAR | {b'120000'}, b'blob'), b'160000': b'commit', b'040000': b'tree'}


def require(condition):
    if not condition:
        raise ValueError('invalid audit input')


class PolicyError(Exception):
    pass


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
    output = git('ls-tree', '-r', '-t', '-z', '--full-tree', commit)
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


def load_private_terms():
    path = Path(os.environ[POLICY_ENV])
    # Reject policy files inside a Git checkout or its object database.
    resolved = path.resolve(strict=True)
    require(not any((parent / '.git').exists() for parent in resolved.parents))
    for option in ('--absolute-git-dir', '--git-common-dir'):
        git_dir = Path(os.fsdecode(git_line('rev-parse', option))).resolve()
        require(not resolved.is_relative_to(git_dir))
    if git_line('rev-parse', '--is-bare-repository') == b'false':
        worktree = Path(os.fsdecode(git_line('rev-parse', '--show-toplevel'))).resolve()
        require(not resolved.is_relative_to(worktree))
    content = regular_bytes(path).decode('utf-8-sig')
    require('\0' not in content)
    terms = [line.strip().casefold() for line in content.splitlines() if line.strip()]
    require(terms)
    return terms


def has_private_name(content, terms):
    # Preserve invalid bytes as distinct characters, including around a UTF-8 marker.
    folded = content.decode('utf-8', errors='surrogateescape').casefold()
    return any(term in folded for term in terms)


# Only the armored binary payload at the end of a signature is opaque. Keep
# armor headers (e.g. comments) and arbitrary message text visible to the audit.
ARMOR = re.compile(
    rb'(?:^|\n)-----BEGIN (?P<kind>PGP SIGNATURE|SSH SIGNATURE|SIGNED MESSAGE)-----\r?\n'
    rb'(?:[!-9;-~]+:[^\n]*\n)*\r?\n?'
    rb'(?P<payload>(?:[A-Za-z0-9+/]+={0,2}\r?\n)+(?:=[A-Za-z0-9+/]{4}\r?\n)?)'
    rb'-----END (?P=kind)-----\r?\n?\Z'
)


def without_signature_payload(data):
    match = ARMOR.search(data)
    if match:
        return data[:match.start('payload')] + data[match.end('payload'):]
    return data


def published_metadata(record, kind):
    headers, separator, message = record.partition(b'\n\n')
    require(separator)
    if kind == 'tag':
        return headers + separator + without_signature_payload(message)
    fields = re.split(rb'\n(?! )', headers)
    for index, field in enumerate(fields):
        name, space, value = field.partition(b' ')
        if name in {b'gpgsig', b'gpgsig-sha256', b'mergetag'}:
            value = without_signature_payload(value.replace(b'\n ', b'\n'))
            fields[index] = name + space + value
    return b'\n'.join(fields) + separator + message


def blob_facts(content, oid, signing, terms):
    return BlobFacts(
        bool(PRIVATE_KEY.search(content)), content.startswith(b'\xfe\xed\xfe\xed'),
        hashlib.sha256(content).hexdigest(), has_private_name(content, terms),
        oid in signing.hashes or signing.matches(content), text_has_dash(content),
    )


def audit(candidate, signing_dir, approved):
    os.environ['GIT_NO_REPLACE_OBJECTS'] = '1'
    # A missing object is an error, not permission to fetch it from a promisor remote.
    os.environ['GIT_NO_LAZY_FETCH'] = '1'
    os.environ['GIT_ALLOW_PROTOCOL'] = ''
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

    try:
        terms = load_private_terms()
    except (OSError, KeyError, ValueError, RuntimeError) as error:
        raise PolicyError from error
    start = git_line('rev-parse', '--verify', '--end-of-options', candidate + '^{object}')
    tip = git_line('rev-parse', '--verify', '--end-of-options', start + b'^{commit}')
    width = len(tip)
    require(width in (40, 64) and is_oid(tip, width) and is_oid(start, width))
    commits = git_line('rev-list', tip).split(b'\n')
    require(commits[0] == tip and all(is_oid(c, width) for c in commits))
    signing = Signing(signing_dir, width)
    cached = {}
    findings = set()
    ref = git('rev-parse', '--symbolic-full-name', '--verify', '--end-of-options', candidate).rstrip(b'\n')
    if ref.startswith(b'refs/tags/'):
        name = ref.removeprefix(b'refs/tags/')
        if has_private_name(name, terms):
            findings.add(('name', start, 'tag'))
        if signing.matches(name):
            findings.add(('signing', start, 'tag'))

    def check_metadata(record, oid, kind):
        data = published_metadata(record, kind)
        if PRIVATE_KEY.search(data):
            findings.add(('private-key', oid, kind))
        if has_private_name(data, terms):
            findings.add(('name', oid, kind))
        if signing.matches(data):
            findings.add(('signing', oid, kind))

    signer_oid, signer_ok = b'0' * width, False
    with batch_objects() as read:
        current = start
        while current != tip:
            record = read(current, b'tag')
            check_metadata(record, current, 'tag')
            header = record.split(b'\n', 1)[0]
            key, _, current = header.partition(b' ')
            require(key == b'object' and is_oid(current, width))
        for c in commits:
            check_metadata(read(c, b'commit'), c, 'commit')
            for path, oid, mode, kind in tree_entries(c, width):
                path_name, path_signing = has_private_name(path, terms), signing.matches(path)
                shown = (path.decode('ascii') if SAFE_PATH.fullmatch(path) and not (path_name or path_signing)
                         else 'sha256:' + hashlib.sha256(path).hexdigest())
                parts = path.split(b'/')
                dirs = parts[:-1] if kind == b'blob' else parts
                if (parts[0].lower() == b'mock'
                        or any(name.startswith(b'.') and (i != 0 or name not in PUBLIC_DOT_DIRS)
                               for i, name in enumerate(dirs))
                        or path.lower().endswith((b'.jks', b'.keystore', b'.p12', b'.pfx', b'.apk', b'.aab'))):
                    findings.add(('path', oid, shown))
                if path_name:
                    findings.add(('name', oid, shown))
                if path_signing:
                    findings.add(('signing', oid, shown))
                if kind != b'blob':
                    continue  # ls-tree traverses directories and lists gitlinks without following them
                if oid not in cached:
                    cached[oid] = blob_facts(read(oid, b'blob'), oid, signing, terms)
                facts = cached[oid]
                approved_signer = path == SIGNERS and facts.sha256 == approved
                if c == tip and path == SIGNERS:
                    signer_oid, signer_ok = oid, mode in REGULAR and approved_signer
                if facts.private_key:
                    findings.add(('private-key', oid, shown))
                if facts.keystore:
                    findings.add(('keystore', oid, shown))
                if facts.name:
                    findings.add(('name', oid, shown))
                if facts.signing:
                    findings.add(('signing', oid, shown))
                if c == tip and facts.dash and path not in DASH_EXEMPT:
                    findings.add(('dash', oid, shown))
    if not signer_ok:
        sensitive = signing.matches(SIGNERS) or has_private_name(SIGNERS, terms)
        shown_signers = 'sha256:' + hashlib.sha256(SIGNERS).hexdigest() if sensitive else SIGNERS.decode('ascii')
        findings.add(('signer', signer_oid, shown_signers))
    return tip, findings


def main():
    parser = Arguments(allow_abbrev=False)
    parser.add_argument('candidate', help='commit or annotated tag to audit')
    parser.add_argument('--signing-dir')
    parser.add_argument('--approved-signers-sha256', default=APPROVED_SIGNERS_SHA256)
    try:
        args = parser.parse_args()
        require(re.fullmatch(r'[a-fA-F0-9]{64}', args.approved_signers_sha256))
        tip, findings = audit(args.candidate, args.signing_dir, args.approved_signers_sha256.lower())
    except PolicyError:
        print(f'public-audit: {POLICY_ENV} must name a readable, nonempty UTF-8 marker file outside Git',
              file=sys.stderr)
        return 2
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
