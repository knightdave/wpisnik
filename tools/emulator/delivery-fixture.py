"""Check the disposable site's actual delivery order and receipt times."""
from datetime import datetime, timezone
from pathlib import Path
import re
import runpy
import sys
import tempfile

fixture = runpy.run_path(str(Path(__file__).with_name("edit-fixture.py")))
Site = fixture["Site"]
Mismatch = fixture["Mismatch"]
REF = "refs/heads/main"
STORIES = (
    ("Fresh bread", "The shop opened."),
    ("Harbour lights", "A ferry passed."),
    ("Low water", "The rocks appeared."),
    ("First light", "The gulls woke."),
)


def require(ok, reason):
    if not ok:
        raise Mismatch("delivery-" + reason)


def received(log, base, commits):
    # A single push can contain multiple commits. The remote reflog dates each push,
    # independently of the timestamps the writer put into the commits.
    times = []
    previous = base
    for row in log.read_bytes().splitlines():
        match = re.fullmatch(rb"([0-9a-f]{40}) ([0-9a-f]{40}) [^\t]*> ([0-9]+) [+-][0-9]{4}(?:\t.*)?", row)
        if not match:
            raise ValueError("unreadable receipt")
        old, tip, stamp = (value.decode("ascii") for value in match.groups())
        require(old == previous and tip in commits[len(times):], "history")
        times.extend([int(stamp)] * (commits.index(tip) + 1 - len(times)))
        previous = tip
    require(len(times) == len(commits), "history")
    return times


def post(site, parent, commit, position, due, arrival):
    title, detail = STORIES[position]
    path = "src/content/post/" + title.lower().replace(" ", "-") + ".md"
    require(site.git("show", "-s", "--format=%P", commit) == (parent + "\n").encode(), "parent")
    subject = site.git("show", "-s", "--format=%s", commit)
    require(subject == f"post: {title}\n".encode(), "order")
    times = site.git("show", "-s", "--format=%at %ct", commit).split()
    stamp = int(times[0])
    require(stamp == int(times[1]) and (due is None or stamp == due), "date")
    if due is not None:
        require(arrival >= due, "early")
    require(site.git("diff-tree", "-r", "--no-renames", "--name-only", "-z", parent, commit)
            == path.encode() + b"\0", "paths")
    entry = site.git("ls-tree", commit, "--", path)
    match = re.fullmatch(rb"100644 blob ([0-9a-f]{40})\t" + re.escape(path.encode()) + rb"\n", entry)
    require(match, "mode")
    day = datetime.fromtimestamp(stamp, timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    body = f"{title}. {detail}"
    expected = f'---\ntitle: "{title}"\ndescription: "{body}"\npublishDate: {day}\ntags: []\n---\n\n{body}'
    require(site.blob(commit, path) == expected.encode(), "bytes")
    return f"{parent} {commit} {stamp} {arrival} 100644 {match[1].decode()} {path}"


def verify(site, phase, base, times):
    if not re.fullmatch("[0-9a-f]{40}", base):
        raise ValueError("base")
    log = site.path / "logs" / REF
    tip = site.tip()
    if phase == "arm":
        if tip != base or times:
            raise ValueError("start")
        # Only the synthetic bare repo made by mkrepo.sh. Never replace a log.
        folder = site.path
        for part in ("logs", "refs", "heads"):
            folder = folder / part
            folder.mkdir(exist_ok=True)
            if folder.is_symlink():
                raise ValueError("invalid log directory")
        log.touch(exist_ok=False)
        return tip
    count = {"immediate": 1, "due": 3, "natural": 4}[phase]
    if len(times) != (3 if phase == "natural" else 2) or not all(t > 0 and t % 60 == 0 for t in times):
        raise ValueError("expected whole minutes")
    if times[0] <= times[1] or (len(times) == 3 and times[2] <= times[0]):
        raise ValueError("expected reverse due times followed by a later wake")
    commits = site.git("rev-list", "--reverse", f"{base}..{tip}").decode("ascii").splitlines()
    require(len(commits) == count, "count")
    receipts = received(log, base, commits)
    proof = [tip]
    parent = base
    for i, commit in enumerate(commits):
        proof.append(post(site, parent, commit, i, times[i - 1] if i else None, receipts[i]))
        parent = commit
    require(receipts[0] < times[1], "late")
    require(site.tip() == tip, "history")
    return "\n".join(proof)


if __name__ == "__main__":
    try:
        with tempfile.TemporaryDirectory() as work:
            step, directory, start, *deadlines = sys.argv[1:]
            print(verify(Site(Path(directory), work), step, start, list(map(int, deadlines))))
    except Mismatch as failure:
        print(failure)
        sys.exit(1)
    except Exception as error:
        print(str(error), file=sys.stderr)
        sys.exit(2)
