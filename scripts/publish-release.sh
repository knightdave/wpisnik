#!/bin/sh
# Usage: publish-release.sh <apk>   (run while holding the publish lock)
# Never change an existing release or a tag on another commit. An already published
# release must match this run, down to its single APK's digest. Otherwise publish
# only above every non-draft versionCode (pre-N tag names and versionCode: lines).
# A stale main pre-release is skipped; a stale tag release fails. Check the same
# release and tag again after creation. A failed lookup fails the step.
set -eu
[ "$#" -eq 1 ] || { echo "usage: $0 <apk>" >&2; exit 2; }
[ "${GITHUB_REPOSITORY:-}" = knightdave/wpisnik ] || { echo "::error::Unexpected release repository" >&2; exit 1; }
case $GITHUB_REF_TYPE in branch|tag) ;; *) echo "::error::Expected a branch or tag" >&2; exit 1 ;; esac

decide() {
    python3 -I -c '
import hashlib, json, os, re, subprocess, sys

env = os.environ
repo = "repos/" + env["GITHUB_REPOSITORY"]
tag, sha = env["RELEASE_TAG"], env["GITHUB_SHA"]
code, version = env["WPISNIK_VERSION_CODE"], env["WPISNIK_VERSION_NAME"]
branch = env["GITHUB_REF_TYPE"] == "branch"

def api(*args):
    return json.loads(subprocess.run(["gh", "api", "--hostname", "github.com", *args], stdout=subprocess.PIPE, check=True).stdout)

def listing(value):
    if not isinstance(value, list):
        raise ValueError("expected a list from the API")
    return value

def note_lines(release):
    return (release["body"] or "").replace("\r\n", "\n").split("\n")

def decide():
    with open(sys.argv[1], "rb") as apk:
        digest = "sha256:" + hashlib.file_digest(apk, "sha256").hexdigest()
    pages = listing(api("--paginate", "--slurp", repo + "/releases"))
    releases = [r for page in pages for r in listing(page)]
    refs = listing(api(repo + "/git/matching-refs/tags/" + tag))
    exact = [r["object"] for r in refs if r["ref"] == "refs/tags/" + tag]
    if not branch:
        verified = env.get("WPISNIK_VERIFIED_TAG")
        if not verified or len(exact) != 1 or exact[0]["type"] != "tag" or exact[0]["sha"] != verified:
            return f"fail {tag} differs from the verified signed tag"
    if exact:
        obj, = exact
        if obj["type"] == "tag":
            obj = api(repo + "/git/tags/" + obj["sha"])["object"]
        if obj["type"] != "commit" or obj["sha"] != sha:
            return f"fail {tag} does not point to the run commit {sha}"

    own = []
    newest = -1
    for release in releases:
        name = release["tag_name"]
        if name == tag:
            own.append(release)
            continue
        if release["draft"] is True:
            print(f"::warning::Ignoring draft release {name}", file=sys.stderr)
            continue
        if release["draft"] is not False:
            raise ValueError("invalid draft flag")
        m = re.fullmatch(r"pre-([0-9]+)", name)
        if m:
            newest = max(newest, int(m[1]))
        for line in note_lines(release):
            m = re.fullmatch(r"versionCode: ([0-9]+)", line)
            if m:
                newest = max(newest, int(m[1]))

    if own:
        if len(own) != 1:
            return f"fail multiple releases named {tag}"
        r = own[0]
        if r["draft"] is not False:
            return f"fail {tag} is reserved by an incomplete run (draft)"
        if not exact:
            return f"fail release {tag} has no matching tag"
        if r["prerelease"] is not branch:
            return f"fail release {tag} has the wrong prerelease flag"
        lines = note_lines(r)
        for note in (f"versionCode: {code}", f"commit: {sha}"):
            if note not in lines:
                return f"fail release {tag} is missing the note line {note}"
        assets = listing(r["assets"])
        if len(assets) != 1:
            return f"fail release {tag} does not have exactly one asset"
        asset = assets[0]
        for field, expected in (("name", f"wpisnik-{version}.apk"), ("state", "uploaded"), ("digest", digest)):
            if asset.get(field) != expected:
                return f"fail release {tag} has the wrong APK {field}"
        return "done"
    if sys.argv[2] == "after":
        return f"fail release {tag} is missing after creation"
    if newest >= int(code):
        reason = f"versionCode {code} is not higher than the published {newest}."
        if not branch:
            return f"fail {reason} Push a new tag to release."
        print(f"::notice::Skipping pre-release: {reason}", file=sys.stderr)
        return "skip"
    return "create"

try:
    print(decide())
except (OSError, ValueError, KeyError, TypeError, subprocess.CalledProcessError) as err:
    print(f"fail could not check release {tag}: {err}")
' "$1" "$2"
}

die() { echo "::error::$*" >&2; exit 1; }
decision=$(decide "$1" before)
case $decision in
    done) echo "Release $RELEASE_TAG already published"; exit 0 ;;
    skip) exit 0 ;;
    create) ;;
    'fail '*) die "${decision#fail }" ;;
    *) die "unrecognized publication decision" ;;
esac

apk="wpisnik-$WPISNIK_VERSION_NAME.apk"
cp "$1" "$apk"
title="Wpisnik $WPISNIK_VERSION_NAME"
notes="versionCode: $WPISNIK_VERSION_CODE
commit: $GITHUB_SHA"
if [ "$GITHUB_REF_TYPE" = tag ]; then
    gh release create "$RELEASE_TAG" "$apk" --repo github.com/knightdave/wpisnik --title "$title" --notes "$notes" --generate-notes --verify-tag
else
    gh release create "$RELEASE_TAG" "$apk" --repo github.com/knightdave/wpisnik --title "$title" --notes "$notes" --generate-notes --prerelease --target "$GITHUB_SHA"
fi
decision=$(decide "$1" after)
[ "$decision" = 'done' ] || die "${decision#fail }"
