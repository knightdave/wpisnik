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
st() { if python3 -I "$audit" "$@" --approved-signers-sha256 "$asha" > "$tmp/out" 2>&1; then echo 0; else echo $?; fi; }
said() { grep -c "$1" "$tmp/out" || true; }
# This file is audited too: the private domain is assembled, and the pattern appears only as its exact literal.
dom=private; dom="$dom.test"; pat='internal-example|private\.test'
ssh-keygen -q -t ed25519 -N '' -C t -f "$tmp/k"
signer="t@$dom namespaces=\"git\" $(cut -d' ' -f1,2 "$tmp/k.pub")"

# clean: a test that quotes a key header, the approved signer, the pattern file, an em dash only in LICENSE
git init -q "$tmp/r"; cd "$tmp/r"
mkdir -p src release scripts
printf '%s\n' 'val header = "-----BEGIN OPENSSH PRIVATE KEY-----"' > src/KeyTest.kt
printf '%s\n' "$signer" > release/allowed-signers; asha=$(sha256sum release/allowed-signers | cut -c1-64)
printf "grep -qiE '%s'\n" "$pat" > scripts/readme-test.sh
printf 'GNU \xe2\x80\x94 licence\n' > LICENSE
git add -A; git commit -qm init; clean=$(git rev-parse HEAD)
check "clean history passes" "$(st "$clean")" 0
check "  says clean" "$(said "public-audit: clean $clean")" 1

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
printf 'see %s\n' "$dom" > "$tmp/n"; c=$(dirty docs/notes.md "$tmp/n")
check "private name in a doc is found" "$(st "$c")" 1
git reset -q --hard "$clean"
# The tip names the blob docs.txt, so git rev-list --objects would show only that name.
mkdir mock; printf 'shared\n' > mock/a.txt; git add -A; git commit -qm a; git mv mock/a.txt docs.txt; git commit -qm b; c=$(git rev-parse HEAD)
check "a blob once at a forbidden path, renamed since, is found" "$(st "$c")" 1
check "  at that path" "$(said '^path [0-9a-f]\{40\} mock/a.txt$')" 1
git reset -q --hard "$clean"
mkdir -p docs; cp scripts/readme-test.sh docs/copy.sh; git add -A; git commit -qm copy; c=$(git rev-parse HEAD)
check "the pattern file's blob at another path is found" "$(st "$c")" 1
check "  by the name rule at that path" "$(said '^name [0-9a-f]\{40\} docs/copy.sh$')" 1
git reset -q --hard "$clean"
printf "grep -qiE '%s'\n# %s\n" "$pat" "$dom" > scripts/readme-test.sh; git commit -qam extra; c=$(git rev-parse HEAD)
check "a name beside the pattern literal is found" "$(st "$c")" 1
git reset -q --hard "$clean"
printf '%s\n' "other@$dom $(cut -d' ' -f1,2 "$tmp/k.pub")" > release/allowed-signers; git commit -qam signer; c=$(git rev-parse HEAD)
check "a modified signer record at the tip is found" "$(st "$c")" 1
git reset -q --hard "$clean"
printf 'a \xe2\x80\x93 b\n' > src/dash.md; git add -A; git commit -qm dash; c=$(git rev-parse HEAD)
check "en dash in the tree is found" "$(st "$c")" 1
git reset -q --hard "$clean"
printf '%s\n' "x@example.org namespaces=\"git\" $(cut -d' ' -f1,2 "$tmp/k.pub")" > release/allowed-signers; git commit -qam signer2; c=$(git rev-parse HEAD)
check "a replaced signer record without the name is found" "$(st "$c")" 1
check "  by the signer rule" "$(said '^signer [0-9a-f]\{40\} release/allowed-signers$')" 1
git reset -q --hard "$clean"

# Paths: a private name only in a file name, and a file name that would forge an output line.
printf 'clean\n' > "$tmp/clean"; c=$(dirty "docs/$dom-notes.md" "$tmp/clean")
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
printf 'see %s\n' "$dom" > docs.md; git add -A; git commit -qm hidden; c=$(git rev-parse HEAD)
git reset -q --hard "$clean"; git commit -q --allow-empty -m stand-in; git replace "$c" "$(git rev-parse HEAD)"
check "a commit hidden behind a replacement is still audited" "$(st "$c")" 1
git replace -d "$c" > /dev/null; git reset -q --hard "$clean"
git clone -q --depth 1 "file://$tmp/r" "$tmp/shallow"
check "shallow history fails closed" "$(cd "$tmp/shallow" && st HEAD)" 2
git rev-parse "$clean" > .git/info/grafts
check "grafted history fails closed" "$(st "$clean")" 2
rm .git/info/grafts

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
git commit -q --allow-empty --author="t <t@$dom>" -m author
check "author metadata is not scanned" "$(st HEAD)" 0
git commit -q --allow-empty -m "refer to ${dom^^}"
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
