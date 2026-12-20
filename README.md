# Wpisnik

Wpisnik is an Android app for reading, searching and publishing posts on a static site. It connects to the site's Git repository over SSH.

Write a new post in Markdown and choose where it goes. Wpisnik saves unfinished posts on your phone. After you tap **Send**, you have five seconds to undo. If you're offline, the post waits on your phone until it can be sent.

Use **Aa** to format Markdown. The marks stay visible so you can edit them directly.

For a new public post, tap the clock to pick a time, then tap **Send later**. Delivery can be late if the phone is offline or Android delays background work. On Home, you can keep a post scheduled or remove its time to edit it.

## Requirements

Android 13 or newer.

## Install

[![Get it on Obtainium](docs/badge_obtainium.png)](https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22pl.rycerz.wpisnik%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fknightdave%2Fwpisnik%22%2C%22author%22%3A%22knightdave%22%2C%22name%22%3A%22Wpisnik%22%2C%22preferredApkIndex%22%3A0%2C%22additionalSettings%22%3A%22%7B%5C%22includePrereleases%5C%22%3Atrue%2C%5C%22verifyLatestTag%5C%22%3Afalse%7D%22%7D)

The badge opens Obtainium's redirect page, which keeps its own visitor statistics. To add Wpisnik directly, open the first address on your phone or paste the second into Obtainium's **Add app** screen. For a manual import, use the pre-release settings below.

```text
obtainium://add/https://github.com/knightdave/wpisnik
https://github.com/knightdave/wpisnik
```

Each push to `main` is eligible for a pre-release named `X.Y.Z-pre.N` with tag `pre-N`. A newer push can supersede an earlier one. Normal releases use signed `vX.Y.Z` tags.

Until the first `vX.Y.Z` release exists there are only pre-releases, so the badge adds the app with "Include prereleases" on and "Verify the latest tag" off. From the first normal release on it will add normal releases only, with the latest tag verified.

To switch an existing subscription, edit Wpisnik's settings in Obtainium. For normal releases only, turn **Include prereleases** off and **Verify the latest tag** on. To include pre-releases, turn **Include prereleases** on and **Verify the latest tag** off. If the installed pre-release has a higher versionCode than the latest normal release, Android will keep it installed until a normal release with a higher code is available.

## Verify a release

Use Android SDK Build Tools to check the downloaded APK. For version 0.1.0, for example, run:

```sh
apksigner verify --verbose --print-certs wpisnik-0.1.0.apk
```

Verification must succeed with one signer. Its certificate SHA-256 digest must match:

```text
c0dd3b5be2c7da84933232698d46e3097cbc2d4923899913a518f0ec85b85045
```

For a normal release, also verify the Git tag using a trusted copy of the allowed signers file. From a trusted Wpisnik checkout containing the tag, run:

```sh
git -c gpg.ssh.allowedSignersFile=release/allowed-signers tag -v v0.1.0
```

The expected SSH signing-key fingerprint is `SHA256:PtPAxwgKEbi47CtvfmAp8yRCRrzf+3lyQBtfrIWH7NM`. The APK certificate identifies the Android update signer. The SSH signature authenticates the Git tag.

## How releases are made

The candidate checks, signing procedure and recovery steps are in the [release guide](RELEASING.md).

## Build

From the repository root:

```sh
nix develop -c ./gradlew assembleDebug
nix develop -c ./gradlew :core:test :app:testDebugUnitTest :app:lintDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`. For the complete set of CI checks, see [Contributing](CONTRIBUTING.md).

## License

Wpisnik uses the GNU Affero General Public License, version 3. Third-party notices ship in the APK. The Obtainium badge is distributed under GPL-3.0. [License](LICENSE) · [Third-party notices](licenses/NOTICES.md)
