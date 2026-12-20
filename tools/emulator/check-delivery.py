"""Recheck the sealed scheduling history and process samples without a live emulator."""
from datetime import datetime, timezone
from hashlib import sha1
from pathlib import Path
import re
import sys


def require(value, message):
    if not value:
        raise ValueError(message)


def verify(prefix):
    def lines(name):
        return Path(f"{prefix}-{name}.txt").read_text(errors="replace").splitlines()

    def deadline(phase, name):
        pattern = rf"^.*WPISNIK-CHECK [12] PASS [a-z-]+: {name}=([1-9][0-9]{{9}})$"
        (stamp,) = [int(m[1]) for row in lines(phase) if (m := re.match(pattern, row))]
        require(stamp % 60 == 0, "deadline is not a whole minute")
        return stamp

    later = deadline("schedule", "later")
    earlier = deadline("schedule", "earlier")
    wake = deadline("natural", "wake")
    require(wake > later == earlier + 60, "wrong publication order")
    cancelled = deadline("withdraw", "cancelled")
    edited = deadline("withdraw", "edited")
    (retained,) = [int(m[1]) for row in lines("withdraw")
                   if (m := re.search(r"WPISNIK-CHECK 3 PASS still-drafts: retained=([1-9][0-9]{9})$", row))]
    require(max(cancelled, edited) < retained < earlier, "withdrawn posts not checked after deadline")
    (base,) = lines("arm-server")
    require(lines("withdraw-server") == [base], "withdrawal changed the site")
    require(re.fullmatch("[0-9a-f]{40}", base), "missing initial tip")
    last, *changes = lines("natural-server")
    require(len(changes) == 4, "wrong number of commits")
    stories = [
        ("Fresh bread", "The shop opened.", None),
        ("Harbour lights", "A ferry passed.", later),
        ("Low water", "The rocks appeared.", earlier),
        ("First light", "The gulls woke.", wake),
    ]
    tips = [base]
    previous = 0
    for row, (title, ending, due) in zip(changes, stories):
        parent, commit, stamp, received, mode, blob, path = row.split()
        require(parent == tips[-1] and commit not in tips and re.fullmatch("[0-9a-f]{40}", commit), "broken chain")
        tips.append(commit)
        stamp, received = int(stamp), int(received)
        require(received >= previous, "reversed receipt times")
        previous = received
        if due is None:
            require(received < earlier, "immediate post blocked")
        else:
            require(stamp == due and received >= due, "wrong date or early receipt")
        require(path == "src/content/post/" + title.lower().replace(" ", "-") + ".md" and mode == "100644", "file")
        date = datetime.fromtimestamp(stamp, timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        body = f"{title}. {ending}"
        source = (f'---\ntitle: "{title}"\ndescription: "{body}"\npublishDate: {date}\n'
                  f'tags: []\n---\n\n{body}').encode()
        require(blob == sha1(f"blob {len(source)}\0".encode() + source).hexdigest(), "wrong blob")
    require(last == tips[4], "final tip")
    require(lines("immediate-server") == [tips[1], *changes[:1]], "immediate snapshot")
    require(lines("due-server") == [tips[3], *changes[:3]], "due snapshot")

    initial, *samples = lines("wake")
    due, start, old, baseline = initial.split()
    require(int(due) == wake and baseline == tips[3] and old.isdigit(), "wrong wake baseline")
    last_host = int(start)
    require(wake - last_host >= 720, "insufficient lead")
    absent_at = None
    for i, sample in enumerate(samples):
        host, device, pid, tip = sample.split()
        host, device = int(host), int(device)
        require(0 <= host - last_host <= 30 and abs(host - device) <= 5, "clock gap")
        last_host = host
        final = i == len(samples) - 1
        require(tip == tips[4 if final else 3], "unexpected remote tip")
        if pid == "absent" and device < wake:
            if absent_at is None:
                absent_at = device
        elif pid != "absent":
            require(pid.isdigit(), "invalid pid")
            if absent_at is not None:
                require(device >= wake and pid != old, "process alive before wake")
            else:
                require(pid == old and host - int(start) <= 60, "original process not stopped")
        if final:
            require(absent_at is not None and pid != "absent" and previous <= host <= wake + 900, "no fresh delivery")
    require(samples, "no observations")
    require(lines("awake-server") == [last, *changes], "site changed after wake")
    logs = "\n".join(lines("wake-log"))
    require(logs and "FATAL EXCEPTION:" not in logs and "ANR in pl.rycerz.wpisnik" not in logs, "wake crash")
    # Count every start for this package, including unrelated or short-lived
    # processes. Only one start for the scheduled job may explain delivery.
    starts = [(int(m[1]), m[2], m[3]) for row in lines("processes") if (m := re.match(
        r"^\s*(\d+)\.\d+\s+.*am_proc_start: \[\d+,(\d+),\d+,pl\.rycerz\.wpisnik,(.*)", row))
        and int(m[1]) >= absent_at]
    job = "{pl.rycerz.wpisnik/androidx.work.impl.background.systemjob.SystemJobService}"
    require(len(starts) == 1 and starts[0][1] == pid and wake <= starts[0][0] <= device
            and starts[0][2] in (f"service,{job}]", f"bound-service,{job}]"),
            "missing fresh service process")
    return f"Delivered four posts in queue order. Wake received {previous - wake} seconds after due."


if __name__ == "__main__":
    try:
        print(verify(sys.argv[1]))
    except (OSError, ValueError, IndexError) as error:
        sys.exit(f"Invalid scheduled delivery evidence: {error}")
