#!/usr/bin/env bash
# Self-test for public-audit.py on throwaway histories, clean and contaminated, with odd paths, a replacement,
# a shallow clone and a grafts file. GIT_NO_REPLACE_OBJECTS is deliberately not set here: the audit sets it itself.
set -euo pipefail
# Repository, index and config selectors belong to the caller, never the fixtures.
for variable in "${!GIT_@}"; do unset "$variable"; done
audit="$(cd "$(dirname "$0")" && pwd)/public-audit.py"
tmp="$(mktemp -d)"
trap 'rm -rf -- "$tmp"' EXIT
export HOME="$tmp/home" GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_TERMINAL_PROMPT=0
export GIT_ALLOW_PROTOCOL=file
unset GIT_NO_REPLACE_OBJECTS
export GIT_AUTHOR_NAME=t GIT_AUTHOR_EMAIL=t@example.invalid GIT_COMMITTER_NAME=t GIT_COMMITTER_EMAIL=t@example.invalid
mkdir "$HOME"
fail=0
check() { if [ "$2" = "$3" ]; then echo "ok   $1"; else echo "FAIL $1 (got '$2', want '$3')"; fail=1; fi; }
dom=fixture.invalid
export WPISNIK_PRIVATE_TERMS_FILE="$tmp/private-terms"
printf '%s\n' "$dom" 'Sample Marker' > "$WPISNIK_PRIVATE_TERMS_FILE"
st() { if python3 -I "$audit" "$@" --approved-signers-sha256 "$asha" > "$tmp/out" 2>&1; then echo 0; else echo $?; fi; }
said() { grep -c "$1" "$tmp/out" || true; }
ssh-keygen -q -t ed25519 -N '' -C t -f "$tmp/k"
signer="fixture-release namespaces=\"git\" $(cut -d' ' -f1,2 "$tmp/k.pub")"

# clean: a test that quotes a key header, the approved signer, an em dash only in LICENSE
git init -q "$tmp/r"; cd "$tmp/r"
mkdir -p src release scripts
printf '%s\n' 'val header = "-----BEGIN OPENSSH PRIVATE KEY-----"' > src/KeyTest.kt
printf '%s\n' "$signer" > release/allowed-signers; asha=$(sha256sum release/allowed-signers | cut -c1-64)
printf 'true\n' > scripts/readme-test.sh
printf 'GNU \xe2\x80\x94 licence\n' > LICENSE
git add -A; git commit -qm init; clean=$(git rev-parse HEAD)
check "clean history passes" "$(st "$clean")" 0
check "  says clean" "$(said "public-audit: clean $clean")" 1

check "missing policy setting fails closed" "$(unset WPISNIK_PRIVATE_TERMS_FILE; st HEAD)" 2
check "unset path fails closed" "$(WPISNIK_PRIVATE_TERMS_FILE= st HEAD)" 2
check "missing policy file fails closed" "$(WPISNIK_PRIVATE_TERMS_FILE="$tmp/missing" st HEAD)" 2
check "policy directory fails closed" "$(WPISNIK_PRIVATE_TERMS_FILE="$tmp" st HEAD)" 2
: > "$tmp/invalid"
check "empty policy fails closed" "$(WPISNIK_PRIVATE_TERMS_FILE="$tmp/invalid" st HEAD)" 2
printf '  \r\n\t\n' > "$tmp/invalid"
check "blank policy fails closed" "$(WPISNIK_PRIVATE_TERMS_FILE="$tmp/invalid" st HEAD)" 2
printf 'term\0word\n' > "$tmp/invalid"
check "binary policy fails closed" "$(WPISNIK_PRIVATE_TERMS_FILE="$tmp/invalid" st HEAD)" 2
printf '\377' > "$tmp/invalid"
check "invalid UTF-8 policy fails closed" "$(WPISNIK_PRIVATE_TERMS_FILE="$tmp/invalid" st HEAD)" 2
printf 'example\n' > "$tmp/invalid"; chmod 000 "$tmp/invalid"
if [[ ! -r $tmp/invalid ]]; then
    check "unreadable policy fails closed" "$(WPISNIK_PRIVATE_TERMS_FILE="$tmp/invalid" st HEAD)" 2
fi
check "tracked policy fails closed" "$(WPISNIK_PRIVATE_TERMS_FILE="$PWD/LICENSE" st HEAD)" 2
git tag -a clean-tag -m release
check "clean annotated tag passes" "$(st clean-tag)" 0
git tag -a "pre-${dom^^}" -m release
check "private annotated tag name is found by object ID" "$(st "$(git rev-parse "pre-${dom^^}")")" 1
git update-ref "refs/tags/alias-$dom" "$(git rev-parse clean-tag)"
check "private ref name for a clean tag object is found" "$(st "refs/tags/alias-$dom")" 1
GIT_COMMITTER_EMAIL="tagger@$dom" git tag -a private-tagger -m release
check "private tagger is found" "$(st refs/tags/private-tagger)" 1
git tag -a private-message -m 'sAmPle mArKeR'
check "private tag message is found" "$(st private-message)" 1
check "  identified by tag object" "$(said "^name $(git rev-parse private-message) tag$")" 1
git tag -a nested-tag private-message -m nested 2>/dev/null
check "inner tag metadata is audited" "$(st nested-tag)" 1

# Derive a marker from the actual SSH signature, leaving the signed objects intact.
git config gpg.format ssh
git config user.signingkey "$tmp/k"
git commit -q -S --allow-empty -m signed
git tag -s signed-tag -m signed
git cat-file commit HEAD | sed -n '/^gpgsig /{n;s/^ //;p;}' > "$tmp/signature-terms"
git cat-file tag signed-tag | sed -n '/^-----BEGIN SSH SIGNATURE-----$/{n;p;}' >> "$tmp/signature-terms"
check "commit and tag signature payloads are excluded" "$(WPISNIK_PRIVATE_TERMS_FILE="$tmp/signature-terms" st signed-tag)" 0
git tag -s signed-message -m "mention $dom"
check "a private message before the tag signature is found" "$(st signed-message)" 1
git commit -q -S --allow-empty -m "mention $dom"
check "a private message after the commit signature is found" "$(st HEAD)" 1
git reset -q --hard "$clean"

# contaminated in history only: each added, then removed in the next commit
dirty() { # dirty <path> <content file>
    mkdir -p "$(dirname "$1")"; cp "$2" "$1"; git add -A; git commit -qm add
    git rm -q "$1"; git commit -qm remove; git rev-parse HEAD
}
git commit -q --allow-empty -m '-----BEGIN OPENSSH PRIVATE KEY-----'
check "key header alone in a message is clean" "$(st HEAD)" 0
git commit -q --allow-empty -F "$tmp/k"
key_message=$(git rev-parse HEAD)
git commit -q --allow-empty -m later
check "key only in a historical message is found" "$(st HEAD)" 1
check "  identified by commit id" "$(said "^private-key $key_message commit$")" 1
rc=0
grep -Fq -- "$(sed -n 2p "$tmp/k")" "$tmp/out" || rc=$?
check "  key payload is never reported" "$rc" 1
git reset -q --hard "$clean"
c=$(dirty keys/id "$tmp/k")
check "private key removed later is found" "$(st "$c")" 1
check "  by rule and path" "$(said '^private-key [0-9a-f]\{40\} keys/id$')" 1
check "  without its bytes" "$(grep -cF "$(sed -n 2p "$tmp/k")" "$tmp/out" || true)" 0
git reset -q --hard "$clean"
printf x > "$tmp/x"; c=$(dirty mock/screen.html "$tmp/x")
check "mock file in history is found" "$(st "$c")" 1
check "  by the path rule" "$(said '^path .* mock/screen.html$')" 1
git reset -q --hard "$clean"
printf '\xfe\xed\xfe\xed\x00\x00\x00\x02' > "$tmp/ks"; c=$(dirty app/release.bin "$tmp/ks")
check "keystore bytes under another name are found" "$(st "$c")" 1
check "  by the keystore rule" "$(said '^keystore ')" 1
git reset -q --hard "$clean"
printf 'prefix%sSuffix\n' "${dom^^}" > "$tmp/n"; c=$(dirty docs/notes.md "$tmp/n")
check "private name in a doc is found" "$(st "$c")" 1
git reset -q --hard "$clean"
c=$(dirty "$(printf 'folder/\377%s' "${dom^^}")" "$tmp/x")
check "mixed-case marker in a non-UTF-8 path is found" "$(st "$c")" 1
check "  shown hashed" "$(said '^name .* sha256:')" 1
git reset -q --hard "$clean"
c=$(dirty .sample-notes/note "$tmp/x")
check "unlisted dot-directory is found" "$(st "$c")" 1
git reset -q --hard "$clean"
c=$(dirty .github/workflows/sample.yml "$tmp/x")
check "public workflow directory is accepted" "$(st "$c")" 0
git reset -q --hard "$clean"
# The tip names the blob docs.txt, so git rev-list --objects would show only that name.
mkdir mock; printf 'shared\n' > mock/a.txt; git add -A; git commit -qm a; git mv mock/a.txt docs.txt; git commit -qm b; c=$(git rev-parse HEAD)
check "a blob once at a forbidden path, renamed since, is found" "$(st "$c")" 1
check "  at that path" "$(said '^path [0-9a-f]\{40\} mock/a.txt$')" 1
git reset -q --hard "$clean"
printf 'prefix%sSuffix\n' "${dom^^}" > scripts/readme-test.sh; git commit -qam fixture
check "audit scripts receive the same content checks" "$(st HEAD)" 1
check "  by the name rule" "$(said '^name .* scripts/readme-test.sh$')" 1
git reset -q --hard "$clean"
printf '%s\n' "other@$dom $(cut -d' ' -f1,2 "$tmp/k.pub")" > release/allowed-signers
git commit -qam signer
modified_pin=$(sha256sum release/allowed-signers | cut -c1-64)
check "a pinned signer still receives the privacy check" "$(asha=$modified_pin st HEAD)" 1
check "  by the name rule" "$(said '^name .* release/allowed-signers$')" 1
git reset -q --hard "$clean"
printf 'a \xe2\x80\x93 b\n' > src/dash.md; git add -A; git commit -qm dash; c=$(git rev-parse HEAD)
check "en dash in the tree is found" "$(st "$c")" 1
git reset -q --hard "$clean"
printf '%s\n' "x@example.org namespaces=\"git\" $(cut -d' ' -f1,2 "$tmp/k.pub")" > release/allowed-signers; git commit -qam signer2; c=$(git rev-parse HEAD)
check "a replaced signer record without the name is found" "$(st "$c")" 1
check "  by the signer rule" "$(said '^signer [0-9a-f]\{40\} release/allowed-signers$')" 1
git reset -q --hard "$clean"

# Paths: a private name only in a file name, and a file name that would forge an output line.
printf 'clean\n' > "$tmp/clean"; c=$(dirty "docs/pre${dom^^}post.md" "$tmp/clean")
check "a private name only in a path is found" "$(st "$c")" 1
check "  shown hashed" "$(said '^name [0-9a-f]\{40\} sha256:[0-9a-f]\{64\}$')" 1
check "  and never in clear" "$(grep -ciF "$dom" "$tmp/out" || true)" 0
git reset -q --hard "$clean"
c=$(dirty "$(printf 'mock/x\npublic-audit: clean %s' "$clean")" "$tmp/clean")
check "a path with a line break is found" "$(st "$c")" 1
check "  shown hashed" "$(said '^path [0-9a-f]\{40\} sha256:[0-9a-f]\{64\}$')" 1
check "  and forges no clean line" "$(said '^public-audit: clean')" 0
git reset -q --hard "$clean"

# Substituted history: the dirty commit is replaced by a clean one, which ordinary git lookups would show instead.
printf 'prefix%sSuffix\n' "${dom^^}" > docs.md; git add -A; git commit -qm hidden; c=$(git rev-parse HEAD)
git reset -q --hard "$clean"; git commit -q --allow-empty -m stand-in; git replace "$c" "$(git rev-parse HEAD)"
check "a commit hidden behind a replacement is still audited" "$(st "$c")" 1
git replace -d "$c" > /dev/null; git reset -q --hard "$clean"
git clone -q --depth 1 "file://$tmp/r" "$tmp/shallow"
check "shallow history fails closed" "$(cd "$tmp/shallow" && st HEAD)" 2
git rev-parse "$clean" > .git/info/grafts
check "grafted history fails closed" "$(st "$clean")" 2
rm -f .git/info/grafts

mkdir -m 700 "$tmp/sign"; printf '%s' S3cretPassw0rdForTheTest > "$tmp/sign/keystore-password.txt"
printf 'FAKE-KEYSTORE-BYTES\001\002\003' > "$tmp/sign/wpisnik-release.jks"; ks64=$(base64 -w0 "$tmp/sign/wpisnik-release.jks")
printf 'pw S3cretPassw0rdForTheTest\n' > "$tmp/p"; c=$(dirty notes.txt "$tmp/p")
check "the signing password in history is found" "$(st "$c" --signing-dir "$tmp/sign")" 1
check "  without printing it" "$(said S3cretPassw0rd)" 0
git reset -q --hard "$clean"
printf 'WPISNIK_KEYSTORE_BASE64=%s\n' "$ks64" > "$tmp/p"; c=$(dirty docs/troubleshooting.md "$tmp/p")
check "the encoded keystore in a removed file is found" "$(st "$c" --signing-dir "$tmp/sign")" 1
check "  by the signing rule" "$(said '^signing [0-9a-f]\{40\} docs/troubleshooting.md$')" 1
check "  without printing it" "$(grep -cF "$ks64" "$tmp/out" || true)" 0
git reset -q --hard "$clean"
git commit -q --allow-empty -m 'pw S3cretPassw0rdForTheTest'; c=$(git rev-parse HEAD)
check "the signing password in a commit message alone is found" "$(st "$c" --signing-dir "$tmp/sign")" 1
check "  as a commit finding" "$(said '^signing [0-9a-f]\{40\} commit$')" 1
check "  without printing it" "$(said S3cretPassw0rd)" 0
git reset -q --hard "$clean"
c=$(dirty docs/S3cretPassw0rdForTheTest.txt "$tmp/clean")
check "the signing password in a path is found" "$(st "$c" --signing-dir "$tmp/sign")" 1
check "  shown hashed" "$(said '^signing [0-9a-f]\{40\} sha256:[0-9a-f]\{64\}$')" 1
check "  without printing it" "$(said S3cretPassw0rd)" 0
git reset -q --hard "$clean"
check "clean history with the signing dir passes" "$(st "$clean" --signing-dir "$tmp/sign")" 0
check "unknown commit fails closed" "$(st 0123456789abcdef0123456789abcdef01234567)" 2
check "missing signing dir fails closed" "$(st "$clean" --signing-dir "$tmp/none")" 2
# Additional cases: historical messages, exact signing-file blobs, gitlinks, and tip-only dash checks.
git commit -q --allow-empty --author="fixture <user@prefix${dom^^}suffix>" -m author
author_commit=$(git rev-parse HEAD)
git commit -q --allow-empty -m later
check "private author email in history is found" "$(st HEAD)" 1
check "  by commit id" "$(said "^name $author_commit commit$")" 1
check "  without printing the identity" "$(grep -ciF "$dom" "$tmp/out" || true)" 0
git reset -q --hard "$clean"
GIT_COMMITTER_NAME="prefix${dom^^}suffix" git commit -q --allow-empty -m committer
check "private committer name is found" "$(st HEAD)" 1
check "  by commit id" "$(said "^name $(git rev-parse HEAD) commit$")" 1
git reset -q --hard "$clean"
git commit -q --allow-empty -m "refer to pre${dom^^}post"
check "a private name in a commit message is found" "$(st HEAD)" 1
check "  as a commit finding" "$(said '^name [0-9a-f]\{40\} commit$')" 1
git reset -q --hard "$clean"
printf 'alias-only-file' > "$tmp/sign/key-alias.txt"; c=$(dirty copied-alias.txt "$tmp/sign/key-alias.txt")
check "an exact copy of another signing file is found" "$(st "$c" --signing-dir "$tmp/sign")" 1
git reset -q --hard "$clean"
git update-index --add --cacheinfo "160000,$clean,mock/linked"; git commit -qm gitlink
check "a forbidden gitlink path is found" "$(st HEAD)" 1
check "  with the gitlink id" "$(said "^path $clean mock/linked$")" 1
git reset -q --hard "$clean"
mkdir -p licenses; printf 'a \xe2\x80\x94 b\n' > licenses/APACHE-LICENSE-2.0
git add licenses; git commit -qm licence
check "verbatim licence text is exempt from the dash rule" "$(st HEAD)" 0
c=$(dirty licenses/NOTICES.md licenses/APACHE-LICENSE-2.0)
check "a dash removed since the tip is not a finding" "$(st "$c")" 0
cp licenses/APACHE-LICENSE-2.0 licenses/NOTICES.md; git add licenses; git commit -qm inventory
check "the notices inventory is not exempt" "$(st HEAD)" 1
git reset -q --hard "$clean"
git rm -q release/allowed-signers; git commit -qm no-signer
check "a missing signer record is found" "$(st HEAD)" 1
check "  with the missing-object sentinel" "$(said '^signer 0\{40\} release/allowed-signers$')" 1
git reset -q --hard "$clean"
c=$(dirty "$(printf 'mock/\377')" "$tmp/clean")
check "a non-UTF-8 path is scanned" "$(st "$c")" 1
check "  shown hashed" "$(said '^path [0-9a-f]\{40\} sha256:[0-9a-f]\{64\}$')" 1
git reset -q --hard "$clean"
git commit -q --allow-empty -m parent; parent=$(git rev-parse HEAD)
git commit -q --allow-empty -m child; c=$(git rev-parse HEAD)
rm -f ".git/objects/${parent:0:2}/${parent:2}"
check "an unreadable ancestor fails closed" "$(st "$c")" 2
git reset -q --hard "$clean"
printf 'lost\n' > lost.txt; git add lost.txt; git commit -qm lost; c=$(git rev-parse HEAD); b=$(git rev-parse HEAD:lost.txt)
rm -f ".git/objects/${b:0:2}/${b:2}"
check "an unreadable blob fails closed" "$(st "$c")" 2
exit "$fail"
