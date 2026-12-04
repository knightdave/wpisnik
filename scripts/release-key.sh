#!/usr/bin/env bash
# Create or verify the local release key, then publish its public certificate pin.
set -euo pipefail
umask 077
export LC_ALL=C

die() { printf 'release-key: %s\n' "$*" >&2; exit 1; }
[[ $# == 2 ]] || die 'usage: release-key.sh <signing dir> <pin file>'
dir=$1
pin=$2
parent=$(dirname -- "$dir")
name=$(basename -- "$dir")
[[ -d $parent && -n $name && $name != . && $name != .. && $name != / && $dir != */ ]] || die 'invalid signing directory path'
# Keep the public pin outside the four-file key set, even through parent links.
dir_abs=$(realpath -m -- "$dir")
pin_abs=$(realpath -m -- "$pin")
[[ $pin_abs != "$dir_abs" && $pin_abs != "$dir_abs/"* ]] || die 'certificate pin must be outside the signing directory'
lock=$parent/.$name.lock
[[ $pin_abs != "$(realpath -m -- "$lock")" ]] || die 'certificate pin must be separate from the signing lock'
[[ ! -L $lock && ( ! -e $lock || ( -f $lock && -O $lock ) ) ]] || die 'invalid signing lock'
exec {lock_fd}>>"$lock"
flock -x "$lock_fd"

work=$(mktemp -d)
stage=''
pin_tmp=''
cleanup() {
    rm -rf -- "$work"
    if [[ -n $stage ]]; then rm -rf -- "$stage"; fi
    if [[ -n $pin_tmp ]]; then rm -f -- "$pin_tmp"; fi
}
trap cleanup EXIT
trap 'exit 1' HUP INT TERM
shopt -s dotglob nullglob
files=(wpisnik-release.jks keystore-password.txt key-password.txt key-alias.txt)
invalid() { die "$dir is incomplete or inconsistent: $1; nothing changed"; }

validate() {
    local folder=$1 file
    [[ -d $folder && ! -L $folder && -O $folder && $(stat -c %a -- "$folder") == 700 ]] || invalid 'directory owner, type or mode'
    local -a entries=("$folder"/*)
    [[ ${#entries[@]} == 4 ]] || invalid 'expected four files'
    for file in "${files[@]}"; do
        file=$folder/$file
        [[ -f $file && ! -L $file && -s $file && -O $file && $(stat -c %a -- "$file") == 600 ]] || invalid 'file owner, type, size or mode'
    done
    printf %s wpisnik | cmp -s -- - "$folder/key-alias.txt" || invalid 'unexpected key alias'
    cmp -s -- "$folder/key-password.txt" "$folder/keystore-password.txt" || invalid 'PKCS12 passwords differ'
    # cmp only reads the password file.
    # shellcheck disable=SC2094
    tr -d '\000\r\n' <"$folder/key-password.txt" | cmp -s -- - "$folder/key-password.txt" || invalid 'invalid password file format'
    local -a store=(-storetype PKCS12 -keystore "$folder/wpisnik-release.jks" -alias wpisnik -storepass:file "$folder/keystore-password.txt")
    keytool -exportcert "${store[@]}" -file "$work/cert.der" </dev/null >/dev/null 2>&1 || invalid 'certificate export failed'
    keytool -certreq "${store[@]}" -keypass:file "$folder/key-password.txt" -file "$work/request" </dev/null >/dev/null 2>&1 || invalid 'private key proof failed'
}

if [[ -e $dir || -L $dir ]]; then
    validate "$dir"
else
    [[ ! -e $pin && ! -L $pin ]] || die "$pin exists but there is no key; nothing changed"
    for old in "$parent/.$name.staging."*; do
        [[ -d $old && ! -L $old && -O $old ]] || die 'unexpected staging entry'
        rm -rf --one-file-system -- "$old"
    done
    stage=$(mktemp -d -- "$parent/.$name.staging.XXXXXX")
    python3 -I -c 'import secrets, string, sys; sys.stdout.write("".join(secrets.choice(string.ascii_letters + string.digits) for _ in range(40)))' >"$stage/keystore-password.txt"
    cp -- "$stage/keystore-password.txt" "$stage/key-password.txt"
    printf %s wpisnik >"$stage/key-alias.txt"
    keytool -genkeypair -storetype PKCS12 -keystore "$stage/wpisnik-release.jks" -alias wpisnik \
        -keyalg RSA -keysize 4096 -validity 10000 -dname 'CN=Wpisnik' \
        -storepass:file "$stage/keystore-password.txt" -keypass:file "$stage/key-password.txt" </dev/null >/dev/null 2>&1 || die 'key generation failed'
    validate "$stage"
    python3 -I - "$stage" "$dir" <<'PY'
import ctypes
import os
import sys

libc = ctypes.CDLL(None, use_errno=True)
at_fdcwd = -100
rename_noreplace = 1
if libc.renameat2(at_fdcwd, os.fsencode(sys.argv[1]), at_fdcwd, os.fsencode(sys.argv[2]), rename_noreplace) != 0:
    sys.exit("release-key: cannot promote signing directory: " + os.strerror(ctypes.get_errno()))
PY
    stage=''
fi

hash=$(sha256sum <"$work/cert.der")
digest=${hash%% *}
pin_dir=$(dirname -- "$pin")
mkdir -p -- "$pin_dir"
if [[ ! -e $pin && ! -L $pin ]]; then
    pin_tmp=$(mktemp -- "$pin_dir/.signing-cert.XXXXXX")
    printf '%s\n' "$digest" >"$pin_tmp"
    # If a concurrent caller supplied a pin, validate its bytes below.
    ln -T -- "$pin_tmp" "$pin" 2>/dev/null || [[ -e $pin || -L $pin ]] || die 'could not publish certificate pin'
    rm -f -- "$pin_tmp"
    pin_tmp=''
fi
if [[ ! -f $pin || -L $pin ]] || ! printf '%s\n' "$digest" | cmp -s -- - "$pin"; then
    die "$pin differs from the keystore; never overwritten"
fi
sync -- "${files[@]/#/"$dir/"}" "$dir" "$parent" "$pin" "$pin_dir" || die 'sync failed; the set is not known to be durable'
printf 'release-key: digest %s\n' "$digest"
