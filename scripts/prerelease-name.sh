#!/bin/sh
# Usage: prerelease-name.sh <run number>
# Prints the patch after the highest reachable vX.Y.Z tag, then -pre.<run number>. Without such a
# tag: 0.1.0-pre.<run number>. Only reads.
set -euf
die() { echo "::error::No pre-release name: $*" >&2; exit 1; }
case ${1-} in ''|0*|*[!0-9]*) die "the run number must be a positive number without padding" ;; esac
[ "$(git rev-parse --is-shallow-repository)" = false ] || die "the tags need the full history (fetch-depth: 0)"
tags=$(git tag --merged HEAD --list 'v*')
number='(0|[1-9][0-9]*)'
highest=$(printf '%s\n' "$tags" | sed -nE "s/^v($number\\.$number\\.$number)\$/\\1/p" | sort -t. -k1,1n -k2,2n -k3,3n | tail -n 1)
if [ -n "$highest" ]; then
    base=${highest%.*}.$((${highest##*.} + 1))
else
    # A release with a bad name must not look like a project without releases.
    [ -z "$tags" ] || die "reachable v tags, none named vX.Y.Z: $(echo "$tags" | tr '\n' ' ')"
    base=0.1.0
fi
echo "$base-pre.$1"
