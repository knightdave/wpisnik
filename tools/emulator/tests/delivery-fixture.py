"""Verify scheduled posts against actual Git history, including pushes with more than one commit."""
from datetime import datetime, timezone
from pathlib import Path
import runpy
import subprocess
import sys
import tempfile

tools = Path(__file__).resolve().parents[1]
Site = runpy.run_path(str(tools / "edit-fixture.py"))["Site"]
checker = tools / "delivery-fixture.py"
minute = 1800000000
later, earlier, natural = minute + 300, minute + 240, minute + 1200
stories = [
    ("Fresh bread", "The shop opened.", minute),
    ("Harbour lights", "A ferry passed.", later),
    ("Low water", "The rocks appeared.", earlier),
    ("First light", "The gulls woke.", natural),
]


def check(phase, *times, error=None):
    command = [sys.executable, "-IB", str(checker), phase, str(repo), base, *map(str, times)]
    result = subprocess.run(command, capture_output=True, text=True, timeout=20)
    if error is not None:
        if result.returncode != 1 or result.stdout.strip() != error:
            raise RuntimeError(f"{phase} wanted {error}, got {result}")
    elif result.returncode or result.stdout.splitlines()[0] != site.tip():
        raise RuntimeError(f"{phase} failed: {result}")
    return result.stdout


def date(seconds):
    return datetime.fromtimestamp(seconds, timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def commit(parent, i, extra=b"", wrong_time=False):
    title, detail, scheduled = stories[i]
    stamp = scheduled - int(wrong_time)
    site.env["GIT_COMMITTER_DATE"] = site.env["GIT_AUTHOR_DATE"] = date(stamp)
    path = "src/content/post/" + title.lower().replace(" ", "-") + ".md"
    text = (f'---\ntitle: "{title}"\ndescription: "{title}. {detail}"\n'
            f'publishDate: {date(scheduled)}\ntags: []\n---\n\n{title}. {detail}')
    site.git("read-tree", parent)
    blob = site.git("hash-object", "-w", "--stdin", data=text.encode() + extra).decode().strip()
    site.git("update-index", "--add", "--cacheinfo", "100644", blob, path)
    tree = site.git("write-tree").decode().strip()
    return site.git("commit-tree", tree, "-p", parent, "-m", f"post: {title}").decode().strip()


def receive(*indexes, at, **options):
    # The server records only the last tip of a batch. Preserve its own receipt time.
    tip = parent = site.tip()
    for i in indexes:
        tip = commit(tip, i, **options)
    site.env["GIT_COMMITTER_DATE"] = date(at)
    site.git("update-ref", "-m", "push", "refs/heads/main", tip, parent)


with tempfile.TemporaryDirectory() as work:
    root = Path(work)
    subprocess.run(["bash", str(tools / "mkrepo.sh"), str(root / "server")], check=True, timeout=30)
    repo = root / "server/site.git"
    site = Site(repo, root)
    site.env.update(GIT_COMMITTER_NAME="Server", GIT_COMMITTER_EMAIL="server@example.invalid",
                    GIT_AUTHOR_NAME="Writer", GIT_AUTHOR_EMAIL="writer@example.invalid")
    base = site.tip()
    arm = check("arm")
    receive(0, at=minute + 10)
    first = site.tip()
    early_proof = check("immediate", later, earlier)
    log = repo / "logs/refs/heads/main"
    first_entry = log.read_bytes()

    def rewind():
        site.git("update-ref", "refs/heads/main", first, site.tip())
        log.write_bytes(first_entry)

    receive(1, 2, at=later - 1)
    check("due", later, earlier, error="delivery-early")
    rewind()
    receive(2, 1, at=later + 5)
    check("due", later, earlier, error="delivery-order")
    rewind()
    receive(1, 2, at=later + 5, extra=b"\n")
    check("due", later, earlier, error="delivery-bytes")
    rewind()
    receive(1, at=later + 5, wrong_time=True)
    receive(2, at=later + 6)
    check("due", later, earlier, error="delivery-date")
    rewind()
    receive(1, 2, at=later + 5)
    check("immediate", later, earlier, error="delivery-count")
    due_proof = check("due", later, earlier)
    before = site.tip()
    receive(3, at=natural + 3)
    proof = check("natural", later, earlier, natural)
    if len(proof.splitlines()) != 5 or str(natural + 3) not in proof:
        raise RuntimeError("missing receipt evidence")
    verify = runpy.run_path(str(tools / "check-delivery.py"))["verify"]
    prefix = root / "min-scenario"

    def save(name, value):
        Path(f"{prefix}-{name}.txt").write_text(value)

    save("arm-server", arm)
    save("withdraw-server", arm)
    save("withdraw", f"WPISNIK-CHECK 1 PASS undo-time: cancelled={minute-120}\n"
                     f"WPISNIK-CHECK 2 PASS edit-time: edited={minute-60}\n"
                     f"WPISNIK-CHECK 3 PASS still-drafts: retained={minute-30}\n")
    save("awake-server", proof)
    log = "job finished"
    job = "{pl.rycerz.wpisnik/androidx.work.impl.background.systemjob.SystemJobService}"
    process = f"{natural}.000 542 567 I am_proc_start: [0,234,10010,pl.rycerz.wpisnik,service,{job}]"
    save("wake-log", log)
    save("processes", process)
    save("immediate-server", early_proof)
    save("due-server", due_proof)
    save("natural-server", proof)
    save("schedule", f"WPISNIK-CHECK 1 PASS later-first: later={later}\n"
                     f"WPISNIK-CHECK 2 PASS earlier-second: earlier={earlier}\n")
    save("natural", f"WPISNIK-CHECK 1 PASS timed-wake: wake={natural}\n")
    start = natural - 800

    def observation(at):
        samples = "".join(f"{t} {t} absent {before}\n" for t in range(start, at, 4))
        return f"{natural} {start} 123 {before}\n" + samples + f"{at} {at} 234 {site.tip()}\n"

    trace = observation(natural+4)
    save("wake", trace)
    verify(prefix)

    def rejected(name, good, bad, reason):
        save(name, bad)
        try:
            verify(prefix)
        except ValueError as failure:
            if str(failure) != reason:
                raise
        else:
            raise RuntimeError(f"accepted {reason}")
        save(name, good)

    # Android can batch the job past five minutes. Check the last permitted
    # sample and reject an otherwise valid trace one sample later.
    at = natural + 900
    delayed = proof.replace(str(natural+3), str(at))
    save("natural-server", delayed)
    save("awake-server", delayed)
    save("processes", process.replace(str(natural), str(at-1)))
    save("wake", observation(at))
    verify(prefix)
    rejected("wake", observation(at), observation(at+4), "no fresh delivery")
    save("natural-server", proof)
    save("awake-server", proof)
    save("processes", process)
    save("wake", trace)

    rejected("wake", trace, trace.replace(" 234 ", " 123 "), "process alive before wake")
    rejected("wake", trace, trace.replace("absent", "123"), "original process not stopped")
    rejected("wake", trace, trace.replace("absent", "456", 1), "original process not stopped")
    rejected("wake", trace, trace.replace(f"{natural-4} absent", f"{natural-4} 234"), "process alive before wake")
    rejected("wake", trace, trace.replace(f"{start} 123", f"{start+100} 123"), "insufficient lead")
    rejected("natural-server", proof, proof.replace(str(natural+3), str(natural-1)), "wrong date or early receipt")
    rejected("natural-server", proof, proof.replace("100644", "100755"), "file")
    rejected("natural-server", proof, proof.replace(before, site.tip(), 1), "broken chain")
    rejected("due-server", due_proof, early_proof, "due snapshot")
    rejected("withdraw-server", arm, early_proof, "withdrawal changed the site")
    rejected("awake-server", proof, due_proof, "site changed after wake")
    rejected("wake-log", log, "FATAL EXCEPTION: sender", "wake crash")
    # The two Android versions report the same scheduler service differently.
    bound = process.replace(",service,", ",bound-service,")
    save("processes", bound)
    verify(prefix)
    for event in (process, bound):
        rejected("processes", process, event.replace("SystemJobService", "OtherService"),
                 "missing fresh service process")
    rejected("processes", process, bound.replace("bound-service", "other-service"),
             "missing fresh service process")

    # A short-lived second process can fit between observation samples.
    other = process.replace(",234,", ",235,")
    rejected("processes", process, other.replace(",service,", ",activity,") + "\n" + bound,
             "missing fresh service process")
    rejected("processes", process, other.replace(str(natural), str(natural-2)) + "\n" + process,
             "missing fresh service process")
    rejected("processes", process, other + "\n" + process, "missing fresh service process")
    rejected("processes", process, process.replace(",234,", ",123,"), "missing fresh service process")
    rejected("processes", process, process.replace("service", "activity"), "missing fresh service process")
    rejected("processes", process, process.replace(str(natural), str(natural-2)), "missing fresh service process")
    verify(prefix)
    if len(sys.argv) == 2:
        export = Path(sys.argv[1])
        export.mkdir()
        for source in root.glob("min-scenario-*.txt"):
            (export / source.name.removeprefix("min-")).write_bytes(source.read_bytes())

    receive(3, at=natural + 5)
    check("natural", later, earlier, natural, error="delivery-count")
print("Checked queue order, dates, bytes, duplicates and early receipt")
