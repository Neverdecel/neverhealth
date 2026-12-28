---
name: phone-deploy
description: Use to build, install or update the neverhealth Android app on the phone of the user. Triggers are deploy, install, update, "zet op de telefoon", "nieuwe versie", APK, adb, wireless debugging, phone-setup and phone-pair. Covers the version, the install through Wi-Fi, pairing, the checks after the install, and the secret in the APK.
---

# Deploy the phone app

Reply to the user in the language that they write. Write app text in English. Write CLI messages in
Dutch.

## Rules

- To install an app with a bucket, use only `uv run neverhealth phone-setup`. An APK from `./gradlew assembleDebug` has no
  settings in it. A new install then keeps all data on the phone. The user can turn on a backup file in the tab *Loop*.
- An APK of the GitHub release page (docs/release.md) has no settings. It has another key than the app of
  `phone-setup`, thus the one cannot update the other. Never uninstall the app to change between them: this deletes its data.
- The APK of `phone-setup` holds the phone token. Never commit the APK. Never send it to an external service.
- Never copy `.secrets/storage.key` to the phone.
- Do not commit or push without the approval of the user.
- Run the checks of the `phone-test` skill ("Before each deploy") before you install.
- Each band sync has a cost for the activity data of the band (see "Band cost"). Do not start syncs
  only to test.

## Procedure

1. If the change goes to the phone, increase the version in `android/app/build.gradle.kts`:
   - `versionCode`: add 1.
   - `versionName`: change the prefix (for example `0.3.0` to `0.3.1`). The build adds the build
     time to the name.
2. Check the native libraries:

   ```bash
   cd android && JAVA_HOME=$(mise where java@temurin-17) ./gradlew --no-daemon -q :app:assembleDebug && cd ..
   python3 -I .claude/skills/phone-deploy/scripts/check-apk.py
   ```

   Each arm64 library must show `OK`. A library with `NOT 16KB` makes Android show a warning. Find a
   newer version of the dependency that has 16 KB alignment.
3. Build and install. Use a timeout of 20 minutes:

   ```bash
   uv run neverhealth phone-setup
   ```

4. Read the last line of the output:
   - "Geïnstalleerd via wifi en gestart." or "Geïnstalleerd via USB en gestart.": go to step 6.
   - "Geen telefoon gevonden": go to step 5.
5. Find the cause:
   1. Ask the user to turn on *Draadloze foutopsporing* (wireless debugging). Android turns it off
      when the phone changes to a different Wi-Fi network.
   2. Run `~/Android/Sdk/platform-tools/adb mdns services`.
   3. If the output shows `_adb-tls-connect._tcp` but the install fails, the laptop is not paired. Do
      "Pair the laptop".
   4. If the output shows nothing, ask the user for the IP address and port on the *Draadloze
      foutopsporing* screen. Then run `uv run neverhealth phone-setup --phone <ip:port>`.
6. Do "Checks after the install".
7. Tell the user the version and what to look at on the phone.

## Pair the laptop

Do this one time for each laptop. Do it again if the user revoked the debug authorizations on the
phone.

1. Ask the user to open *Draadloze foutopsporing* → *Apparaat koppelen met koppelingscode*, and to
   give the code of six digits.
2. Run `uv run neverhealth phone-pair <code>` at once. The code stops when the user closes the
   window.
3. If the laptop does not find the phone, ask for the address in the pairing window. Run
   `uv run neverhealth phone-pair <code> <ip:port>`.

## Checks after the install

1. Version on the phone:

   ```bash
   ~/Android/Sdk/platform-tools/adb shell dumpsys package nl.neverhealth.loop | grep -m2 "versionName\|lastUpdateTime"
   ```

2. Screen of the phone. The script writes the PNG and a small copy to the directory that you give.
   Use the scratchpad, because the image shows health data. Read the small copy:

   ```bash
   .claude/skills/phone-deploy/scripts/phone-shot.sh <scratchpad>/shots after-install
   ```

   A black image means that the screen of the phone is off. Ask the user to unlock the phone, or
   continue without the image.
3. Crashes:

   ```bash
   ~/Android/Sdk/platform-tools/adb logcat -d | grep -A8 "FATAL EXCEPTION" | grep -B2 -A6 neverhealth
   ```

4. After the first sync of the new version, run `uv run neverhealth phone-log`. The state shows the
   version, the result of the last sync and the local copy. Lines with "(oud)" are from before the
   last start of the app.

## Known messages

- `AppWarnings: Showing PageSizeMismatchDialog` in logcat: this also shows on a phone with
  pages of 4 KB. No window shows when all libraries pass step 2.
- `Klok gelijkzetten mislukt: PS-FTP MTU not enabled`: the connection dropped during the clock
  write. The next sync tries again.

## Band cost

After each sync, the Loop starts a new block of activity samples. The band classifies the first
approximately 6 minutes of each block as `SLEEP`. Frequent syncs thus change the activity data of
the band itself.

- The app syncs when it opens and the last read is older than 15 minutes. `adb shell am force-stop`
  followed by `am start` counts as an open.
- Do not open and close the app in a loop to test a sync.
- See `docs/phone-app.md`, "Sync times".
