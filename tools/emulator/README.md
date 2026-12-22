# Wpisnik emulator device gate

Configure the SSH alias `wpisnik-emulator` for a Linux machine with KVM, Nix flakes and Python 3 with pidfd support. From a checkout with Git, SSH, rsync and `flock`, run:

```sh
tools/emulator/run-device-gate.sh --image min
tools/emulator/run-device-gate.sh --image newest
tools/emulator/run-device-gate.sh --image newest --commit "$sha"
```

`min` uses the catalog's `minSdk` (Android 13, API 33); `newest` uses `gateImageNewest`. Without `--commit`, the
checkout must be clean, including untracked files, and the gate builds `HEAD`. With `--commit`, specify the full
40-character lowercase commit ID, not a branch, tag or abbreviated ID. The gate builds that commit's tree using
that commit's own scripts, regardless of the current `HEAD` or any modified or untracked files. Git replacement
refs do not affect either mode. The gate never edits the checkout to select a source.

The driver coordinates the host, fixture services and emulator. The Android checks shared with the Pixel driver live in `lib/device.sh`; evidence export, import and bundle verification live in `lib/evidence.sh`.

## What a run does

1. Takes the build-host lock at `~/.local/state/wpisnik-gate/lock` and prints `RUN <run-id>` once the source is
   accepted. Takes the lock on the emulator host at `~/tmp/wpisnik-gate/.state/lock.d`, which holds the run ID in `owner`.
   Other run IDs are never taken over. Reports `STALE-RUN <id>` for other run directories and leaves them alone.
2. Streams a `git archive` of the selected commit to the new `runs/<run-id>/src/`. Nothing uncommitted is sent.
   On the emulator host, initializes an isolated Git index and compares `git write-tree` with the selected commit's tree
   before any script from `src/` runs. `HARNESS_ERROR source-tree` means those trees did not match or could not be
   checked. For example, fix a commit whose own `export-ignore` or `.gitignore` rules leave out tracked files;
   don't force-add them to bypass the gate's check.
3. Enters the verified source's `.#emulator` Nix shell. Gradle builds the debug and minified release `devicetest`
   APKs, the debug `gateprobe` APK and the unsigned release `app` APK. The gate copies those exact outputs and
   the `devicetest` release mapping. It refuses to share adb or emulator ports, records the listeners, and starts
   its own SSH and HTTPS Git fixtures on two free ports in 18700-18739. Fixtures only listen on loopback; the
   emulator reaches them through `10.0.2.2`.
4. Starts a foreground adb server on an exclusive loopback listener at 5037 and a fresh, headless
   `wpisnik-gate-<run-id>` AVD. Before changing the device, it verifies the AVD name, the emulator's console
   and adb sockets, and the sole `emulator-5554` transport. It reads `ro.boot.qemu.avd_name` through that
   transport and requires the guest to report this run's AVD name before the first write. Clients use the
   verified transport ID and hold the original listener open through each command. Loss of the server or transport fails
   the run; clients do not start a replacement. It quiets adbd before the first install. The run measures
   the APK bytes that were installed. A separate, unprivileged probe confirms that
   the check activity rejects unauthorized starts. Each build runs key generation and the Git checks twice,
   with a fresh key and a reset repository for the second run. The ordinary debug APK runs both times with
   debugging enabled. The gate requests full ahead-of-time compilation of the minified release APK between
   runs and verifies the installed APK's `speed` status before and after the second run. The log scanner attributes START,
   CHECK and DONE records, crashes and linkage and non-SDK diagnostics to the intended phase. No global logcat
   clear or shared device is used.
5. On exit, including a handled interrupt, stops the emulator, adb and fixture processes it owns, deletes its
   AVD and checks listeners. The remote launcher sends a heartbeat every five seconds and requests cancellation
   if the controlling connection goes away. Linux subreapers contain the Nix client, build, fixture starter,
   scenario and other workers even when a child changes process group. Fixture services remain available until
   their normal stop. Signals use pidfds with verified identities. The stage also bounds its own waits, including
   during teardown. When a supervisor cannot prove its scope was reaped, it can remain alive to supervise its
   workers, but the gate withholds full export and keeps the run and its lock.
   Once the writers are gone it stages only the evidence files, redacts the known fixture
   secret values and creates a checksum manifest. The build host verifies the copy and independently checks the
   processes, AVD and listeners. It removes only the directory with this run's marker, and releases only this
   run's lock, after the evidence and cleanup checks pass. If a copy is lost, the build host imports a short
   failure manifest and keeps the remote directory rather than deleting the only complete evidence.

Run state, Android and Gradle homes, logs and throwaway fixture credentials stay under the corresponding
`~/tmp/wpisnik-gate/runs/<run-id>/` on the emulator host; Nix uses its own store and cache. No sudo, system services
or power operations are part of the gate. Use only a commit whose scripts you trust to execute on the emulator host.

The remote account, temporary directory and gate directory must have an ownership and permission
chain that prevents other accounts from replacing a run path. The launcher creates private Nix,
Git and XDG settings inside the run before evaluating the flake. Gradle and the JVM use the same
run-specific home.

An interrupt during remote work requests cancellation, even while Nix is evaluating or realizing the shell.
If the stage has not taken ownership, the launcher closes stage admission and stops only the run's Nix client
and its descendants, never the shared Nix daemon. A verified early stop imports a minimal interrupted bundle.
After admission the stage handles cancellation. The launcher allows up to ten minutes for its cleanup.
If the stage cannot finish, the host keeps the lock and run directory and withholds the full evidence bundle. Once final teardown starts, the stage has frozen
its result and finishes exporting that result. The host reports the verified outcome even if cancellation
arrives during teardown.

## Result and evidence

| Exit | Meaning |
| --- | --- |
| `0` | `PASS`, with verified evidence and cleanup |
| `1` | `CHECK_FAILED`: a device check or log assertion failed, with verified cleanup |
| `2` | `HARNESS_ERROR` or refusal, such as invalid source, lock already held, build, boot or adb failure |
| `3` | Cleanup could not be verified; inspect the retained state and lock |

An accepted run ends with `EMULATOR=`, `ADB=`, `SERVERS=`, `AVD=`, `PORTS=` and `RUNDIR=`, followed by `LOCK=`.
A clean run reports `absent` for the processes, AVD and run directory, `PORTS=closed` and `LOCK=released`.
`PORTS=closed` permits unrelated listeners that were already present, but not a listener on either fixture port.

`EVIDENCE <dir>` identifies the imported bundle under `$WPISNIK_EVIDENCE/<run-id>/` (default:
`<checkout>/build/device-gate/<run-id>/`). It contains `SHA256SUMS`, `provenance.txt` (source, tree, device,
artifact and installed hashes, outcome and cleanup facts), and, when available, `summary.txt`, `status.txt`,
`sshd.log`, `http.log`, `release-mapping.txt`, phase logs for each build and both release dexopt reports.
The bundle also includes `servers-stop.txt` and `servers-stop.err` when the fixture was stopped.
A final `STOPPED fixture` line means the fixture processes and listeners were checked with limited
visibility into unrelated processes. The accompanying diagnostic records that scope. A failed run can have only
`provenance.txt` and its checksum. Private fixture state, raw files outside the allowlist and APKs are not copied
back as evidence. Run the offline script tests with `bash tools/emulator/run-device-gate-selftest.sh` inside the
project's dev shell. They require Linux user and network namespaces for isolated loopback sockets and use a
synthetic checkout, remote and device. The selftest loads its groups from `tests/` in order. The fake adb, Git server driver and worker process live in `tests/fixtures/` and are copied into the temporary test environment.

## Cleaning up by hand

A lock left by a dead run is never stolen. On the emulator host, read `~/tmp/wpisnik-gate/.state/lock.d/owner` and match it
against `runs/<run-id>/.wpisnik-run`. Check for processes before doing anything to the directory or lock:

```sh
ssh wpisnik-emulator "pgrep -u \$(id -u) -af -- '[-]avd wpisnik-gate-|run-device-gate[.]sh --(launch|remote|in-shell)|gate-process[.]py run|adb (-P 503[7]|-L acceptfd:[0-9]+) nodaemon'"
```

For a kept fixture, use the retained source in that run to run `tools/emulator/git-servers.sh stop "$S"`, with `S`
set to the absolute `~/tmp/wpisnik-gate/runs/<run-id>/servers` path. Use the run's `.#emulator` shell and private
`ANDROID_AVD_HOME` (`runs/<run-id>/avd`) for `avdmanager delete avd -n wpisnik-gate-<run-id>` if needed. Verify the
fixture process trees and both fixture listeners are gone, and inspect any remaining processes or ports rather
than terminating another user's adb server or AVD. The private `home/.launch/` and `out/.scopes/` records
identify the original supervisors and their leaders by PID and start time; do not treat recorded PID numbers
as current identities.
Preserve needed evidence before removing the directory.
Remove a `STALE-RUN` or kept directory by hand only after checking no process of that run is alive. Only when
there is no live run and you have verified that the lock still belongs to the dead run, remove its `owner` file
and then the empty `~/tmp/wpisnik-gate/.state/lock.d` directory. Do not remove the lock of a live run.

## Physical device check

Milestone 1 can start after the emulator gate passes. Run this check on your Pixel before the first release.
Enable Developer options and USB debugging, connect
the phone to the Linux machine with the checkout and Nix, and approve its ADB prompt. For Wireless
debugging, use `adb pair` and `adb connect` in the Nix dev shell with the addresses and ports shown on the
phone. Disconnect other devices and stop any emulators, then run this from a clean checkout.

```sh
nix develop --command bash tools/emulator/pixel-gate.sh
```

The script verifies that exactly one physical device is connected, that `pl.rycerz.wpisnik.devicetest` is
absent for all Android users and profiles, and that both required reverse ports are available. It locks the
serial on this machine. Use one machine for the run and leave its two reverse mappings in place until the
script finishes.

Each invocation builds both APKs. Each selected build runs two key and Git check cycles against temporary
Git repositories on the computer. Debug runs both cycles normally. The minified release APK must show
`speed` compilation before and after the second cycle. For diagnosis, append `--only debug` or
`--only release` to the command. The script labels that result `PIXEL GATE PARTIAL`.

Cleanup removes the test package only after this run verified its absence and attempted its install. It
removes the two reverse mappings it created after checking their destinations. The script reads logs
scoped to the test and its APK's compilation entry. The phone's global log stays intact.

If you see `PIXEL GATE FAILED cleanup`, reconnect the phone and check which tokens failed. In the Nix
dev shell, set `serial` to the printed `PIXEL` value and `port` to the affected port from `PORTS`. For
`PACKAGE=present`, confirm that this run left the test package. For `REVERSES=left`, inspect
`adb -s "$serial" reverse --list` and confirm the mapping is this run's. Use the matching command only
after confirming ownership.

```sh
adb -s "$serial" uninstall pl.rycerz.wpisnik.devicetest
adb -s "$serial" reverse --remove "tcp:$port"
```

For `SERVERS=present`, use the printed `FIXTURE` path as `fixture` and run
`tools/emulator/git-servers.sh stop "$fixture"` on the computer in the dev shell. Keep the directory
marked `RETAINED` private because it can contain fixture credentials.

If admission fails, send the result line and the printed reason. A build or APK validation failure keeps
private diagnostics in the directory marked `RETAINED`. Inspect `build.log` or `prepare.log` there.
If the Git fixture refuses to start, its reason is in `servers-start.log`. Share the small `EVIDENCE`
receipt when one is printed and keep those diagnostic logs private.

For a completed run, send back the result line, printed summary and folder named by `EVIDENCE`. Its default location is
`build/device-gate/pixel-<run-id>/` under the checkout. Set `WPISNIK_EVIDENCE` to change the parent
directory. The bundle contains redacted logs, device metadata and the ADB serial, which can be a network
address for Wireless debugging. A full `PIXEL GATE PASSED` is the result to record for release.

## Setup and reading scenario

Run from the build host with the full candidate commit ID in `sha`:

```bash
tools/emulator/run-device-gate.sh --image newest --scenario setup-read --commit "$sha"
```

The driver builds the minified release app, the debug device test app and its
instrumentation APK from the selected commit. It signs the release app with a
throwaway key in the emulator host's run directory. The emulator dev shell needs
`keytool` and `$ANDROID_HOME/build-tools/37.0.0/apksigner`. The driver installs
and measures all three APKs on the fresh emulator, then speed-compiles the app.

The instrumentation adds a site and generates an SSH key. The driver authorizes
that key on the fixture server before the instrumentation checks folders,
previews, Home, search, and Home after restart.
`adb reverse` lets the guest use loopback for the temporary SSH and HTTP servers
without Android's local-network permission. The driver removes both mappings
and checks that they are gone before testing cached Home and search offline.
The driver then checks speed compilation again and tears down the run.

Set `WPISNIK_EVIDENCE` to choose where to import the bundle. The default is
`build/device-gate`. The printed `EVIDENCE` path contains the manifest, summary,
provenance with the APK hashes and sizes, server logs, and per-phase filtered,
full, and instrumentation logs. It also contains the two dexopt snapshots.

Require the driver to exit 0 and verify the imported run directory. Use the same
image and commit as the driver:

```bash
WPISNIK_GATE_LIB=1 source tools/emulator/run-device-gate.sh
bundle_ok "$evidence" newest "$sha" \
    "scenario-install scenario-compile scenario-key scenario-read scenario-offline" "app devicetest instr"
```

Repeat with `min` for the release candidate checks in RELEASING.md.

## Importing a key and restoring access

Run `tools/emulator/run-device-gate.sh --image newest --scenario site-access --commit "$sha"`
on the build host. Use `--image min` for the older Android control.

Require exit status 0. Set `evidence` to the directory printed by the driver.
Check all six stages with the same image and commit as the run.

```bash
WPISNIK_GATE_LIB=1 source tools/emulator/run-device-gate.sh
bundle_ok "$evidence" newest "$sha" \
    "scenario-install scenario-compile scenario-identity scenario-enrol scenario-repair scenario-send" \
    "app devicetest instr"
```

The test app creates a disposable SSH key. Only its public part goes to the server.
The instrumented test imports the private key through the system file picker, checks
the fingerprint and removes the temporary document. This scenario uses the emulator
gateway to the local SSH server. On Android 17 it denies the system permission once,
then grants it on the next attempt. This run does not cover pressing Send while
local network access is denied.

After setup the server adds a post and stops supporting filtered downloads.
The test restarts the app, declines the full download, then accepts it and checks
for a positive byte count and the new post. A fresh launch must publish one post with the saved
credentials. The driver checks the parent, file path, mode and contents. The evidence
includes the server revisions and elapsed seconds since installation. The limit is
ten minutes after installation and one minute per device command.

The HTTPS transport checks use a separate test process. The driver checks the
release APK for both fixture certificates, the test trust override and a custom
network security configuration. It checks the test APK for the expected override
and scans the APKs and reports for fixture credentials. This cannot verify sign-in
through the release app against the temporary HTTPS server.

## Write and send scenario

Run from the build host with the full candidate commit ID in `sha`:

```bash
tools/emulator/run-device-gate.sh --image newest --scenario write-send --commit "$sha"
```

The scenario builds, signs, installs and speed-compiles the same three APKs as
the setup and reading scenario. It then captures the first frame: day mode, a
cold start of the app and six screen captures in one device shell call. The
driver reads each capture back, writes it into the evidence as
`<image>-scenario-frame-<n>.png` and removes it from the emulator. The start's
own output and the statuses of the start and the captures are kept as
`<image>-scenario-launch.txt`. Judge the six
pictures by eye for the brief's first frame: paper background, the app's own
icon, no dark frame. A capture that cannot be taken, read back or decoded ends
the run with `frame HARNESS_ERROR`.

The instrumentation then adds the site as in the setup and reading scenario,
and the reverse port mappings stay for the rest of the run. It writes and sends
one post online and one offline, then lets the second one go out after the
network returns. The driver reads the fixture's `site.git` itself before and
after each of these phases. It checks every commit, its parent, subject, path,
file mode, header lines and exact body. Offline means that the emulator reports
no active default network. Airplane mode is switched off again on every way out
of the scenario. The driver finally removes the reverse mappings and checks
speed compilation again.

The summary lists `install`, `compile`, `frame`, `key`, `read`, `send`,
`queued` and `delivered`. A later harness error outranks an earlier check
failure in the run's outcome. Verify the imported run directory with the same
image and commit:

```bash
WPISNIK_GATE_LIB=1 source tools/emulator/run-device-gate.sh
bundle_ok "$evidence" newest "$sha" \
    "scenario-install scenario-compile scenario-frame scenario-key scenario-read scenario-send scenario-queued scenario-delivered" \
    "app devicetest instr"
```

The bundle needs the six frame files, each nonempty and starting with the PNG
signature, besides the logs of every phase. Repeat with `min`.

## Sharing photos

Run the photo scenario on each image using a clean commit. It uses the setup
and reading checks and sends the first text post before taking the device
offline. The sender is the debug test app. It grants the installed release
app temporary read access to a rotated JPEG with synthetic location data,
a HEIC, an AVIF and a 50 megapixel interlaced PNG.

The test opens a single photo in a new draft and then shares the group with
that draft still open. It deletes the original files, adds a description and
queues the group. The first draft must remain unfinished and the second must
remain queued after an offline restart. The server tip must stay unchanged.
After reconnection the test checks the Sent row and opens the retained draft.
A final share fills a new draft with ten copies of an animated GIF. The test
removes a photo, taps Undo, places the image in the text with its description
and checks that it still counts toward the limit. This draft stays on the phone.

The server must receive exactly one new commit with the expected Markdown and
four regular WebP files. The check verifies frame dimensions in order and
rejects extra metadata chunks. The evidence includes the dimensions and SHA-256
of each WebP. This scenario uses the Android share interface. It does not drive
the system camera or picker.

```bash
tools/emulator/run-device-gate.sh --image newest --scenario share-photos --commit "$sha"
WPISNIK_GATE_LIB=1 source tools/emulator/run-device-gate.sh
bundle_ok "$evidence" newest "$sha" \
    "scenario-install scenario-compile scenario-key scenario-read scenario-send scenario-photos scenario-restart scenario-published" \
    "app devicetest instr"
```

## Editing an existing post

Use a fresh disposable test site for each image. The scenario prepares two
photos on Post 12. Post 11 uses one of them too. After the first text post,
the test opens Post 12 offline, checks its fields and photos, then closes it
without leaving a draft. It changes the title, restarts offline and queues
the saved edit.

The fixture changes the title and description before the network returns. The test
checks all three choices and stops the app with the conflict unresolved.
The site must still have the competing version. The fixture then adds an
unrelated file. After an explicit overwrite,
the test checks the Sent row and confirms deletion by title.

The branch must advance once for the edit and once for the deletion. The
first commit must use the chosen title and restore the original description. The second must remove the post
and its unused photo while keeping the shared photo and the other posts.
The evidence includes the parent and resulting commit for each server check,
plus the paths, modes and file identities of every change.

```bash
tools/emulator/run-device-gate.sh --image newest --scenario edit-posts --commit "$sha"
WPISNIK_GATE_LIB=1 source tools/emulator/run-device-gate.sh
bundle_ok "$evidence" newest "$sha" \
    "scenario-install scenario-compile scenario-key scenario-read scenario-send scenario-edit scenario-reopen scenario-conflict scenario-overwrite scenario-delete" \
    "app devicetest instr"
```

Repeat with `min`.

## Publishing tracked photos and updating a linked folder

The `linked-publishing` scenario uses the same minified app and disposable
SSH site as the writing tests. It adds a Git LFS rule, a writing folder on
a separate branch and a second repository link for an unrelated theme.

The writer approves the loopback photo server. The first request must
fail because the app does not trust the temporary certificate. For the
missing-service and upload phases only, a separate test component runs in
the app process with the fixture's single trust anchor. The runner signs
the probe and the app with one temporary key for this scenario. Hostname checks
stay active. The app APK and the system trust store receive no test CA.
The runner stops the app between phases.

The server returns 404 for the first batch. The writer reopens the saved
post with its photo after the service returns. Before accepting a commit,
a Git hook measures the uploaded object. Its digest must match the rotated
tile from the photo test and the exact pointer in Git. The post must
reference that photo.

The writer then connects the writing folder and sends a text post. The
folder accepts the post and the site refuses the link update. After a
restart, Retry must finish the site update without sending the folder
commit again. The server checks both branches, each changed file, the
previous and new link and the untouched theme. The bundle records the
upload and receive order, including the refused write.

```bash
tools/emulator/run-device-gate.sh --image newest --scenario linked-publishing --commit "$sha"
WPISNIK_GATE_LIB=1 source tools/emulator/run-device-gate.sh
bundle_ok "$evidence" newest "$sha" \
    "scenario-install scenario-compile scenario-key scenario-read scenario-send scenario-untrusted scenario-missing scenario-uploaded scenario-paused scenario-finished" \
    "app devicetest instr probe"
```

Repeat with `min`. The service URL comes from the test site's
`.lfsconfig`. SSH discovery, per-server credentials and nested folder
refusals have separate JVM coverage. These steps use loopback and do
not exercise a public forge or the local-network prompt.

## Scheduled posts and the software keyboard

The `scheduled-writing` scenario uses the disposable site and an English
keyboard. It taps software keys to type, correct and delete text. It uses
Android accessibility actions to select text and visit every source offset.
It checks the visible Markdown marks through a correction, edits a link
address, sends directional key events across a closing mark and measures
the visible field and formatting controls above the keyboard and its
suggestions in landscape. The arrow test moves the cursor within the field.
It does not check hardware focus traversal to the formatting buttons.
Composition and accepting suggestions are unverified. These checks cover
visible punctuation only.

The writer cancels one scheduled post with Undo. On a second post the writer
keeps the scheduled time once, then confirms Edit to cancel delivery.
Both drafts must remain editable past their old times, with the site unchanged.
Two more posts are scheduled offline in reverse order of publication time.
After a restart, an immediate send must arrive first. When both scheduled
posts are due, the server must receive them in queue order. Its own receipt
times are checked separately from the commit dates and post bytes.

For the last post, the runner backgrounds the app and ends its cached
process without force-stopping it. It watches the server, both clocks and
the app process until delivery, with no relaunch or network change. Allow
at least 20 minutes for the deadlines alone. Android can batch background
jobs. The runner watches for up to 15 minutes past the chosen time.
The last command below prints the measured delay. The evidence check
rejects an early arrival, a wake without a fresh process or an
observation outside that window. The runner records the registered job
and system timer once, after the process exits and before the post is due.
Reading the scheduler again can affect how it handles an elapsed delay.

```bash
tools/emulator/run-device-gate.sh --image newest --scenario scheduled-writing --commit "$sha"
WPISNIK_GATE_LIB=1 source tools/emulator/run-device-gate.sh
bundle_ok "$evidence" newest "$sha" \
    "scenario-install scenario-compile scenario-key scenario-read scenario-send scenario-keyboard scenario-withdraw scenario-schedule scenario-resume scenario-immediate scenario-together scenario-natural scenario-arrived" \
    "app devicetest instr"
python3 -IB tools/emulator/check-delivery.py "$evidence/newest-scenario"
```

Repeat with `min`.
