#!/usr/bin/env bash
set -euo pipefail
export LC_ALL=C

refuse() { printf '%s\n' 'wpisnik-gate: refused' >&2; exit 1; }
pattern="^(git-upload-pack|git-receive-pack) '([^']+)'$"
[[ ${SSH_ORIGINAL_COMMAND:-} =~ $pattern ]] || refuse
service=${BASH_REMATCH[1]#git-} path=${BASH_REMATCH[2]}
dir=${0%/*}
[[ $dir == /* ]] || refuse
matched=0
while IFS= read -r allowed; do
    if [[ $path == "$allowed" ]]; then matched=1; break; fi
done <"$dir/allowed"
(( matched )) || refuse
canonical=$(realpath -e -- "$path" 2>/dev/null) || refuse
[[ $canonical == "$path" && -d $path ]] || refuse
IFS= read -r git <"$dir/git-path" || refuse
[[ $git == /* && -x $git ]] || refuse
# Leave time to observe the progress dialog on the local, otherwise instant fixture.
if [[ $service == upload-pack && -f $dir/slow-read ]]; then sleep 1; fi
protocol=()
if [[ ${GIT_PROTOCOL:-} =~ ^version=[012]$ ]]; then protocol+=("GIT_PROTOCOL=$GIT_PROTOCOL"); fi
exec env -i PATH="${git%/*}" HOME="${dir%/*}/home" LC_ALL=C GIT_CONFIG_NOSYSTEM=1 \
    GIT_CONFIG_GLOBAL=/dev/null GIT_TERMINAL_PROMPT=0 "${protocol[@]}" "$git" "$service" "$path"
