# Local development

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
