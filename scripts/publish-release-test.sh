#!/bin/sh
# Self-test for publish-release.sh with a stub gh: canned release listings, a call log, no network.
set -eu
pub="$(cd "$(dirname "$0")" && pwd)/publish-release.sh"
tmp="$(mktemp -d)"
trap 'rm -rf -- "$tmp"' EXIT
mkdir "$tmp/bin"
cat > "$tmp/bin/gh" <<'END'
#!/bin/sh
if [ "$1" = api ]; then
    [ "$2 $3" = "--hostname github.com" ] || exit 91
    shift 3; set -- api "$@"
fi
echo "$*" >> "$FAKE/calls"
case "$*" in
"api --paginate repos/knightdave/wpisnik/releases --jq "*) # The previous reader: exercise its real decisions on the same fixtures.
    [ ! -f "$FAKE/api-fails" ] || exit 1
    jq -r ".[] | $5" "$FAKE/before.json" ;;
"api --paginate --slurp repos/knightdave/wpisnik/releases")
    [ ! -f "$FAKE/api-fails" ] || exit 1
    if [ -f "$FAKE/created" ]; then cat "$FAKE/after.json"; else cat "$FAKE/before.json"; fi ;;
"api repos/knightdave/wpisnik/git/matching-refs/tags/"*) # $FAKE/tag: "<commit|tag> <sha>"; absent: no tag
    [ ! -f "$FAKE/ref-fails" ] || exit 1
    if [ -f "$FAKE/created" ] && [ -f "$FAKE/after-refs" ]; then cat "$FAKE/after-refs"
    elif [ -f "$FAKE/refs" ]; then cat "$FAKE/refs"
    elif [ -f "$FAKE/tag" ]; then read -r ty sha < "$FAKE/tag"
        printf '[{"ref":"refs/tags/%s","object":{"type":"%s","sha":"%s"}}]' "${2##*/}" "$ty" "$sha"
    else echo '[]'; fi ;;
"api repos/knightdave/wpisnik/git/tags/t0001"|"api repos/knightdave/wpisnik/git/tags/other")
    read -r sha ty < "$FAKE/peeled" || exit 1
    printf '{"object":{"type":"%s","sha":"%s"}}' "${ty:-commit}" "$sha" ;;
"release create"*) [ "$5 $6" = "--repo github.com/knightdave/wpisnik" ] || exit 92
    touch "$FAKE/created"; [ -f "$FAKE/tag" ] || echo "commit abc123" > "$FAKE/tag"
    [ ! -f "$FAKE/create-fails" ] || exit 1 ;;
*) echo "stub gh: unhandled $*" >&2; exit 1 ;;
esac
END
chmod +x "$tmp/bin/gh"
printf 'apk' > "$tmp/app.apk"
dig=$(printf apk | sha256sum | cut -c1-64)
export GH_HOST=elsewhere.invalid GH_REPO=elsewhere.invalid/other/default WPISNIK_VERIFIED_TAG=t0001
export FAKE="$tmp" PATH="$tmp/bin:$PATH" GITHUB_REPOSITORY=knightdave/wpisnik GITHUB_SHA=abc123
cd "$tmp"
fail=0
check() { if [ "$2" = "$3" ]; then echo "ok   $1"; else echo "FAIL $1 (got '$2', want '$3')"; fail=1; fi; }
# r <tag> <draft> <prerelease> <code> <commit> <asset name or empty> [asset digest]: one release as the API lists it.
r() {
    a=; [ -z "$6" ] || a="{\"name\":\"$6\",\"state\":\"uploaded\",\"size\":3,\"digest\":\"sha256:${7:-$dig}\"}"
    printf '{"tag_name":"%s","draft":%s,"prerelease":%s,"body":"versionCode: %s\\ncommit: %s","assets":[%s]}' "$1" "$2" "$3" "$4" "$5" "$a"
}
pages() { (IFS=,; printf '[[%s]]' "$*"); }
run() { # run <ref type> <code> <version> <tag>; $tmp/tag is set per case, a tag the stub creates stays until the next tag call
    rm -f "$tmp/calls" "$tmp/created"
    if env GITHUB_REF_TYPE="$1" WPISNIK_VERSION_CODE="$2" WPISNIK_VERSION_NAME="$3" RELEASE_TAG="$4" \
        sh "$pub" "$tmp/app.apk" > "$tmp/out" 2>&1; then echo 0; else echo 1; fi
}
tag() { if [ $# -eq 0 ]; then rm -f "$tmp/tag"; else echo "$*" > "$tmp/tag"; fi; }
created() { if [ -f "$tmp/calls" ]; then grep -c '^release create' "$tmp/calls" || true; else echo 0; fi; }

good=$(r pre-7 false true 7 abc123 wpisnik-0.1.0-pre.7.apk)
old=$(r pre-6 false true 6 0ld000 wpisnik-0.1.0-pre.6.apk)
pages "$good" > before.json; tag commit abc123
check "complete release of this run is done" "$(run branch 7 0.1.0-pre.7 pre-7)" 0
check "  and creates nothing" "$(created)" 0
check "  and says it was already published" "$(grep -c 'already published' out)" 1
tag commit fff999
check "complete-looking release on a tag at another commit fails" "$(run branch 7 0.1.0-pre.7 pre-7)" 1
tag commit abc123
pages "$(r pre-7 false true 7 abc123 wpisnik-0.1.0-pre.7.apk "$(printf '%064d' 0)")" > before.json
check "release with another non-empty asset of the right name fails" "$(run branch 7 0.1.0-pre.7 pre-7)" 1
check "  and creates nothing" "$(created)" 0
pages "$(r pre-7 true true 7 abc123 wpisnik-0.1.0-pre.7.apk)" > before.json; tag
check "draft of this tag fails" "$(run branch 7 0.1.0-pre.7 pre-7)" 1
check "  and explains the reservation" "$(grep -c '::error::.*reserved by an incomplete run' out)" 1
check "  and creates nothing" "$(created)" 0
pages "$(r pre-7 false true 7 abc123 '')" > before.json; tag commit abc123
check "release of this tag without its asset fails" "$(run branch 7 0.1.0-pre.7 pre-7)" 1
check "  and creates nothing" "$(created)" 0
pages "$(r pre-7 false true 7 fff999 wpisnik-0.1.0-pre.7.apk)" > before.json
check "release of this tag from another commit fails" "$(run branch 7 0.1.0-pre.7 pre-7)" 1
pages "$(r v0.1.1 false false 8 abc123 wpisnik-0.1.1.apk)" > before.json; tag tag t0001; echo abc123 > peeled
check "complete normal release on its annotated tag is done" "$(run tag 8 0.1.1 v0.1.1)" 0
echo fff999 > peeled
check "  but fails when the tag object names another commit" "$(run tag 8 0.1.1 v0.1.1)" 1
pages "$(r pre-9 false true 9 def456 wpisnik-0.1.0-pre.9.apk)" > before.json; tag
check "main run below a higher published code is skipped" "$(run branch 7 0.1.0-pre.7 pre-7)" 0
check "  and creates nothing" "$(created)" 0
printf '[[%s],[%s]]' "$old" "$(r pre-9 false true 9 def456 wpisnik-0.1.0-pre.9.apk)" > before.json
check "a higher code on the second page also supersedes" "$(run branch 7 0.1.0-pre.7 pre-7)" 0
check "  and creates nothing" "$(created)" 0
pages "$(r v0.1.0 false false 9 def456 wpisnik-0.1.0.apk)" > before.json; tag tag t0001; echo abc123 > peeled
check "stale normal tag fails" "$(run tag 8 0.1.1 v0.1.1)" 1
check "  and creates nothing" "$(created)" 0
tag; touch api-fails
check "failed listing fails" "$(run branch 7 0.1.0-pre.7 pre-7)" 1
check "  and creates nothing" "$(created)" 0
rm api-fails
pages "$old" > before.json; pages "$old" "$good" > after.json
check "higher code publishes" "$(run branch 7 0.1.0-pre.7 pre-7)" 0
check "  with one create" "$(created)" 1
check "  as a prerelease on the run's commit" "$(grep -c -- '--prerelease --target abc123' calls)" 1
tag
pages "$old" "$(r pre-9 true true 9 def456 wpisnik-0.1.0-pre.9.apk)" > before.json
check "a higher draft does not supersede" "$(run branch 7 0.1.0-pre.7 pre-7)" 0
check "  so one create" "$(created)" 1
check "  and a warning names the draft" "$(grep -c '::warning::.*pre-9' out)" 1
tag commit abc123; pages "$old" > before.json
check "a tag of this run without a release gets one" "$(run branch 7 0.1.0-pre.7 pre-7)" 0
check "  with one create" "$(created)" 1
tag commit fff999
check "a tag at another commit without a release fails" "$(run branch 7 0.1.0-pre.7 pre-7)" 1
check "  and creates nothing" "$(created)" 0
tag; pages "$old" > after.json
check "create without a complete release afterwards fails" "$(run branch 7 0.1.0-pre.7 pre-7)" 1
tag; pages "$good" > after.json; touch create-fails
check "failed create fails" "$(run branch 7 0.1.0-pre.7 pre-7)" 1
check "failed create stops before read-back" "$(grep -c '^api --paginate' calls)" 1
rm -f create-fails
tag commit abc123
for change in '.prerelease=false' '.assets[0].name="other.apk"' '.assets[0].state="new"' \
    '.assets += .assets' '.body |= sub("versionCode: 7"; "versionCode: 70")' '.body |= sub("commit: "; "not commit: ")'; do
    pages "$(printf '%s\n' "$good" | jq -c "$change")" > before.json
    check "incomplete release fails ($change)" "$(run branch 7 0.1.0-pre.7 pre-7)" 1
    check "  and creates nothing" "$(created)" 0
done
pages "$good" > before.json; tag
check "release without its tag is incomplete" "$(run branch 7 0.1.0-pre.7 pre-7)" 1
tag tag t0001; echo 'abc123 tag' > peeled
check "an annotated tag must peel directly to a commit" "$(run branch 7 0.1.0-pre.7 pre-7)" 1
rm -f peeled
check "a failed peel fails" "$(run branch 7 0.1.0-pre.7 pre-7)" 1
pages "$old" > before.json; pages "$good" > after.json; tag; touch ref-fails
check "a failed tag lookup fails" "$(run branch 7 0.1.0-pre.7 pre-7)" 1
check "  and creates nothing" "$(created)" 0
rm -f ref-fails
printf '[{"ref":"refs/tags/pre-70","object":{"type":"commit","sha":"bad"}}]' > refs
printf '[{"ref":"refs/tags/pre-7","object":{"type":"commit","sha":"abc123"}}]' > after-refs
check "a longer ref is not the tag" "$(run branch 7 0.1.0-pre.7 pre-7)" 0
check "  and creates the exact tag" "$(created)" 1
printf '[]' > after-refs
check "create with a release but no matching ref afterwards fails" "$(run branch 7 0.1.0-pre.7 pre-7)" 1
rm -f refs after-refs
tag tag t0001; echo abc123 > peeled
pages "$(r v0.1.1 false false 8 abc123 wpisnik-0.1.1.apk)" > after.json
check "a new normal release publishes" "$(run tag 8 0.1.1 v0.1.1)" 0
check "  as a verified tag, not a prerelease" "$(grep -cx 'commit: abc123 --generate-notes --verify-tag' calls)" 1
check "  with the renamed APK, title and two note lines" "$(grep -cx 'release create v0.1.1 wpisnik-0.1.1.apk --repo github.com/knightdave/wpisnik --title Wpisnik 0.1.1 --notes versionCode: 8' calls)" 1
tag commit abc123
check "lightweight replacement on the same commit is refused" "$(run tag 8 0.1.1 v0.1.1)" 1
tag tag other
check "alternate annotated object peels to the same commit" "$(gh api --hostname github.com repos/knightdave/wpisnik/git/tags/other | jq -r .object.sha)" abc123
check "another signed object on the same commit is refused before create" "$(run tag 8 0.1.1 v0.1.1)" 1
check "object mismatch reported before creation" "$(grep -c 'differs from the verified signed tag' out)" 1
check "  and makes no write" "$(created)" 0
tag tag t0001
printf '[{"ref":"refs/tags/v0.1.1","object":{"type":"tag","sha":"other"}}]' > after-refs
check "replacement after creation fails read-back" "$(run tag 8 0.1.1 v0.1.1)" 1
check "the original object passed preflight" "$(created)" 1
check "object mismatch reported on read-back" "$(grep -c 'differs from the verified signed tag' out)" 1
rm -f after-refs
check "missing guard identity refuses a normal release" "$(WPISNIK_VERIFIED_TAG= run tag 8 0.1.1 v0.1.1)" 1
check "missing guard identity makes no write" "$(created)" 0
check "foreign workflow repository refused" "$(GITHUB_REPOSITORY=someone/else run tag 8 0.1.1 v0.1.1)" 1
check "no API call from foreign workflow" "$([ ! -e calls ] && echo clean)" clean
exit "$fail"
