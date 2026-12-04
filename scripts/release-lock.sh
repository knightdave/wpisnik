#!/bin/sh
# Usage: release-lock.sh acquire|release
# A repository-wide publish lock: the git ref refs/locks/publish. Creating a ref
# through the API is atomic and fails if it already exists. The ref points to a
# lock commit whose author date records when the lock was taken, so a lock left by
# a crashed run can be broken after LOCK_STALE_SECONDS.
# Every attempt makes a fresh lock commit, so time spent queueing never counts
# against the holder's lease. A stale lock is taken over with a non-forced ref
# update to a child of the stale commit: that is a fast-forward only while the ref
# still points to the stale commit, so two breakers cannot both win.
# acquire writes LOCK_SHA to $GITHUB_ENV; release never deletes the ref. It moves
# it by the same non-forced update to a released marker whose parent is LOCK_SHA.
# A released marker can be taken over immediately, without waiting for a lease.
set -eu
[ "${GITHUB_REPOSITORY:-}" = knightdave/wpisnik ] || { echo "::error::Unexpected release repository" >&2; exit 1; }
repo="repos/$GITHUB_REPOSITORY"
stale="${LOCK_STALE_SECONDS:-1200}"
wait="${LOCK_WAIT_SECONDS:-2400}"
poll="${LOCK_POLL_SECONDS:-15}"

api() { gh api --hostname github.com "$@"; }
held() { api "$repo/git/ref/locks/publish" --jq .object.sha 2>/dev/null; }

# Make a direct child; never force the ref over a competing child.
child() {
    api "$repo/git/commits" -f message="$2" \
        -f tree="$tree" -f "parents[]=$1" -f "author[name]=wpisnik-ci" \
        -f "author[email]=ci@invalid.example" -f "author[date]=$(date -u +%Y-%m-%dT%H:%M:%SZ)" --jq .sha
}
advance() { api -X PATCH "$repo/git/refs/locks/publish" -f sha="$1" -F force=false > /dev/null; }

# new_lock <parent>: sets mine to a lock commit dated now. Recorded before use, so
# release can clean up even if this step is cancelled right after taking the ref;
# release only moves the ref while it holds this sha. The last LOCK_SHA line wins.
new_lock() {
    mine=$(child "$1" "publish lock for run $GITHUB_RUN_ID")
    echo "LOCK_SHA=$mine" >> "$GITHUB_ENV"
}

available() {
    msg=$(api "$repo/git/commits/$1" --jq .message) || return 1
    case $msg in 'publish lock released'*) return 0 ;; esac
    taken=$(api "$repo/git/commits/$1" --jq .author.date) &&
        [ -n "$taken" ] && taken_s=$(date -d "$taken" +%s) || return 1
    age=$(( $(date +%s) - taken_s ))
    if [ "$age" -gt "$stale" ]; then
        echo "::warning::Breaking publish lock $1 taken $age s ago"
    else
        echo "Publish lock held by $1 for $age s; waiting"
        return 1
    fi
}

case "$1" in
acquire)
    tree=$(api "$repo/git/commits/$GITHUB_SHA" --jq .tree.sha)
    deadline=$(( $(date +%s) + wait ))
    while [ "$(date +%s)" -lt "$deadline" ]; do
        new_lock "$GITHUB_SHA"
        if api "$repo/git/refs" -f ref=refs/locks/publish -f sha="$mine" > /dev/null 2>&1; then
            echo "Publish lock acquired ($mine)"
            exit 0
        fi
        # Any lookup failure here (API error, odd date) only means retry.
        if other=$(held) && available "$other"; then
            new_lock "$other"
            if advance "$mine" 2>/dev/null; then
                echo "Publish lock acquired ($mine)"
                exit 0
            fi
        fi
        sleep "$poll"
    done
    echo "::error::Could not acquire the publish lock within $wait s"
    exit 1
    ;;
release)
    [ -n "${LOCK_SHA:-}" ] || { echo "No lock held"; exit 0; }
    # LOCK_SHA was recorded before acquisition: do not release an attempt that never won.
    current=$(held)
    if [ "$current" = "$LOCK_SHA" ]; then
        tree=$(api "$repo/git/commits/$LOCK_SHA" --jq .tree.sha)
        marker=$(child "$LOCK_SHA" "publish lock released by run $GITHUB_RUN_ID")
        if advance "$marker"; then
            echo "Publish lock released"
            exit 0
        fi
        current=$(held) # An API error is not proof of a takeover.
        if [ "$current" = "$LOCK_SHA" ]; then
            echo "::error::Failed to release the publish lock; its lease will go stale"
            exit 1
        fi
    fi
    echo "::warning::Publish lock no longer ours; leaving it alone"
    ;;
*)
    echo "usage: $0 acquire|release" >&2
    exit 2
    ;;
esac
