# Local development

## Verify a change

In `nix develop`, run the same secret-free checks as CI:

```sh
bt=$(scripts/sdk-versions.sh | awk -F= '$1 == "build_tools" {print $2}')
bash scripts/check.sh "$ANDROID_HOME/build-tools/$bt"
```

CI splits the core tests into the publisher read suite and its complement. The
`app-outbox` shard runs the app's outbox tests. The `app-screens` shard runs
the app's screen tests and verifies their screenshots. Keep every app test that
captures a screenshot in `pl.rycerz.wpisnik.ui` or a subpackage, so hosted CI
verifies its baseline. The `app-apk` shard assembles the APKs and runs the
checks that read them. The `android` shard runs
the remaining Gradle tasks and script self-tests. The five device self-test shards, `phases`, `driver`,
`interruptions`, `revisions-pixel` and `scenario`, each get a fresh loopback-only Docker container.
Locally the default runs all groups in a private network
namespace; set `WPISNIK_TEST_NETWORK=docker` to use the container instead.

## Check staged changes for secrets

Run `nix develop` to put the pinned Gitleaks on `PATH`. The pre-commit
hook scans additions in the Git index. If it reports a finding, remove
the secret and stage the correction before retrying.

Check for an existing hook setup in your clone.

```sh
git config --show-origin --get core.hooksPath
ls -la "$(git rev-parse --git-path hooks)"
```

If you have a configured hooks path or active hooks, keep that setup.
Have its pre-commit hook also run `.githooks/pre-commit` from the
repository root and propagate any failure.

For a clone with the default hooks path and only Git's sample hooks,
enable the tracked hook once with this command.

```sh
git config --local core.hooksPath .githooks
```
