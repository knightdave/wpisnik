# Wpisnik

Wpisnik is an Android app for reading, searching and publishing posts on a static site. It connects to the site's Git repository over SSH or HTTPS.

Browse **Home** by date or tap the site name to filter by folder. **Search** looks across all listed folders. Tap a post to edit it, or use its menu for other actions. **On phone** shows unfinished posts and queued changes, with failed sends first.

Post cards use the cover or an early photo from the post. On an unmetered connection, Wpisnik can fetch a missing picture from the connected Git repository for a visible card. It keeps a small preview for offline use and never follows external image links. Home shows the headline initial while a photo loads or when none is available. At larger text sizes, cards without photos leave more space for the headline instead.

Write a new post in Markdown and choose where it goes. Wpisnik saves unfinished posts on your phone. After you tap **Send**, you have five seconds to undo. If you're offline, the post waits on your phone until it can be sent.

A new post follows the recent posts in its folder. If any of the 20 newest has a time in its date, the new one gets the time too. Otherwise it gets only the day.

Use **Aa** to format Markdown. The marks stay visible so you can edit them directly.

For a new public post, tap the clock to pick a time, then tap **Send later**. Delivery can be late if the phone is offline or Android delays background work. In **On phone**, you can keep a post scheduled or remove its time to edit it.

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

## Connect your site

In **Add your site**, paste the SSH or HTTPS clone address from your Git server. Use the repository address even if readers visit your site at a different address. Keep passwords and tokens out of the address.

- For **HTTPS**, enter your user name and a password or access token. To publish, use an account or token with write access to this repository. The server needs a certificate that Android trusts by default for the address you entered. If the server uses a private certificate, you can use its SSH clone address instead.
- For **SSH with a new key**, copy **This phone's public key** and add it to your Git account. When you tap **Connect**, check the server fingerprint against the one your host provides before you tap **Trust**.
- For **SSH with an existing key**, open **More options** and choose **Use my own key**. Choose a file or paste one OpenSSH private key, up to 64 KiB. Unlock it if asked and check the fingerprint of your public key before you tap **Use key**.

Wpisnik keeps the saved sign-in or private key encrypted on this phone. It uses a key's passphrase once and discards it. Keep your own copy of an imported key.

To update your sign-in details, tap your site in **Settings** and choose **Address and sign-in**.

If your repository moved, edit its address there and tap **Connect**. Wpisnik checks that the new address has the same branch and at least half of the same posts before it switches. Your settings stay, and posts waiting on your phone go to the new address. You cannot change the address of a site with connected folders yet.

On Android 17 or newer, Wpisnik may ask for permission to access nearby devices when you connect to a site on your local network. If access is off, tap **Open app settings**, allow access and connect again.

### When the server needs to send every file

Some Git servers cannot leave large files out of a download. **Download all files?** asks before Wpisnik downloads the current version of the whole branch, including photos and files outside your post folders. This can use a lot of data and phone storage. You can cancel during the download.

After a successful download, Wpisnik remembers your choice for that branch in the saved copy. During a new setup or a repair, it asks again before downloading all files.

If the server stops supporting smaller downloads, tap **Fix** on Home to review the choice. If your saved sign-in no longer works, tap **Sign-in** to update it. Wpisnik skips automatic cache compaction on servers that require full downloads.

### When your site uses Git LFS for photos

Wpisnik checks the repository's `.gitattributes` for each new photo. For paths marked `filter=lfs`, it uploads the photo first and commits a small Git LFS pointer. Other photos go into Git as usual.

Your host needs an HTTPS Git LFS service with upload access and a certificate Android trusts, even when you use SSH for Git. The service must support the batch API and basic transfers. Use its direct address because Wpisnik won't follow redirects.

If the Git configuration and `.lfsconfig` don't specify an LFS address, Wpisnik finds the photo server based on how you connect to Git.

- For HTTPS, Wpisnik uses the standard LFS address, such as `https://example.org/team/site.git/info/lfs`.
- For SSH, Wpisnik asks the server for the address using `git-lfs-authenticate`.

If **Photo server approval** appears on Home, tap it and choose **Review**. Check the address with your site owner before allowing it. Storage on another server may need a second approval. If a different photo server asks you to sign in, use credentials for that server. Wpisnik saves them separately. **Forget photo access** in **Settings** removes the saved photo sign-in and approval. For a linked folder, use **Forget photo access for this folder**. Your Git sign-in stays on the phone.

If **On phone** shows **No Git LFS service**, ask your host to enable Git LFS or correct the service address. Tap **Retry** if offered. Otherwise, reopen the post on your phone and send it again. Wpisnik won't put the full photo in Git in place of a pointer.

### When a folder has its own Git repository

Wpisnik supports one level of Git submodules. Leave unrelated folders such as themes unconnected.

1. In **Settings**, tap your site and choose **Where posts go**. Under **New posts go to** or **Photos go to**, tap **Connect repository** for the folder.
2. Check the address and branch. If the site hasn't specified a branch, Wpisnik remembers the repository's default branch when you connect. You need permission to publish to both that branch and the site's branch.
3. Use the site's sign-in or key when offered, or set up separate access for the folder. Choose the folder inside the repository and tap **Done**.

If the branch and the site point to different versions, you can read the site's version. Ask the site owner to align the versions before publishing. Once you connect a folder, Wpisnik leaves unused photo files on the server, including those in the main repository.

Wpisnik publishes the folder change first, then updates the site to use that version. The folder change may already be public while the site update is pending. Open **On phone** to check access, then tap **Retry**. Wpisnik checks what reached the server before continuing.

If you permanently lose access, tap **Read post**, then **Keep a copy**. **Stop and keep a copy** is final. It leaves published changes in place and keeps the file names reserved on this phone. You won't be able to edit or delete the site post at that path from this phone.

In **Settings**, open **Saved copies** to read your post. The list shows each photo's file name and whether it's on this phone. **Start a new draft** creates a separate post. Check the photos and links before you send it.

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
