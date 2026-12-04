#!/usr/bin/env bash
# Compare the resolved release classpath, the notices inventory and the APK assets.
set -euo pipefail
args=()
if (( $# )); then
    [[ $# == 2 && $1 == --apk && -n $2 ]] || { echo "usage: $0 [--apk <apk>]" >&2; exit 2; }
    args+=("$(realpath -- "$2")")
fi
cd "$(dirname "$0")/.."
modules=$(./gradlew -q :app:printReleaseRuntimeModules)
python3 -I - "$modules" "${args[@]}" <<'PY'
import re
import sys
import zipfile
from pathlib import Path

root = Path("licenses")
inventory = root / "NOTICES.md"
allowed = {"Apache-2.0", "BSD-2-Clause", "BSD-3-Clause", "MIT", "CC0-1.0", "EPL-2.0", "GPL-3.0"}
badge = ("docs/badge_obtainium.png", "GPL-3.0", "GPL-3.0", "https://github.com/ImranR98/Obtainium")
name = r"[A-Za-z0-9._-]+"
key = rf"(?:{name}:(?:{name}|\*)|{name}(?:/{name})+)"
record = re.compile(rf"- ({key}) (\S+) ({name}(?:,{name})*) (https://[^/\s]+/\S+)")
entries = {}
malformed = []
files = set()
if inventory.is_file() and not inventory.is_symlink():
    for number, line in enumerate(inventory.read_text(encoding="utf-8").splitlines(), 1):
        if line.startswith("- "):
            match = record.fullmatch(line)
            if not match or match[2] not in allowed or match[1] in entries:
                malformed.append(str(number))
                continue
            entries[match[1]] = match.groups()
            files.update(match[3].split(","))

checks = 0
failed = False

def check(label, passed, details=()):
    global checks, failed
    checks += 1
    print(f"{'ok' if passed else 'FAIL'} {checks} {label}")
    if not passed:
        failed = True
        for detail in details:
            print(f"  {detail}")

modules = sys.argv[1].splitlines()
check("classpath-read", bool(modules) and all(re.fullmatch(rf"{name}:{name}", m) for m in modules))
missing = [m for m in modules if m not in entries and m.partition(":")[0] + ":*" not in entries]
check("every-module-listed", not missing, missing)
bad_files = []
for filename in sorted(files):
    path = root / filename
    if path == inventory or path.is_symlink() or not path.is_file() or path.stat().st_size == 0:
        bad_files.append(filename)
check("licence-files-exist", not bad_files, bad_files)
check("entries-well-formed", not malformed, malformed)
check("badge-credited", entries.get(badge[0]) == badge)
if len(sys.argv) == 3:
    errors = []
    try:
        with zipfile.ZipFile(sys.argv[2]) as apk:
            names = apk.namelist()
            for path in sorted(root.rglob("*")):
                if path.is_dir() and not path.is_symlink():
                    continue
                asset = "assets/" + path.relative_to(root).as_posix()
                if path.is_symlink() or not path.is_file() or names.count(asset) != 1 or apk.read(asset) != path.read_bytes():
                    errors.append(asset)
    except (OSError, zipfile.BadZipFile) as exc:
        errors.append(str(exc))
    check("apk-carries-every-licence-file", inventory.is_file() and not errors, errors)
sys.exit(int(failed))
PY
