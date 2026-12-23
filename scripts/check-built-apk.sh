#!/bin/sh
# Usage: check-built-apk.sh <aapt2> <apk> <version code> <version name> <commit>
# Exits non-zero unless the release APK was built as that version from that commit.
set -eu
die() { echo "::error::Built APK check failed: $*" >&2; exit 1; }
[ $# -eq 5 ] && [ -n "$5" ] || die "usage: check-built-apk.sh <aapt2> <apk> <version code> <version name> <commit>"
badging=$("$1" dump badging "$2") || die "aapt2 cannot read $2"
case $badging in
    "package: name='pl.rycerz.wpisnik' versionCode='$3' versionName='$4' "*) ;;
    *) die "$2 is '$(echo "$badging" | head -n 1)', expected version $4 with code $3" ;;
esac
[ "$(unzip -p "$2" META-INF/version-control-info.textproto | sed -n 's/^ *revision: "\(.*\)"$/\1/p')" = "$5" ] ||
    die "$2 was not built from $5"
echo "$2 is $4 ($3) from $5."
