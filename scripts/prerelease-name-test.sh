#!/bin/sh
# Self-test for prerelease-name.sh in one temporary Git repository.
set -eu
script=$(cd "$(dirname "$0")" && pwd)/prerelease-name.sh
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
export HOME="$tmp" GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1
export GIT_AUTHOR_NAME=T GIT_AUTHOR_EMAIL=t@example.org GIT_COMMITTER_NAME=T GIT_COMMITTER_EMAIL=t@example.org
cd "$tmp"
git init -q -b main repo
cd repo
git commit -q --allow-empty -m first

gives() {
    out=$("$script" 7)
    [ "$out" = "$2" ] || { echo "FAIL $1: $out, want $2"; exit 1; }
    echo "ok   $1"
}
refuses() {
    name=$1; shift
    if out=$("$script" "$@" 2>&1); then echo "FAIL $name: printed $out"; exit 1; fi
    echo "ok   $name"
}

gives 'no tag starts at 0.1.0' 0.1.0-pre.7
git tag pre-6
gives 'a pre-release tag is not a release' 0.1.0-pre.7
git tag v0.1
refuses 'only a malformed release tag' 7
git tag v0.9.9
gives 'the patch after one release' 0.9.10-pre.7
git tag v0.10.0
git tag v0.11.08
gives 'by number, without the malformed one' 0.10.1-pre.7
git switch -q -c other
git commit -q --allow-empty -m other
git tag v2.0.0
git switch -q main
gives 'a tag outside this history does not count' 0.10.1-pre.7
for number in '' 0 07 7a; do refuses "the run number '$number'" "$number"; done
cd "$tmp"
git clone -q --depth 1 "file://$tmp/repo" shallow
cd shallow
refuses 'a shallow checkout' 7
