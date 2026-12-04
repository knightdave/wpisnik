#!/usr/bin/env bash
# Create or verify the local release key, then publish its public certificate pin.
set -euo pipefail
umask 077
export LC_ALL=C

die() { printf 'release-key: %s\n' "$*" >&2; exit 1; }
[[ $# == 2 ]] || die 'usage: release-key.sh <signing dir> <pin file>'
dir=$1
pin=$2
parent=$(realpath -e -- "$(dirname -- "$dir")") || die 'invalid signing directory parent'
name=$(basename -- "$dir")
[[ -d $parent && -n $name && $name != . && $name != .. && $name != / && $dir != */ ]] || die 'invalid signing directory path'
dir=${parent%/}/$name
lock=${parent%/}/.$name.lock

# Resolve the parent once for validation, creation, publication and sync.
# Leave the final component unresolved so a symlink can never supply the pin.
pin_name=$(basename -- "$pin")
[[ -n $pin_name && $pin != */ && $pin_name != . && $pin_name != .. ]] || die 'invalid certificate pin filename'
pin_dir=$(realpath -m -- "$(dirname -- "$pin")") || die 'invalid certificate pin directory'
pin=${pin_dir%/}/$pin_name
[[ $pin != "$dir" && $pin != "$dir/"* ]] || die 'certificate pin must be outside the signing directory'
[[ $pin != "$lock" && $pin != "${parent%/}/.$name.staging."* ]] || die 'certificate pin overlaps reserved signing paths'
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

fresh=yes
if [[ -e $dir || -L $dir ]]; then
    validate "$dir"
    fresh=no
fi

mkdir -p -- "$pin_dir" || die 'could not prepare certificate pin directory'
# lstat distinguishes ENOENT from an inaccessible or otherwise invalid path.
pin_state=$(python3 -I - "$pin" <<'PY'
import os
import stat
import sys

try:
    mode = os.lstat(sys.argv[1]).st_mode
except FileNotFoundError:
    print("absent")
except OSError:
    sys.exit("release-key: cannot inspect certificate pin")
else:
    print("regular" if stat.S_ISREG(mode) else "invalid")
PY
)
if [[ $pin_state == absent ]]; then
    pin_tmp=$(mktemp -- "$pin_dir/.signing-cert.XXXXXX") || die 'could not stage certificate pin'
elif [[ $fresh == yes ]]; then
    die "$pin exists but there is no key; nothing changed"
elif [[ $pin_state != regular ]]; then
    die "$pin is not a regular certificate pin; nothing changed"
fi

if [[ $fresh == yes ]]; then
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
fi

hash=$(sha256sum <"$work/cert.der")
digest=${hash%% *}
if [[ -n $pin_tmp ]]; then
    printf '%s\n' "$digest" >"$pin_tmp" || die 'could not write staged certificate pin'
fi

promoted=no
if [[ -n $stage ]]; then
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
    promoted=yes
fi

pin_error() {
    if [[ $promoted == yes ]]; then
        die "$1; validated key retained at $dir; correct the pin destination and rerun"
    fi
    die "$1"
}

if [[ -n $pin_tmp ]]; then
    # Another process can publish the same fingerprint first. Validate it below.
    ln -T -- "$pin_tmp" "$pin" 2>/dev/null || [[ -e $pin || -L $pin ]] || pin_error 'could not publish certificate pin'
fi
if [[ ! -f $pin || -L $pin ]] || ! printf '%s\n' "$digest" | cmp -s -- - "$pin"; then
    pin_error "$pin differs from the keystore; never overwritten"
fi
if [[ -n $pin_tmp ]]; then rm -- "$pin_tmp"; pin_tmp=''; fi

# The signing parent already existed before provisioning. Sync toward its
# common ancestor with the pin, including on retry after an interrupted mkdir.
pin_dirs=("$pin_dir")
ancestor=$pin_dir
while [[ $ancestor != / && $parent != "$ancestor" && $parent != "$ancestor/"* ]]; do
    ancestor=$(dirname -- "$ancestor")
    pin_dirs+=("$ancestor")
done
sync -- "${files[@]/#/"$dir/"}" "$dir" "$parent" "$pin" "${pin_dirs[@]}" || die 'sync failed; the set is not known to be durable'
printf 'release-key: digest %s\n' "$digest"
