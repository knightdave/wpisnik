# Wpisnik emulator device gate

Configure the SSH alias `wpisnik-emulator` for a Linux machine with KVM, Nix flakes and Python 3 with pidfd support. From a checkout with Git, SSH, rsync and `flock`, run:

```sh
tools/emulator/run-device-gate.sh --image newest --scenario write-send --commit "$sha"
```

`--image min` uses the catalog's `minSdk` (Android 13, API 33) and `--image newest` its `gateImageNewest`. `--commit` takes the full 40-character commit ID and builds that commit with its own scripts, whatever the checkout holds. Without it the checkout must be clean, including untracked files, and the gate builds `HEAD`. Use only a commit whose scripts you trust to run on the emulator host.

| `--scenario` | What it proves on the device |
| --- | --- |
| none, or `gate` | Keys, Git over SSH and HTTPS and stored data, in the debug and minified `devicetest` builds. The app itself is only built. |
| `setup-read` | The minified app adds a site, shows folders, Home and search, also offline after a restart. |
| `write-send` | `setup-read` without its offline part, then the first frame, a post sent online and one sent after the network returns. |
| `share-photos` | Photos shared from another app: rotated JPEG, HEIC, AVIF, a 50 megapixel PNG and an animated GIF. |
| `edit-posts` | Editing and deleting an existing post, with a conflict and a photo another post still uses. |
| `site-access` | An imported key, the local network permission and the full download question. |
| `scheduled-writing` | The software keyboard, formatting marks and scheduled posts. Allow at least 20 minutes. |
| `linked-publishing` | Git LFS photos and a connected folder, with a refused site update that Retry finishes. |

## What a run does

1. It takes one lock on the build host and one on the emulator host, prints `RUN <run-id>` and sends the selected commit to `~/tmp/wpisnik-gate/runs/<run-id>/`. The remote tree must match the commit before any of its scripts run.
2. It builds the APKs in the commit's `.#emulator` Nix shell. An app scenario signs the minified app with a throwaway key.
3. It starts its own SSH and HTTPS Git servers on two free loopback ports in 18700-18739, its own adb server on port 5037 and a fresh headless emulator. It checks that every command reaches this emulator.
4. It installs and measures the APKs, compiles the app to `speed` and runs the scenario. The driver reads the server's repositories itself after each step.
5. It stops what it started, deletes the emulator, checks processes and ports, and imports redacted evidence. The run directory and lock go only after those checks pass.

No sudo, system services or power operations are involved. The account and its temporary directory must be closed to other users.

## Result and evidence

| Exit | Meaning |
| --- | --- |
| `0` | `PASS`, with verified evidence and cleanup |
| `1` | `CHECK_FAILED`: a device check or log assertion failed, with verified cleanup |
| `2` | `HARNESS_ERROR` or refusal, such as invalid source, lock already held, build, boot or adb failure |
| `3` | Cleanup could not be verified; inspect the retained state and lock |

A clean run ends with `absent` for the processes, the emulator and the run directory, `PORTS=closed` and `LOCK=released`. `HARNESS_ERROR source-tree` means the copied tree did not match the commit, for example because the commit's own `export-ignore` or `.gitignore` leaves out tracked files.

`EVIDENCE <dir>` names the imported bundle under `$WPISNIK_EVIDENCE/<run-id>/` (default: `build/device-gate/<run-id>/`): checksums, `provenance.txt` with the source, device and APK hashes, a summary, server logs and the logs of every step. A failed run can have only `provenance.txt` and its checksum, and `gradle.log` if the build failed.

Require exit 0, then check the bundle of an app scenario with the same image, commit and scenario:

```bash
source tools/emulator/run-device-gate.sh
scenario_ok "$evidence" newest "$sha" write-send
```

It prints `BUNDLE OK <run-id>`. For `write-send`, also look at the six `<image>-scenario-frame-<n>.png` pictures: paper background, the app's own icon and no dark frame. For `scheduled-writing`, print the measured delay with `python3 -IB tools/emulator/check-delivery.py "$evidence/newest-scenario"`.

## What the scenarios do not cover

- Sign-in through the release app against the HTTPS server. Its temporary certificate is trusted only by test components.
- Pressing Send while local network access is denied, the system camera and picker, and hardware focus on the formatting buttons. Composition and accepting keyboard suggestions are unverified.
- Git LFS discovery over SSH, separate sign-in for a photo server and nested folder refusals. These have JVM tests.
- A public forge.

## Self-tests

`bash tools/emulator/run-device-gate-selftest.sh` tests the scripts offline with a synthetic checkout, remote and device. It needs Linux user and network namespaces, or Docker with `--docker`. The groups are in `tests/`, the fake tools in `tests/fixtures/`.

## Cleaning up by hand

A lock left by a dead run is never stolen. On the emulator host, read `~/tmp/wpisnik-gate/.state/lock.d/owner` and match it against `runs/<run-id>/.wpisnik-run`. Check for processes before doing anything to the directory or lock:

```sh
ssh wpisnik-emulator "pgrep -u \$(id -u) -af -- '[-]avd wpisnik-gate-|run-device-gate[.]sh --(launch|remote)|gate-process[.]py run|adb (-P 503[7]|-L acceptfd:[0-9]+) nodaemon'"
```

Use the retained source of that run for `tools/emulator/git-servers.sh stop "$S"`, with `S` set to the absolute `~/tmp/wpisnik-gate/runs/<run-id>/servers` path. In the run's `.#emulator` shell, with `ANDROID_AVD_HOME` set to `runs/<run-id>/avd`, delete the emulator with `avdmanager delete avd -n wpisnik-gate-<run-id>` if needed. Verify that the server processes and both ports are gone. Never stop another user's adb server or emulator, and do not trust recorded PID numbers without their start times.

Keep needed evidence first. Remove a `STALE-RUN` or kept directory only after checking that no process of that run is alive. Then, if the lock still belongs to the dead run, remove its `owner` file and the empty `~/tmp/wpisnik-gate/.state/lock.d` directory.

## Physical device check

Run this check on a Pixel before the first normal release. Enable Developer options and USB debugging, connect the phone to a Linux machine with the checkout and Nix, and approve its ADB prompt. For Wireless debugging, use `adb pair` and `adb connect` in the Nix dev shell. Disconnect other devices, stop any emulators and run from a clean checkout:

```sh
nix develop --command bash tools/emulator/pixel-gate.sh
```

It needs exactly one device without `pl.rycerz.wpisnik.devicetest` for any user or profile. It runs the key and Git checks twice on the debug and minified test builds, against temporary servers on the computer, and removes only the package and port mappings it added. For diagnosis, add `--only debug` or `--only release`. That gives `PIXEL GATE PARTIAL`, which does not count.

If you see `PIXEL GATE FAILED cleanup`, reconnect the phone and check which tokens failed. In the Nix dev shell, set `serial` to the printed `PIXEL` value and `port` to the affected port from `PORTS`. Confirm that this run left the package or the mapping before removing it:

```sh
adb -s "$serial" uninstall pl.rycerz.wpisnik.devicetest
adb -s "$serial" reverse --remove "tcp:$port"
```

For `SERVERS=present`, run `tools/emulator/git-servers.sh stop "$fixture"` with the printed `FIXTURE` path. Keep a directory marked `RETAINED` private: it can hold test credentials. Its `build.log`, `prepare.log` or `servers-start.log` says why a run could not start. Otherwise keep the result line, the printed summary and the folder named by `EVIDENCE`.
