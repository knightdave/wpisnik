#!/usr/bin/env bash
set -euo pipefail
umask 077
export LC_ALL=C

[[ $# == 1 && -n $1 && ! -e $1 && ! -L $1 ]] || exit 1
mkdir -- "$1"
out=$(cd -- "$1" && pwd -P)
work=$out/.build
mkdir -p -- "$work/home" "$work/src/content/post"
cleanup() { find "$work" -depth -delete; }
trap cleanup EXIT

fixture_git() {
    env -i PATH="$PATH" HOME="$work/home" LC_ALL=C GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CEILING_DIRECTORIES="$out" GIT_TERMINAL_PROMPT=0 git -C "$work" "$@"
}
commit() {
    local message=$1
    shift
    fixture_git -C "$work" add -- "$@"
    fixture_git -C "$work" -c user.name='Wpisnik fixture' -c user.email=fixture@example.invalid \
        -c commit.gpgsign=false commit -qm "$message"
}
# Match SiteRepoBuilder's history and post/media layout; these are synthetic bytes.
fixture_git -C "$work" init -q -b main --object-format=sha1 --template=
printf '# Site fixture\n' >"$work/README.md"
printf '{"name":"site"}\n' >"$work/package.json"
printf 'export default {};\n' >"$work/astro.config.mjs"
commit 'Create site' README.md package.json astro.config.mjs

post() {
    local number
    printf -v number '%02d' "$1"
    printf '%s\n' '---' "title: \"Post $number\"" "description: \"Entry $number\"" \
        "publishDate: 2026-01-${number}T10:00:00Z" 'tags: ["microblog"]' '---' '' \
        'This is a fixture post. Its words are invented. The site exists only for tests.' \
        >"$work/src/content/post/post-$number.md"
}
for ((i=1; i<=6; i++)); do post "$i"; done
commit 'Add first posts' src/content/post
for ((i=7; i<=12; i++)); do post "$i"; done
for ((i=0; i<3; i++)); do
    head -c 300000 /dev/urandom >"$work/image"
    sha=$(sha256sum <"$work/image")
    sha=${sha%% *}
    shard=public/media/${sha:0:2}/${sha:2:2}/${sha:4:2}
    mkdir -p -- "$work/$shard"
    mv -- "$work/image" "$work/$shard/$sha.webp"
done
commit 'Add remaining posts and media' src/content/post public/media
fixture_git -C "$work" branch preview
printf 'A final sentence was added.\n' >>"$work/src/content/post/post-12.md"
commit 'Edit the last post' src/content/post/post-12.md

for repo in site nofilter; do
    fixture_git clone -q --bare --no-local --template= "$work" "$out/$repo.git"
    fixture_git -C "$out/$repo.git" config --remove-section remote.origin
    fixture_git -C "$out/$repo.git" config gc.auto 0
done
fixture_git -C "$out/site.git" config uploadpack.allowFilter true
fixture_git -C "$out/site.git" config uploadpack.allowReachableSHA1InWant true
