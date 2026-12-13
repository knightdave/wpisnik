"""Prepare a synthetic branch and check each published change against its pinned parent."""
import os
from pathlib import Path
import re
import struct
import subprocess
import sys
import tempfile
import zlib

POST = "src/content/post/post-12.md"
NEIGHBOUR = "src/content/post/post-11.md"
SHARED = "public/media/tide-shared.png"
UNUSED = "public/media/tide-local.png"
REF = "refs/heads/main"
IMAGES = b"\n![Waves](/media/tide-shared.png)\n\n![Pier](/media/tide-local.png)\n"
ORIGINAL = b'title: "Post 12"'
REMOTE = b'title: "High water"'
EDITED = b'title: "Low tide"'
DESCRIPTION = b'description: "Entry 12"'
OTHER_DESCRIPTION = b'description: "Remote entry"'


class Mismatch(Exception):
    """The application did not leave the expected history."""


def require(condition, reason):
    if not condition:
        raise Mismatch(reason)


def pixel(rgb):
    def chunk(name, data):
        return struct.pack(">I", len(data)) + name + data + struct.pack(">I", zlib.crc32(name + data))
    header = struct.pack(">IIBBBBB", 1, 1, 8, 2, 0, 0, 0)
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header) +
            chunk(b"IDAT", zlib.compress(b"\0" + rgb)) + chunk(b"IEND", b""))


class Site:
    def __init__(self, path, scratch):
        if path.name != "site.git" or path.is_symlink() or not path.is_dir():
            raise ValueError("fixture path")
        self.path = path.resolve()
        self.env = dict(PATH=os.environ["PATH"], HOME=str(scratch), LC_ALL="C", GIT_CONFIG_NOSYSTEM="1",
                        GIT_CONFIG_GLOBAL="/dev/null", GIT_NO_REPLACE_OBJECTS="1", GIT_TERMINAL_PROMPT="0",
                        GIT_INDEX_FILE=str(Path(scratch) / "index"))
        if self.git("rev-parse", "--is-bare-repository") != b"true\n" or self.blob(REF, "README.md") != b"# Site fixture\n":
            raise ValueError("expected the disposable test site")

    def git(self, *args, data=b""):
        return subprocess.run(["git", "--git-dir", str(self.path), "-c", "core.hooksPath=/dev/null", *args],
                              env=self.env, input=data, stdout=subprocess.PIPE, timeout=10, check=True).stdout

    def tip(self):
        return self.git("rev-parse", "--verify", REF).decode("ascii").strip()

    def blob(self, commit, path):
        return self.git("cat-file", "blob", commit + ":" + path)

    def commit(self, parent, message, changes):
        self.git("read-tree", parent)
        for path, data in changes.items():
            oid = self.git("hash-object", "-w", "--stdin", data=data).decode("ascii").strip()
            self.git("update-index", "--add", "--cacheinfo", "100644", oid, path)
        tree = self.git("write-tree").decode("ascii").strip()
        tip = self.git("-c", "user.name=Wpisnik fixture", "-c", "user.email=fixture@example.invalid",
                       "commit-tree", tree, "-p", parent, "-m", message).decode("ascii").strip()
        self.git("update-ref", REF, tip, parent)
        return tip

    def seed(self, parent):
        original = self.blob(parent, POST)
        if (self.git("log", "-1", "--format=%s", parent) != b"Edit the last post\n" or
                original.count(ORIGINAL) != 1 or self.git("ls-tree", parent, SHARED, UNUSED)):
            raise ValueError("unexpected starting tree")
        neighbour = self.blob(parent, NEIGHBOUR)
        return self.commit(parent, "Add two photos and share one", {
            POST: original + IMAGES,
            NEIGHBOUR: neighbour + b"\n![Shared](/media/tide-shared.png)\n",
            SHARED: pixel(b"\x22\x88\xaa"), UNUSED: pixel(b"\xee\xbb\x66"),
        })

    def advance(self, parent):
        source = self.blob(parent, POST)
        if source.count(ORIGINAL) != 1 or source.count(DESCRIPTION) != 1 or not source.endswith(IMAGES):
            raise ValueError("unexpected post before concurrent edit")
        changed = source.replace(ORIGINAL, REMOTE).replace(DESCRIPTION, OTHER_DESCRIPTION)
        return self.commit(parent, "Change title and description from another client", {POST: changed})

    def check(self, phase, parent):
        tip = self.tip()
        require(self.git("rev-list", "--parents", "-1", tip).split() == [tip.encode(), parent.encode()], "edit-parent")
        deleting = phase == "deleted"
        subject = b"delete: Low tide" if deleting else b"edit: Low tide"
        require(self.git("log", "-1", "--format=%s", tip).rstrip(b"\n") == subject, "edit-subject")
        diff = self.git("diff-tree", "-r", "--no-renames", "--name-status", "-z", parent, tip)
        expected = ["D", UNUSED, "D", POST] if deleting else ["M", POST]
        require(diff == ("\0".join(expected) + "\0").encode(), "edit-paths")
        require(self.blob(tip, SHARED) == pixel(b"\x22\x88\xaa") and
                b"![Shared](/media/tide-shared.png)" in self.blob(tip, NEIGHBOUR), "edit-shared")
        if not deleting:
            before = self.blob(parent, POST)
            if before.count(REMOTE) != 1 or before.count(OTHER_DESCRIPTION) != 1 or not before.endswith(IMAGES):
                raise ValueError("unexpected competing version")
            expected = before.replace(REMOTE, EDITED).replace(OTHER_DESCRIPTION, DESCRIPTION)
            require(self.blob(tip, POST) == expected, "edit-bytes")
            require(self.git("ls-tree", tip, POST).startswith(b"100644 blob "), "edit-mode")
        return tip


def main(phase, repo, parent):
    if not re.fullmatch("[0-9a-f]{40}", parent):
        raise ValueError("expected pinned fixture commit")
    with tempfile.TemporaryDirectory() as scratch:
        site = Site(Path(repo), scratch)
        if phase == "seed":
            if site.tip() != parent:
                raise ValueError("unexpected initial tip")
            return site.seed(parent)
        if phase in ("advance", "unrelated", "unchanged"):
            require(site.tip() == parent, "edit-premature")
            if phase == "unrelated":
                return site.commit(parent, "Add an independent note", {"note.txt": b"Elsewhere.\n"})
            if phase == "advance":
                return site.advance(parent)
            return parent
        if phase in ("updated", "deleted"):
            return site.check(phase, parent)
        raise ValueError("unknown fixture step")


if __name__ == "__main__":
    try:
        print(main(*sys.argv[1:]))
    except Mismatch as failure:
        print(failure)
        sys.exit(1)
    except Exception as error:
        print(str(error), file=sys.stderr)
        sys.exit(2)
