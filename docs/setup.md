# Set up your own band

This document tells how to install neverhealth for your own Polar Loop, and how to update it. To see what the
app does first, read [features.md](features.md).

> **You can use the app without a laptop.** Install the APK of the release page: [release.md](release.md). Then all data stays
> on the phone and in your own backup file, and you do not need this document.

This document is for the setup with your own encrypted storage and a laptop. You need:

- a Polar Loop, and an Android phone (Android 13 or later),
- a Polar account, for the first setup only,
- a Cloudflare account with R2,
- a laptop with uv, JDK 17 and the Android SDK (platform 35 and platform-tools). Set `JAVA_HOME` and
  `ANDROID_HOME`.

## 1. Optional: get your body data from Polar

The app needs your sex, birth date, height, weight, heart rate limits and VO2max. You can skip this step and give
them in the app after the setup: open the Loop tab, then *About you*. For the heart rates and the VO2max, the app can
make an estimate. If you skip this step, you must give the device ID of the band at step 3.

AccessLink gives only the data that Polar gets after you connect your account. Thus do these steps in this
order, and connect the account before the first night.

1. Set up the Loop with the Polar Flow app.
2. Make a client at <https://admin.polaraccesslink.com>. Use the redirect URL
   `http://localhost:5000/oauth2_callback`.
3. Copy `.env.example` to `.env`. Write the client ID and the client secret in it.
4. Connect your account: `uv run neverhealth auth`.
5. Wear the Loop for one night. Then open Polar Flow and let it sync.
6. Get the data: `uv run neverhealth sync --polar`.

`phone-setup` gets the device ID of the band from this night. Without a night in the data, give the ID
yourself with `--device-id` at step 3.

Without body data, Load does not count a raised heart rate, Energy has no physical load, the training zones use default
values, and the app asks for the values before it sets up a band after a factory reset.

## 2. Encrypted storage in R2

1. In the Cloudflare dashboard, go to R2 → *Create bucket*. Name the bucket `neverhealth`. You can
   select the EU jurisdiction at *location*.
2. Go to R2 → *Manage API tokens* → *Create API token*. Select *Object Read & Write*, for this
   bucket only.
3. Make two tokens: `laptop` and `phone`. Then you can withdraw the phone token alone.
4. For each token, write down the *Access Key ID*, the *Secret Access Key* and the S3 endpoint:
   - `https://<account-id>.r2.cloudflarestorage.com`
   - with the EU jurisdiction: `https://<account-id>.eu.r2.cloudflarestorage.com`
5. Write the laptop token in `.env` (`NEVERHEALTH_S3_*`). Write the phone token in `.env`
   (`NEVERHEALTH_PHONE_S3_*`). Remove the `# ` at the start of each line that you fill in. A line that
   starts with `#` has no effect.
6. Run `uv run neverhealth keygen`.
7. Keep a copy of `.secrets/storage.key` outside the laptop, for example in your password manager.
8. Run `uv run neverhealth sync`. The first sync sends all existing data to the bucket.

`neverhealth sync` operates in two directions and never deletes data. For band data and for `notes.txt`, it
merges two different versions. For other files, the newest version stays.

## 3. Install the phone app

```bash
uv run neverhealth phone-setup          # add --device-id <id> if there is no night from step 1
```

The command builds the app with your settings in it. It installs the app if the phone has a USB or Wi-Fi
debugging connection. The steps on the phone are in [android/README.md](../android/README.md), "Install and
configure".

> **Warning:** This APK holds the token of your bucket and your body data. Never give it to another person.

## 4. Sync automatically (Linux with systemd)

```bash
scripts/install-timer.sh        # sync every 4 hours (to uninstall: --remove)
```

## 5. Stop the use of Polar Flow (optional)

The app can operate next to Polar Flow, but Flow deletes data from the band after it reads it. To stop, read
[docs/phone-app.md](phone-app.md), "Without Polar Flow". You can always go back to Polar Flow.

> **Caution:** Without Polar Flow, the app deletes old heart rate and beat-to-beat files from the band. It keeps
> at least the last 3 days, and it deletes a day only after the upload. This part has no test with a real band
> yet. Read [docs/phone-app.md](phone-app.md), "Clean the band".

## Add another machine

1. Clone the repository.
2. Copy `.env` with a token, and copy `.secrets/storage.key`.
3. Run `uv run neverhealth sync`.


## Get a new version

There are no automatic updates. The newest version is the branch `main`. You update the laptop first and the phone
second:

```bash
git pull
uv sync
uv run neverhealth sync           # also builds the database again
uv run neverhealth phone-setup    # builds the new app and installs it over the old one
```

The data on the phone and on the laptop stays.

The release page can have an APK of the phone app. It cannot update the app of `phone-setup`, because it has another
key. Continue to update with `phone-setup`. See [release.md](release.md).
