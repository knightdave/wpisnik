# Local development

## Verify a change

In `nix develop`, run the same secret-free checks as CI:

```sh
bt=$(scripts/sdk-versions.sh | awk -F= '$1 == "build_tools" {print $2}')
bash scripts/check.sh "$ANDROID_HOME/build-tools/$bt"
```

CI runs the Gradle checks in eight shards:

- `core-read` runs the core publisher read suite.
- `core-rest` runs the remaining core tests.
- `app-outbox` runs the app's outbox tests.
- `app-screens-home` runs the app's Home screen tests (`pl.rycerz.wpisnik.ui.home`)
  and verifies their screenshots.
- `app-screens` runs the app's other screen tests (the rest of `pl.rycerz.wpisnik.ui`)
  and verifies their screenshots.
- `app-lint` runs lint and the search of the main source for logging calls.
- `app-apk` assembles the APKs and runs the checks that read them.
- `android` runs the device test module's unit tests, the remaining app tests
  and the script self-tests.

Keep every app test that captures a screenshot in `pl.rycerz.wpisnik.ui` or a
subpackage, so hosted CI verifies its baseline. The five device self-test shards, `phases`, `driver`,
`interruptions`, `revisions-pixel` and `scenario`, each get a fresh loopback-only Docker container.
In a pull request they skip the tests when `tools/emulator`, `gradle`, `devicetest/src` and the workflow are unchanged.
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
