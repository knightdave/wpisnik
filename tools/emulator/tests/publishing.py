"""Small offline faults against the same evidence checker used by the installed journey."""

import copy
import json
from pathlib import Path
import runpy
import sys

fixture = runpy.run_path(str(Path(__file__).resolve().parents[1] / "publishing.py"))
check = fixture["check"]
bad = fixture["Mismatch"]
start, photo, old, child, pin, other = (c * 40 for c in "abcdef")
image = "a0f82491f6f826aa44e1e288ba4bb697676c96659836254401bcfe69e4c7ddf1"
pointer = f"version https://git-lfs.github.com/spec/v1\noid sha256:{image}\nsize 1000\n"
quiet = ('---\ntitle: "Quiet bay"\ndescription: "Quiet bay. Two small boats."\n'
         'publishDate: 2026-03-10T12:31:00Z\ntags: []\n---\n\nQuiet bay. Two small boats.\n\n![](/images/quiet-bay-1.webp)\n')
rain = ('---\ntitle: "Rain on the pier"\ndescription: "Rain on the pier. Nobody fished."\n'
        'publishDate: 2026-03-10T12:32:00Z\ntags: []\n---\n\nRain on the pier. Nobody fished.')
history = {}
events = []
for step, site, tip, link, changes in (
    ("base", start, old, old, None),
    ("untrusted", start, old, old, None),
    ("missing", start, old, old, None),
    ("uploaded", photo, old, old, [start, {"public/images/quiet-bay-1.webp": pointer,
                                           "src/content/post/quiet-bay.md": quiet}]),
    ("paused", photo, child, old, [old, {"src/content/post/rain-on-the-pier.md": rain}]),
    ("finished", pin, child, child, [photo, {"writing": child}]),
):
    if step == "missing":
        events.append("missing")
    if step == "uploaded":
        events += ["batch", f"put {image} 1000", f"site.git {start} {photo} refs/heads/main {image} 1000 accept"]
    if step == "paused":
        events += [f"nofilter.git {old} {child} refs/heads/preview {image} 1000 accept",
                   f"site.git {photo} {pin} refs/heads/main {image} 1000 refuse"]
    if step == "finished":
        events.append(f"site.git {photo} {pin} refs/heads/main {image} 1000 accept")
    history[step] = dict(site=site, child=tip, link=link, theme=other, refs=[other, other],
                         events=list(events), change=changes)

check(history)
if len(sys.argv) == 2:
    for phase, row in history.items():
        with fixture["evidence"](sys.argv[1], phase).open("x") as f:
            print(json.dumps(row), file=f)

for phase, field, value in (
    ("missing", "site", photo),
    ("uploaded", "events", events[:2] + [events[3], events[2]]),
    ("uploaded", "events", events[:3] + [events[3].replace(image, "0" * 64)]),
    ("uploaded", "change", [start, {"public/images/quiet-bay-1.webp": "raw", "src/content/post/quiet-bay.md": quiet}]),
    ("uploaded", "change", [start, {"public/images/quiet-bay-1.webp": pointer, "src/content/post/quiet-bay.md": quiet.strip()}]),
    ("paused", "link", child),
    ("paused", "change", [old, {"src/content/post/rain-on-the-pier.md": rain + "\n"}]),
    ("finished", "events", events + events[-1:]),
    ("finished", "events", events[:-1] + [events[-1].replace("main", "preview")]),
    ("finished", "theme", pin),
    ("finished", "link", old),
    ("finished", "change", [start, {"writing": child}]),
    ("finished", "child", other),
    ("finished", "refs", [other, child]),
):
    invalid = copy.deepcopy(history)
    invalid[phase][field] = value
    try:
        check(invalid)
    except bad:
        continue
    raise AssertionError((phase, field))
print("Checked upload order, rejected receive, exact posts, photo pointer, references and duplicate commits")
