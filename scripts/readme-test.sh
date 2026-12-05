#!/usr/bin/env bash
# Check the public install link, release identities and documentation.
set -euo pipefail
cd "$(dirname "$0")/.."
exec python3 -I - <<'PY'
import json
import os
import re
import runpy
import sys
import tempfile
import urllib.parse
from pathlib import Path

def read(path):
    try:
        return Path(path).read_text(encoding="utf-8")
    except (OSError, UnicodeError):
        return None

repo = "https://github.com/knightdave/wpisnik"
settings = {"includePrereleases": True, "verifyLatestTag": False}
def compact(value):
    return json.dumps(value, separators=(",", ":"))

want = {"id": "pl.rycerz.wpisnik", "url": repo, "author": "knightdave", "name": "Wpisnik",
        "preferredApkIndex": 0, "additionalSettings": compact(settings)}
prefix = "https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/"
readme, releasing, notices = (read(p) for p in ("README.md", "RELEASING.md", "licenses/NOTICES.md"))
text = readme or ""
links = re.findall(re.escape(prefix) + r'[^)"\s]*', text)
link = links[0] if len(links) == 1 else ""
try:
    config = json.loads(urllib.parse.unquote(link.removeprefix(prefix)))
except ValueError:
    config = None

image = Path("docs/badge_obtainium.png")
fingerprint = "SHA256:PtPAxwgKEbi47CtvfmAp8yRCRrzf+3lyQBtfrIWH7NM"
def digest_matches(path, document):
    try:
        pin = path.read_bytes()
    except OSError:
        return False
    return bool(re.fullmatch(rb"[a-f0-9]{64}\n", pin)) and pin[:-1].decode("ascii") in document.splitlines()

manual = f"obtainium://add/{repo}\n{repo}"
checks = [
    ("badge-canonical", link == prefix + urllib.parse.quote(compact(want), safe="")),
    ("badge-config", config == want),
    ("badge-image", f"[![Get it on Obtainium](docs/badge_obtainium.png)]({link})" in text
        and image.is_file() and image.read_bytes().startswith(b"\x89PNG\r\n\x1a\n")),
    ("add-link", "obtainium://add/" + repo in text.splitlines()),
    ("repo-address", f"```text\n{manual}\n```" in text),
    ("digest", digest_matches(Path("release/signing-cert.sha256"), text)),
    ("tag-key", fingerprint in text and fingerprint in (releasing or "")),
    ("no-dashes", all(doc is not None and not re.search(r"[\u2013\u2014]", doc)
                      for doc in (readme, releasing, notices))),
]
if "WPISNIK_PRIVATE_TERMS_FILE" in os.environ:
    audit = runpy.run_path("scripts/public-audit.py")
    try:
        terms = audit["load_private_terms"]()
        clean = all(doc is not None and not audit["has_private_name"](doc.encode("utf-8"), terms)
                    for doc in (readme, releasing, notices))
    except Exception:
        clean = False
    checks.append(("no-private-names", clean))
with tempfile.TemporaryDirectory() as tmp:
    sample = Path(tmp) / "pin"
    digest = "a" * 64
    sample.write_bytes(digest.encode("ascii") + b"\r\n")
    checks.append(("digest-rejects-crlf", not digest_matches(sample, digest)))
for number, (label, passed) in enumerate(checks, 1):
    print(f"{'ok' if passed else 'FAIL'} {number} {label}")
sys.exit(int(not all(passed for _, passed in checks)))
PY
