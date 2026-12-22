"""Seed two disposable repositories and validate their histories, including rejected receives."""

import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

PHASES = ("base", "untrusted", "missing", "uploaded", "paused", "finished")
# The rotated JPEG in share-photos produces this same WebP on both pinned images.
IMAGE = "a0f82491f6f826aa44e1e288ba4bb697676c96659836254401bcfe69e4c7ddf1"
MAIN = "refs/heads/main"
PREVIEW = "refs/heads/preview"


class Mismatch(Exception):
    """The published result doesn't match the expected change."""


def require(ok, reason):
    if not ok:
        raise Mismatch(reason)


def post(title, body, text, suffix=""):
    match = re.fullmatch(r'---\ntitle: "' + re.escape(title) + r'"\ndescription: "' + re.escape(body) +
                         r'"\npublishDate: \d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ\ntags: \[\]\n---\n\n' +
                         re.escape(body + suffix), text)
    require(match, "post-bytes")


def check(history, through="finished"):
    """Check the recorded prefix after each phase and the complete chain in bundle_ok."""
    base = history["base"]
    start, old = base["site"], base["child"]
    site, child, link = start, old, old
    events = []
    for phase in PHASES:
        row = history[phase]
        refs = row["refs"]
        require(len(refs) == 2 and refs == base["refs"] and row["theme"] == base["theme"], "unrelated-ref")
        for oid in [row["site"], row["child"], row["link"], row["theme"], *refs]:
            require(re.fullmatch("[0-9a-f]{40}", oid), "object-id")
        change = row["change"]
        if phase in ("base", "untrusted", "missing"):
            require(change is None, "early-write")
            if phase == "missing":
                events.append("missing")
        elif phase == "uploaded":
            site = row["site"]
            require(site != start and change and change[0] == start, "photo-history")
            files = change[1]
            path = "public/images/quiet-bay-1.webp"
            require(set(files) == {path, "src/content/post/quiet-bay.md"}, "photo-files")
            pointer = re.fullmatch(r"version https://git-lfs.github.com/spec/v1\noid sha256:" +
                                   IMAGE + r"\nsize ([1-9][0-9]*)\n", files[path])
            require(pointer, "pointer")
            receipt = f"{IMAGE} {pointer[1]}"
            post("Quiet bay", "Quiet bay. Two small boats.", files["src/content/post/quiet-bay.md"],
                 "\n\n![](/images/quiet-bay-1.webp)\n")
            events += ["batch", f"put {receipt}", f"site.git {start} {site} {MAIN} {receipt} accept"]
        elif phase == "paused":
            child = row["child"]
            path = "src/content/post/rain-on-the-pier.md"
            require(child != old and change and change[0] == old and set(change[1]) == {path}, "folder-history")
            post("Rain on the pier", "Rain on the pier. Nobody fished.", change[1][path])
            events.append(f"nofilter.git {old} {child} {PREVIEW} {receipt} accept")
            reject = row["events"][-1]
            require(re.fullmatch(fr"site\.git {site} [0-9a-f]{{40}} {MAIN} {receipt} refuse", reject),
                    "parent-refusal")
            events.append(reject)
        elif phase == "finished":
            link = child
            require(row["site"] != site and change == [site, {"writing": child}], "parent-change")
            events.append(f"site.git {site} {row['site']} {MAIN} {receipt} accept")
            site = row["site"]
        require((row["site"], row["child"], row["link"]) == (site, child, link), "tips")
        require(events == row["events"], "receive-order")
        if phase == through:
            return
    raise ValueError("unknown phase")


# Read the stored object in the receive hook, before Git changes any ref. The
# fixture intentionally rejects exactly the site update in the paused phase.
HOOK = r'''
import hashlib, sys
from pathlib import Path
repo = Path.cwd()
state = repo.parent / "publishing"
update, = sys.stdin.read().splitlines()
refuse = repo.name == "site.git" and (state / "pause").exists()
obj = state / "photo"
data = obj.read_bytes() if obj.exists() else b""
with (state / "events").open("a") as log:
    print(repo.name, update, hashlib.sha256(data).hexdigest(), len(data),
          "refuse" if refuse else "accept", file=log)
sys.exit(int(refuse))
'''


class Repo:
    def __init__(self, path, scratch):
        if path.is_symlink() or not path.is_dir():
            raise ValueError("fixture path")
        self.path = path
        self.env = dict(PATH=os.environ["PATH"], HOME=str(scratch), LC_ALL="C", GIT_CONFIG_NOSYSTEM="1",
                        GIT_CONFIG_GLOBAL="/dev/null", GIT_NO_REPLACE_OBJECTS="1", GIT_TERMINAL_PROMPT="0",
                        GIT_INDEX_FILE=str(scratch / "index"))
        if self.git("rev-parse", "--is-bare-repository") != "true" or self.git("show", MAIN + ":README.md") != "# Site fixture":
            raise ValueError("expected disposable repositories")

    def git(self, *args, data=b""):
        return subprocess.run(["git", "--git-dir", str(self.path), "-c", "core.hooksPath=/dev/null", *args],
                              env=self.env, input=data, stdout=subprocess.PIPE, timeout=10,
                              check=True).stdout.decode("utf-8").rstrip("\n")

    def refs(self):
        names = self.git("for-each-ref", "--format=%(refname)")
        require(names == MAIN + "\n" + PREVIEW, "branch")
        return [self.git("rev-parse", "--verify", ref) for ref in (MAIN, PREVIEW)]

    def entry(self, tip, path):
        line = self.git("ls-tree", tip, "--", path)
        match = re.fullmatch(r"(160000 commit|100644 blob) ([0-9a-f]{40})\t" + re.escape(path), line)
        require(match and (match[1] == "160000 commit") == (path in ("writing", "theme")), "tree-mode")
        if match[1] == "160000 commit":
            return match[2]
        require(int(self.git("cat-file", "-s", match[2])) < 4096, "oversize-file")
        data = subprocess.check_output(["git", "--git-dir", str(self.path), "cat-file", "blob", match[2]],
                                       env=self.env, timeout=10)
        try:
            return data.decode("utf-8")
        except UnicodeDecodeError as error:
            raise Mismatch("encoding") from error

    def change(self, tip, allowed):
        line = self.git("rev-list", "--parents", "-1", tip).split()
        require(len(line) == 2, "commit-parents")
        parent = line[1]
        paths = self.git("diff-tree", "-r", "--no-renames", "--name-only", parent, tip).splitlines()
        require(set(paths) == allowed, "paths")
        return [parent, {path: self.entry(tip, path) for path in paths}]

    def hook(self):
        hooks = self.path / "hooks"
        hooks.mkdir(exist_ok=True)
        path = hooks / "pre-receive"
        with path.open("x") as f:
            f.write("#!" + sys.executable + " -I\n" + HOOK)
        path.chmod(0o700)

    def seed(self, child, port):
        parent, _ = self.refs()
        if self.git("show", "-s", "--format=%s", parent) != "Edit the last post" or not 1 <= int(port) <= 65535:
            raise ValueError("fixture seed")
        self.git("read-tree", parent)
        files = {
            ".gitmodules": ('[submodule "writing"]\n\tpath = writing\n\turl = ../nofilter.git\n\tbranch = preview\n'
                            '[submodule "theme"]\n\tpath = theme\n\turl = ../unused.git\n'),
            ".lfsconfig": f"[lfs]\n\turl = https://127.0.0.1:{port}/photos\n",
            ".gitattributes": "public/images/*.webp filter=lfs\n",
        }
        for path, data in files.items():
            oid = self.git("hash-object", "-w", "--stdin", data=data.encode())
            self.git("update-index", "--add", "--cacheinfo", "100644", oid, path)
        for path, pin in (("writing", child.refs()[1]), ("theme", parent)):
            self.git("update-index", "--add", "--cacheinfo", "160000", pin, path)
        commit = self.git("-c", "user.name=Site fixture", "-c", "user.email=site@example.invalid",
                          "commit-tree", self.git("write-tree"), "-p", parent, "-m", "Connect writing and photos")
        self.git("update-ref", MAIN, commit, parent)
        child.git("config", "uploadpack.allowFilter", "true")
        print(commit)


def evidence(prefix, phase):
    return Path(f"{prefix}-{phase}-server.txt")


def main(phase, prefix, root=None, arg=None):
    if phase == "verify":
        check({p: json.loads(evidence(prefix, p).read_text()) for p in PHASES})
        return
    root = Path(root).resolve(strict=True)
    state = root / "publishing"
    with tempfile.TemporaryDirectory() as tmp:
        site, child = (Repo(root / name, Path(tmp)) for name in ("site.git", "nofilter.git"))
        if phase == "seed":
            site.seed(child, arg)
            return
        if phase == "base":
            state.mkdir()
            (state / "events").touch(exist_ok=False)
            site.hook()
            child.hook()
        main_tip, preview = site.refs()
        other, tip = child.refs()
        if phase == "base" and (main_tip != arg or tip != site.entry(main_tip, "writing")):
            raise ValueError("fixture baseline")
        change = None
        if phase == "uploaded":
            change = site.change(main_tip, {"public/images/quiet-bay-1.webp", "src/content/post/quiet-bay.md"})
        elif phase == "paused":
            change = child.change(tip, {"src/content/post/rain-on-the-pier.md"})
        elif phase == "finished":
            change = site.change(main_tip, {"writing"})
        row = dict(site=main_tip, child=tip, link=site.entry(main_tip, "writing"), theme=site.entry(main_tip, "theme"),
                   refs=[preview, other], events=(state / "events").read_text().splitlines(), change=change)
        with evidence(prefix, phase).open("x") as f:
            print(json.dumps(row, sort_keys=True), file=f)
        check({p: json.loads(evidence(prefix, p).read_text()) for p in PHASES[:PHASES.index(phase) + 1]}, phase)
        if phase == "missing":
            (state / "available").touch(exist_ok=False)
        elif phase == "uploaded":
            (state / "pause").touch(exist_ok=False)
        elif phase == "paused":
            (state / "pause").unlink()


if __name__ == "__main__":
    try:
        main(*sys.argv[1:])
    except Mismatch as error:
        print("CHECK_FAILED publishing-" + str(error))
        sys.exit(1)
    except (OSError, ValueError, TypeError, IndexError, KeyError, subprocess.SubprocessError):
        print("HARNESS_ERROR publishing-evidence")
        sys.exit(2)
