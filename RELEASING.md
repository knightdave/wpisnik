# Releasing Wpisnik

GitHub Actions builds pre-releases from pushes to `main` and normal releases from signed `vX.Y.Z` tags. The release concurrency group is per Git ref, with `cancel-in-progress: false`. An active main build can finish. A newer push can replace a pending main build before it starts. The versionCode check can also supersede an older run.

## The version

The versionCode is the CI run number `N`. The owner chooses each normal version. Its versionName is the tag name without the `v`. For a main build, CI takes the highest reachable numeric `vX.Y.Z`, raises its patch number and appends `-pre.N`. With no reachable version tag the name is `0.1.0-pre.N`. If all reachable tags beginning with `v` are malformed, the build stops. Pre-release tags are named `pre-N`.

## Public history audit

Before publishing, set `WPISNIK_PRIVATE_TERMS_FILE` to the absolute path of a readable plaintext file outside Git. List one private marker per line in UTF-8. Blank lines and surrounding whitespace are ignored. Matching uses case-insensitive substrings. Maintain the policy locally and include every private name, path fragment and infrastructure identifier that must stay out of public history.

Run `python3 -I scripts/public-audit.py "$candidate"` with the commit ID or annotated tag you intend to publish. For an annotated release, pass the tag itself so its name, tagger and message are checked along with the commit history. The audit requires a nonempty policy and exits zero only after a clean scan. The allowed dot-directories are the top-level `.github` and `.githooks`. To apply the same marker policy to documentation in the working tree, run `bash scripts/readme-test.sh` with the variable set.

## The freeze

Start with a clean checkout of the exact candidate commit. The newest push run of `ci.yml` on `main` for that SHA must succeed. The candidate must also pass the `setup-read` and `write-send` scenarios of the [emulator guide](tools/emulator/README.md) on both emulator images, so the minified app has set up a site, read it, and sent a post online and after an outage.

Set `sha` to the full candidate commit ID and run this block in Bash. It keeps a transcript of each run, stops at the first failed run or evidence check, and prints the directory containing the records. Then look at the first frames of `write-send` as the emulator guide describes.

```bash
(
    set -eu
    : "${sha:?Set sha to the full tested commit ID}"
    records=$(mktemp -d)
    printf 'Candidate records: %s\n' "$records"
    source tools/emulator/run-device-gate.sh
    for scenario in setup-read write-send; do
        for image in min newest; do
            log="$records/$scenario-$image.driver"
            rc=0
            tools/emulator/run-device-gate.sh --image "$image" --scenario "$scenario" --commit "$sha" >"$log" || rc=$?
            printf '%s\n' "$rc" > "$records/$scenario-$image.exit"
            cat "$log"
            if (( rc != 0 )); then exit "$rc"; fi

            mapfile -t paths < <(sed -n 's/^EVIDENCE //p' "$log")
            [[ ${#paths[@]} == 1 && -d ${paths[0]} ]] || exit 1
            evidence=${paths[0]}
            scenario_ok "$evidence" "$image" "$sha" "$scenario" > "$records/$scenario-$image.bundle" || exit $?
            grep -Fx "BUNDLE OK ${evidence##*/}" "$records/$scenario-$image.bundle" || exit 1
        done
    done
)
```

Record a candidate only if the block exits 0. Keep all four driver exit records and the corresponding `EVIDENCE` paths in the candidate ledger. From each verified bundle's `provenance.txt`, copy `SOURCE`, `TREE` and the APK digests. A driver can import a bundle before reporting a cleanup failure, so an imported bundle alone cannot establish that the gate passed.

Before the first normal release, the candidate ledger must also contain a check by hand against a real Git host and the **full** physical Pixel result. Run `tools/emulator/pixel-gate.sh` and record its success as `PIXEL GATE PASSED <date>: <model> API <sdk>, evidence <folder>` in that ledger. A run with `--only` produces `PIXEL GATE PARTIAL` and leaves the first release blocked. For later releases the Pixel run is a trial. An installation fix ships as a new patch.

Record `Candidate passed: <SHA>` only after all applicable checks above pass and the remote `main` still names that commit. From that record until publication and verification, freeze merges to `main`. A necessary repair replaces the candidate and repeats its checks. If tagging stops or its outcome is unknown, the freeze continues until the owner decides.

## Candidate retention

Confirm that `pre-N` actually published before handing its APK to the owner. Check the downloaded APK's certificate, package, versionName and versionCode as described under **Verify**. Keep the candidate release and its asset unedited until the trial ends. A new push does not replace that trial build, but once `main` moves, tagging requires validation of a new candidate.

## Make the tag

From the main checkout, set `version` to the owner's numeric version without the leading `v`, `sha` to the full tested commit ID and `ledger` to the candidate ledger. Use the helper from that commit. Check both fully expanded URL lists before the first fetch. The final dot preserves trailing empty entries in shell substitutions.

```bash
set -o pipefail
expected=$(printf 'https://github.com/knightdave/wpisnik.git\n.') &&
    urls=$(git remote get-url --all origin && printf .) && test "$urls" = "$expected" &&
    urls=$(git remote get-url --push --all origin && printf .) && test "$urls" = "$expected" &&
    GIT_NO_REPLACE_OBJECTS=1 git fetch --no-tags --no-prune --no-prune-tags --refmap= origin refs/heads/main &&
    GIT_NO_REPLACE_OBJECTS=1 git show "$sha:scripts/tag-release.sh" |
        bash -s -- "$version" "$sha" SHA256:PtPAxwgKEbi47CtvfmAp8yRCRrzf+3lyQBtfrIWH7NM "$ledger"
```

The helper checks the last candidate-passed record, requires the sole origin fetch and push URLs to equal the URL above (including Git rewrites), fetches only the named ref, and checks `main` directly on origin. It checks the newest matching GitHub push run and reads the allowed signers from the tested commit. To inspect that run:

```sh
gh run list --repo github.com/knightdave/wpisnik --workflow ci.yml --branch main --event push --commit "$sha"
```

The helper verifies the annotated tag object's own name, direct commit target, SSH signature and fingerprint. If origin already has the tag, it verifies the advertised object and refuses a conflicting local tag. If only a local tag exists, it verifies that object before pushing. Otherwise it creates a signed annotated tag and performs the same checks. It pushes only the verified tag object and reads it back from origin. A pushed tag is permanent.

Check the exit status and final `tag-release:` line. If a push failed or its reply was lost, repeat the same procedure to verify what origin actually holds. For a signing failure, record `tag not pushed: signing failed` and give the owner the filled-in command. An invalid local-only tag requires the owner's inspection.

## The tag guard in CI

The release job runs for eligible pushes to the public Wpisnik repository and requires the same run's secret-free `check` job. Before invoking the commit's guard, the workflow confirms the commit is in the history of `refs/remotes/origin/main`. A normal release requires an annotated tag named exactly `vX.Y.Z` pointing directly to that commit, and a valid signature from its `release/allowed-signers`. The guard hands the signed tag object ID to the publisher separately from the commit ID.

The release APK is built once, unsigned, by the `app-apk` shard, which also checks its bundled notices and permissions. The release job downloads that file from the same run, confirms its version and commit, signs it with `apksigner` and runs no Gradle. Only its signing step receives the signing credentials. It decodes the keystore in a private temporary directory and removes it on exit, with an additional cleanup step. The workflow then checks the signed APK's permissions and certificate before acquiring the publish lock. A certificate mismatch requires owner investigation. Preserve the trusted certificate pin.

## Publishing

The publisher serializes decisions across refs with `refs/locks/publish`. The holder releases it by a non-forced fast-forward to a “publish lock released” marker whose parent is the held commit. A waiting run can take that marker immediately. Takeover of an active lock requires an expired lease (20 minutes by default). A replaced holder cannot release its successor's lock. The protocol keeps the ref across releases.

Under the lock, the publisher reads all pages of releases and checks the exact tag. A tag at another commit fails. For normal releases the tag must also be the signed object verified by CI. The publisher handles the run's own tag before deciding whether a newer run supersedes it:

- An existing release is complete only if the tag points to this commit, the release is public and has the correct pre-release flag, the notes contain separate lines `versionCode: N` and `commit: <SHA>`, and there is exactly one uploaded asset named `wpisnik-<version>.apk` whose GitHub SHA-256 digest matches this run's APK. A complete match finishes the run. A draft, incomplete release or mismatch fails it.
- For a new release, the proposed versionCode must exceed every other non-draft release's code, taken from its `pre-N` tag or a `versionCode: N` line. A superseded main run skips publication. A superseded normal tag run fails. A draft of another tag cannot supersede a build.
- After creating the release, CI reads back the release and tag and requires the same completeness and identity checks. An interrupted or unverified create requires inspection before taking recovery action.

## Verify

1. Confirm the release job succeeded. For a normal release, inspect the release notes, channel, asset, commit and versionCode. Compare the code to all earlier non-draft releases, including pre-releases. The latest normal release must be the new tag.

   ```sh
   gh release view "v$version" --repo github.com/knightdave/wpisnik --json tagName,isDraft,isPrerelease,assets,body
   gh api --hostname github.com --paginate repos/knightdave/wpisnik/releases --jq '.[] | select(.draft == false) | [.tag_name,.body]'
   gh api --hostname github.com repos/knightdave/wpisnik/releases/latest --jq .tag_name
   ```

2. Download the named asset into an empty directory, then run the checks from a trusted checkout. Set `download_dir` to the absolute path of that directory.

   ```sh
   gh release download "v$version" --repo github.com/knightdave/wpisnik --pattern "wpisnik-$version.apk" --dir "$download_dir"
   apk="$download_dir/wpisnik-$version.apk"
   bt=$(scripts/sdk-versions.sh | sed -n 's/^build_tools=//p')
   scripts/check-signing-cert.sh "$ANDROID_HOME/build-tools/$bt/apksigner" "$apk" release/signing-cert.sha256
   "$ANDROID_HOME/build-tools/$bt/aapt2" dump badging "$apk"
   ```

   Require one matching signer, package `pl.rycerz.wpisnik`, the expected versionName and the versionCode from the release notes. For a candidate use tag `pre-N` and the full pre-release versionName when downloading and checking it.

## Rollback

A transient failure can be retried with `gh run rerun "$run_id" --repo github.com/knightdave/wpisnik --failed`. If the release already exists, the rerun verifies it. A rebuilt APK with different bytes fails that check. Download the existing asset, verify its signer and badging as above, and record the result. Leave the published asset intact.

A draft can reserve a tag before GitHub creates the Git ref. The publisher's draft error identifies a tag collision. Before removing a draft, establish who created it:

1. Inspect the failed workflow run and its publish log. Record its repository, triggering ref, commit, run number (`N`), release channel and expected tag. Confirm that this attempt reached release creation and associate its creation response or an independent audit record with the **numeric release ID**. An attempt that stopped at the initial draft check did not create that draft.
2. Pause publication and coordinate with anyone who can edit releases. Keep that pause through removal. Look up the draft by its numeric ID. Require that it is still an unpublished draft of the expected tag and channel, with exactly one identifying line for each of `versionCode: N` and `commit: <SHA>` matching the failed run. Inspect the creator and assets for conflicting evidence. If the association, current state or exclusive access is uncertain, preserve the draft and investigate.
3. Immediately before removal, repeat the read by ID and confirm all the same fields. Delete only that reviewed release ID, leaving the Git tag in place, then rerun the failed jobs. These are separate manual operations. A queued retry or a maintainer publishing the draft must be ruled out before deletion.

Read the run and release with:

```sh
gh run view "$run_id" --repo github.com/knightdave/wpisnik --json event,headBranch,headSha,number,status,conclusion,url
gh run view "$run_id" --repo github.com/knightdave/wpisnik --log
gh api --hostname github.com "repos/knightdave/wpisnik/releases/$release_id" --jq '{id,tag_name,draft,prerelease,published_at,author:.author.login,body,assets:[.assets[].name]}'
```

After the ownership and state checks above, the removal command for that ID is `gh api --hostname github.com --method DELETE "repos/knightdave/wpisnik/releases/$release_id"`.

Preserve a published incomplete release and its tag. For a pre-release use the next push. For a normal release, publish the next patch tag with a higher versionCode. If code or version edits are required, repeat the full candidate checks on the replacement commit. After a corrected normal release is available, mark the faulty release as a pre-release if needed and verify the latest endpoint again.

## The Obtainium badge

Until the first normal release, the badge imports with `includePrereleases=true` and `verifyLatestTag=false`. When preparing it, change those values to `false` and `true`, update the expected configuration in `scripts/readme-test.sh` and the installation sentence in the README. Verify the import on a physical device and record the result.
