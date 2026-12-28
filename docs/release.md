# Install a release, and make a release

> **Use at your own risk.** neverhealth is free software from a hobby project, without any warranty. To the extent that the law permits, the author is not liable for any damage or loss from the use of the app, for example lost data or a problem with the band. The app is not a medical device and gives no medical advice. It is not affiliated with, or endorsed by, Polar. The full terms are in the [MIT License](../LICENSE).

The [release page](https://github.com/Neverdecel/neverhealth/releases) has an APK of the phone app when there is a
pre-release. An APK is the install file of an Android app. This document tells how to install it, and how the maintainer
makes it.

You need only an Android phone (Android 13 or later) and a Polar Loop. You need no laptop, no account and no storage. The app
finds the Loop, and all data stays on the phone.

> **Set up the backup.** A new install keeps your data only on the phone. If you uninstall the app or lose the phone without a
> backup, the data is gone. In the tab *Loop*, tap *Backup*. Keep the password in a safe place: nobody can reset it.

> **It cannot update the app from `neverhealth phone-setup`.** Android permits an update only when the same key signed the
> two apps. The releases have their own key, and the app of `phone-setup` has another key. Android refuses the release APK
> over that app, and it refuses the app of `phone-setup` over a release APK. Update the app of `phone-setup` with
> `neverhealth phone-setup`, as [setup.md](setup.md) tells.

> **Warning: never uninstall the app to update it.** This deletes all data of the app on the phone: the settings, the full
> history of the band data, the scores, and data that waits for the upload. When Android refuses an update, stop. A refused
> update changes nothing.

## Install on a new phone

1. In the browser of the phone, open the [release page](https://github.com/Neverdecel/neverhealth/releases).
2. Tap the newest release. Under *Assets*, tap `neverhealth-<version>.apk`.
3. Open the downloaded file. The first time, Android asks if the browser can install apps. Allow it, and go back.
4. Tap *Install*. Then open the app.
5. Do the steps on the screen. At *Find the Loop*, tap your Loop. If the phone is paired with one Loop, the app selects it.
6. When the app asks for your body values, tap *About you*. You can also do this later, in the tab *Loop*.
7. Set up the backup, as the next section tells.

## Set up the backup

1. In the tab *Loop*, tap *Backup*. Then tap *Choose a place*.
2. Android shows its file screen. Select a place that is not on the phone, for example Google Drive. Keep the new file name, and tap
   *Save*.
3. Set a password of 10 or more characters. Write it down at a safe place that is not on this phone.
4. Tap *Start the backup*. The screen shows *The backup is on* when the app has read the file back and checked it.

You do nothing more. The app makes the backup again approximately one time each day. When it needs you, the tab *Loop* shows this.

## Move to a new phone

1. Install the app on the new phone.
2. On the first screen, tap *Restore a backup*. Select the file, and give the password.
3. Tap *Continue*, and do the other steps of the setup.
4. Set up the backup again. The new phone makes a new file. It never writes to the file of the earlier phone.

An app that you use already can also take in a file: in the tab *Loop*, tap *Backup*, and then *Choose a file*. It adds what is not
on the phone yet, and replaces nothing.

If you used neverhealth with a laptop before, you can move that history one time. On the laptop, run
`uv run neverhealth phone-backup ~/neverhealth-laptop.nhb`, and set a password. Put the file in Google Drive or on the phone. Then
take it in with the steps above. This is optional.

## Update on the phone

These steps update an app that came from an earlier release.

1. Open the app. Look at the tab *Loop*. If the app has a bucket, wait until no data waits for the upload.
2. In the browser of the phone, open the [release page](https://github.com/Neverdecel/neverhealth/releases).
3. Tap the newest release. Under *Assets*, tap `neverhealth-<version>.apk`.
4. Open the downloaded file. The first time, Android asks if the browser can install apps. Allow it, and go back.
5. Android asks if you want to **update** the app. Tap *Update*.
   - If Android asks to *install* a new app, tap *Cancel*. Then the app is not on this phone.
   - If Android refuses the update, stop. Do not uninstall the app. The app on the phone has another key, or it is newer than
     this APK. Compare the release with the version of the app in the settings of Android.
   - Google Play Protect can say that it does not know the app, and can offer a scan. A scan sends the APK to Google.
     This APK holds no data of you.
6. Open the app. Your days, scores and settings are the same as before.
7. In the settings of Android, you can now take back the permission of the browser to install apps.

## Check the file

The release text shows the SHA-256 of the APK. This number changes when one byte of the file changes. The check is
optional. On a computer:

```bash
sha256sum neverhealth-<version>.apk        # macOS: shasum -a 256
```

Compare all characters with the release text. If they differ, delete the file.

The number shows that the download is complete and is the file of the release page. Android itself checks the key at each
update.

## Differences from the app of `phone-setup`

| | App of `phone-setup` | APK of a release |
|---|---|---|
| Settings | In the APK | Not in the APK. The app keeps the settings that it has. A new install gets them in the app |
| Storage | Your bucket and the phone | A new install: the phone, and a backup file at a place that you choose |
| Cleanup of the band | Yes, after the upload | After two good backups at a place outside the phone |
| Share the APK | Never: it holds your token | Permitted |
| Debug build | Yes | No. A computer cannot read the files of the app through `adb` (`run-as`) |
| App log | `neverhealth phone-log` | *Share the app log* in the tab *Loop*. With a bucket: `neverhealth phone-log` |

The two apps have different keys. Thus you cannot change from one to the other and keep the data of the app.

You need `phone-setup` to use a bucket. It can change only an app that it installed. An app without a bucket cannot change to
another Loop after the setup yet.

## Make a release (maintainer)

The workflow [release.yml](../.github/workflows/release.yml) builds the newest commit of `main`. The key is in the GitHub
environment `release`, which needs the approval of the maintainer for each run.

1. In a pull request, increase `versionCode` by 1 and change `versionName` in `android/app/build.gradle.kts`.
2. In the same pull request, copy [releases/TEMPLATE.md](releases/TEMPLATE.md) to `docs/releases/<version>.md` and write what is
   new. Keep the block "Use at your own risk".
3. Merge into `next`, and `next` into `main`. Wait until CI is green on `main`.
4. On GitHub, open *Actions* → *Release* → *Run workflow*. Select the branch `main`.
5. The jobs *Python tests* and *Android tests and unsigned APK* run without the key. When the two are green, open the run,
   look at the commit, and tap *Review deployments* → *release* → *Approve and deploy*.
6. The last job signs the APK, checks it and makes a **draft**. No one else sees a draft.
7. Open the draft. Download the APK, and install it on a phone that does not have the app from `phone-setup`. Do not
   uninstall that app for this test.
8. Tap *Publish release*. GitHub then makes the tag `v<version>`. Keep *Set as a pre-release* on.

If a run stops after it made a draft, delete the draft before you start again.

`SyncLoopTest.anUploadDoesNotRunInTheForeground` fails at times, also without a fault in the app. If only this test fails,
use *Re-run failed jobs*.

### What stops a release

[check_release_apk.py](../scripts/check_release_apk.py) examines the APK before and after the signature. It stops when:

- the APK has `neverhealth-config.json`, a token, a key, the address of a bucket or an unknown asset,
- the APK is debuggable,
- the `versionCode` is not higher than that of the last published release,
- the certificate does not have the SHA-256 of the repository variable `RELEASE_CERT_SHA256`.

The first release has no earlier release to compare with.

### The key

The releases have their own key: PKCS12, RSA 4096, alias `neverhealth`. Only this key can make an update of a release APK.
The app of `phone-setup` has another key. The environment `release` holds two secrets:

- `RELEASE_KEYSTORE_B64`: the key file, in base64,
- `RELEASE_KEYSTORE_PASSWORD`: the password of the file and of the key.

The repository variable `RELEASE_CERT_SHA256` holds the SHA-256 of the certificate. This number is public.

Know this:

- The file and the password are secrets. A person with the two can make an update that your phone accepts.
- **Keep two safe copies of the file and the password outside GitHub.** GitHub never shows a secret again. Without the file
  or the password, no update is possible. A user must then uninstall the app, and this deletes its data.
- Never commit the file or the password.
- A later change to a new key is possible with the key rotation of Android (signature scheme v3). It needs the present file
  and password, to make the proof that the new key follows the old key. Test this on a spare phone first.

### When the key leaks

1. Delete the secrets `RELEASE_KEYSTORE_B64` and `RELEASE_KEYSTORE_PASSWORD` in the environment `release`. This stops the
   workflow. It does not stop a person who has a copy of the key.
2. Tell the users to install no update. Publish nothing with this key, except an update that moves to a new key.
