#!/usr/bin/env bash
# Self-test for release-key.sh: fresh, complete rerun, interrupted, incomplete, wrong passwords, wrong alias,
# symlinked file, certificate without key, pin conflict, pin without key, two simultaneous runs, failed sync.
set -euo pipefail
export LC_ALL=C
here="$(cd "$(dirname "$0")" && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf -- "$tmp"' EXIT
umask 077
fail=0
check() { if [ "$2" = "$3" ]; then echo "ok   $1"; else echo "FAIL $1 (got '$2', want '$3')"; fail=1; fi; }
st() { if bash "$here/release-key.sh" "$@" >> "$tmp/out" 2>&1; then echo 0; else echo "$?"; fi; }
names() { find "$1" -maxdepth 1 -mindepth 1 -printf '%f\n' | sort; }
sums() { (cd "$1" && sha256sum -- * | sort); }
mkdir "$tmp/keys" "$tmp/keys2" "$tmp/keys3" "$tmp/keys4"
D=$tmp/keys/wpisnik-signing P=$tmp/repo/release/signing-cert.sha256

check "fresh run creates the set" "$(st "$D" "$P")" 0
check "  folder 700, files 600" "$(stat -c %a "$D") $(stat -c %a "$D"/* | sort -u)" "700 600"
check "  exactly the four files" "$(names "$D" | tr '\n' ' ')" "key-alias.txt key-password.txt keystore-password.txt wpisnik-release.jks "
keytool -exportcert -keystore "$D/wpisnik-release.jks" -storepass:file "$D/keystore-password.txt" -alias wpisnik -file "$tmp/c.der" > /dev/null 2>&1
check "  pin is the DER certificate's SHA-256" "$(cat "$P")" "$(sha256sum "$tmp/c.der" | cut -c1-64)"
check "  pin is one line of 65 bytes" "$(stat -c %s "$P")" 65
before="$(sums "$D") $(cat "$P")"
check "complete rerun succeeds" "$(st "$D" "$P")" 0
check "  and changes no byte" "$(sums "$D") $(cat "$P")" "$before"

cp -a "$D" "$tmp/keys/incomplete"; rm "$tmp/keys/incomplete/key-alias.txt"; b=$(sums "$tmp/keys/incomplete")
check "incomplete set is refused" "$(st "$tmp/keys/incomplete" "$tmp/p2")" 1
check "  untouched and no pin written" "$(sums "$tmp/keys/incomplete") $([ -e "$tmp/p2" ] && echo pin || echo none)" "$b none"

cp -a "$D" "$tmp/keys/wrong"; printf '%s' not-the-password > "$tmp/keys/wrong/keystore-password.txt"; b=$(sums "$tmp/keys/wrong")
check "wrong password is refused" "$(st "$tmp/keys/wrong" "$tmp/p3")" 1
check "  untouched" "$(sums "$tmp/keys/wrong")" "$b"

cp -a "$D" "$tmp/keys/wrongkey"; printf '%s' not-the-password > "$tmp/keys/wrongkey/key-password.txt"
check "wrong key password alone is refused" "$(st "$tmp/keys/wrongkey" "$tmp/p3")" 1
cp -a "$D" "$tmp/keys/alias"; printf '%s' other > "$tmp/keys/alias/key-alias.txt"
check "another alias is refused" "$(st "$tmp/keys/alias" "$tmp/p3")" 1
cp -a "$D" "$tmp/keys/link"; mv "$tmp/keys/link/key-alias.txt" "$tmp/alias-elsewhere"; ln -s "$tmp/alias-elsewhere" "$tmp/keys/link/key-alias.txt"
check "a symlinked file is refused" "$(st "$tmp/keys/link" "$tmp/p3")" 1
# The same passwords and alias, but a store holding only the certificate: -exportcert works, no key can sign.
cp -a "$D" "$tmp/keys/certonly"; rm "$tmp/keys/certonly/wpisnik-release.jks"
keytool -importcert -noprompt -storetype PKCS12 -keystore "$tmp/keys/certonly/wpisnik-release.jks" \
  -storepass:file "$D/keystore-password.txt" -alias wpisnik -file "$tmp/c.der" > /dev/null 2>&1
check "a store with only the certificate is refused" "$(st "$tmp/keys/certonly" "$tmp/p3")" 1
check "  and no pin written by any refused set" "$([ -e "$tmp/p3" ] && echo pin || echo none)" none

printf '%064d\n' 0 > "$tmp/p4"
check "a different existing pin is refused" "$(st "$D" "$tmp/p4")" 1
check "  and never overwritten" "$(cat "$tmp/p4")" "$(printf '%064d' 0)"
check "a pin without a key is refused" "$(st "$tmp/keys4/wpisnik-signing" "$tmp/p4")" 1
check "  before any key or staging folder is made" "$(names "$tmp/keys4" | tr '\n' ' ')" ".wpisnik-signing.lock "

mkdir "$tmp/keys2/.wpisnik-signing.staging.abcdef"; printf x > "$tmp/keys2/.wpisnik-signing.staging.abcdef/keystore-password.txt"
check "an interrupted run is redone" "$(st "$tmp/keys2/wpisnik-signing" "$tmp/p5")" 0
check "  staging gone, four files" "$(names "$tmp/keys2" | tr '\n' ' ')$(names "$tmp/keys2/wpisnik-signing" | wc -l)" ".wpisnik-signing.lock wpisnik-signing 4"
mkdir "$tmp/keys2/empty"
check "an empty folder in the way is refused" "$(st "$tmp/keys2/empty" "$tmp/p6")" 1

st "$tmp/keys3/wpisnik-signing" "$tmp/p7" > "$tmp/r1" & st "$tmp/keys3/wpisnik-signing" "$tmp/p7" > "$tmp/r2" & wait
check "two simultaneous runs both succeed" "$(cat "$tmp/r1" "$tmp/r2" | tr -d '\n')" 00
check "  with one key set" "$(names "$tmp/keys3" | tr '\n' ' ')$(names "$tmp/keys3/wpisnik-signing" | wc -l)" ".wpisnik-signing.lock wpisnik-signing 4"
check "  and its pin" "$(st "$tmp/keys3/wpisnik-signing" "$tmp/p7")" 0

# A stand-in sync logs its operands and fails while sync-fails exists.
mkdir "$tmp/bin"
printf '#!/bin/sh\nprintf "%%s\\n" "$@" >> "%s/synced"\n[ ! -e "%s/sync-fails" ]\n' "$tmp" "$tmp" > "$tmp/bin/sync"; chmod +x "$tmp/bin/sync"
touch "$tmp/sync-fails"
check "a failed sync is refused" "$(PATH="$tmp/bin:$PATH" st "$D" "$P")" 1
check "  and reported last" "$(tail -n 1 "$tmp/out")" "release-key: sync failed; the set is not known to be durable"
rm "$tmp/sync-fails" "$tmp/synced"
check "a run that succeeds has synced" "$(PATH="$tmp/bin:$PATH" st "$D" "$P")" 0
check "  the folder, the keystore and the pin" "$(grep -cxF -e "$D" -e "$D/wpisnik-release.jks" -e "$P" "$tmp/synced")" 3
rc=0
grep -qF -f "$D/keystore-password.txt" "$tmp/out" || rc=$?
check "no password in any output" "$rc" 1
check "a pin inside the key set is refused" "$(st "$D" "$D/pin")" 1
check "  four files remain" "$(names "$D" | wc -l)" 4
ln -s "$P" "$tmp/linked-pin"
check "a symlinked pin is refused" "$(st "$D" "$tmp/linked-pin")" 1

# Preparing an invalid pin destination must never leave a new permanent key.
touch "$tmp/not-a-directory"
check "a non-directory pin parent is refused" "$(st "$tmp/keys/new-key" "$tmp/not-a-directory/pin")" 1
check "no new key on destination refusal" "$(names "$tmp/keys" | grep -cFx new-key || [[ $? == 1 ]])" 0

nested=$tmp/independent/new/child/pin
for attempt in fresh retry; do
    : >"$tmp/synced"
    check "$attempt nested pin sync succeeds" "$(PATH="$tmp/bin:$PATH" st "$D" "$nested")" 0
    check "$attempt sync covers pin ancestry in order" \
        "$(grep -Fx -e "$nested" -e "${nested%/*}" -e "$tmp/independent/new" -e "$tmp/independent" -e "$tmp" "$tmp/synced")" \
        "$(printf '%s\n' "$nested" "${nested%/*}" "$tmp/independent/new" "$tmp/independent" "$tmp")"
done
# Resolve the pin parent before mkdir, including a spelling that crosses the key set.
check "normalize the pin parent" "$(st "$D" "$D/unwanted/../../normalized.sha256")" 0
check "normalized pin matches the production-format pin" "$(cmp -s "$P" "$tmp/keys/normalized.sha256" && echo equal)" equal
check "normalized path leaves the key reusable" "$(st "$D" "$P")" 0

# An error at the final publish cannot safely undo a promoted key.
mkdir "$tmp/no-link"
printf '#!/bin/sh\nexit 1\n' >"$tmp/no-link/ln"
chmod +x "$tmp/no-link/ln"
retained=$tmp/keys/retained
check "late pin publication failure returns 1" "$(PATH="$tmp/no-link:$PATH" st "$retained" "$tmp/late-pin")" 1
check "publication failure reports recovery" "$(grep -Fc "validated key retained at $retained" "$tmp/out")" 1
retained_sums=$(sums "$retained")
check "retry publishes the pin for the retained key" "$(st "$retained" "$tmp/late-pin")" 0
check "retry preserves the retained key" "$(sums "$retained")" "$retained_sums"
exit "$fail"
