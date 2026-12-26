---
name: phone-test
description: Use to test or check a change to the neverhealth Android app or its laptop side. Covers the unit tests and the screen mockups (Roborazzi, synthetic or real data). Also covers the screens on the phone, the local data copy of the app, and sync faults (phone-log, logcat, Polar SDK log). Triggers are test, mockup, screenshot, render, "hoe ziet het eruit", a failed sync, wrong band data and Gradle test errors.
---

# Test the phone app

Reply to the user in the language that they write. Use the scratchpad for each file that holds
real health data.

## Rules

- Use only synthetic data in tests: `tests/` and `android/app/src/test/`. The synthetic person is
  `LocalStore.synthetic()` in `Fixtures.kt`. `TestPb.session()` makes a training file.
- Keep images and sample directories with real data in the scratchpad. Never put them in the
  repository.
- Do not use Polar SDK classes in the screen code or the parse code. The SDK is Java 21 bytecode.
  The unit tests run on JDK 17, and an SDK class stops them with `UnsupportedClassVersionError`.
- Robolectric tests need `@Config(application = android.app.Application::class)`. Without it,
  `App.onCreate` loads the Polar SDK.
- Keep Roborazzi at 1.60.0. Version 1.61 and later need Kotlin 2.3. The project uses Kotlin 2.1.
- A new `ble_*` kind needs three changes: a read step in `Loop.kt`, a normaliser in `ble.py`, and a
  synthetic fixture in `tests/test_ble.py`.

## Before each deploy

Run the two checks. Each one must pass. Gradle needs the Android SDK: set `ANDROID_HOME`, or write
`sdk.dir` in `android/local.properties`.

```bash
uv run pytest -q
cd android && JAVA_HOME=$(mise where java@temurin-17) ./gradlew --no-daemon -q :app:testDebugUnitTest :app:assembleDebug; cd ..
```

- Gradle prints nothing when all tests pass. Use a timeout of 20 minutes.
- To find a failed Android test:

  ```bash
  grep -o '<failure message="[^"]\{0,400\}' android/app/build/test-results/testDebugUnitTest/*.xml
  ```

- The lint must show `0 violations`.

## Screen mockups

Roborazzi renders the screens on the laptop. `ScreenshotTest.kt` holds the screens and states: today,
building (5 nights), night not ready, empty, blocked, the three detail screens, trends, loop and
four setup steps.
An animation that does not stop keeps the test waiting. Thus, the screen images give `LocalStill`,
and the screens show a progress bar that does not move.

1. Render with synthetic data:

   ```bash
   cd android && JAVA_HOME=$(mise where java@temurin-17) ./gradlew --no-daemon -q :app:testDebugUnitTest -Pscreenshots --tests '*ScreenshotTest*'; cd ..
   ```

2. The PNG files are in `android/app/build/screenshots/`. Each file is 1236 × 2745 pixels. Make a
   smaller copy before you read it:

   ```bash
   uv run --with pillow python -I .claude/skills/phone-test/scripts/shrink.py android/app/build/screenshots/today.png <scratchpad>/shots/a.png
   ```

3. To render real data, make a sample directory in the scratchpad. The script refuses a directory
   in the repository. Then render with a fixed time for "now":

   ```bash
   uv run python -I .claude/skills/phone-test/scripts/sample.py <scratchpad>/sample
   cd android && JAVA_HOME=$(mise where java@temurin-17) ./gradlew --no-daemon -q :app:testDebugUnitTest -Pscreenshots --tests '*ScreenshotTest*' -Psample=<scratchpad>/sample -PsampleNow=2026-11-10T19:45; cd ..
   ```

4. Examine each image for these faults:
   - text that overlaps other text or the edge,
   - an empty card without a note,
   - a number without the English format (`8,000`, `14.5`),
   - text that is not in English,
   - low contrast,
   - with real data: dial values that are different from `uv run neverhealth scores`.

## Parity of the scores

The phone (`Scores.kt`, `ScoreRows.kt`) and the laptop (`ble.py`, `scores.py`) must give the same score
rows from the same band records. Run the parity check after each change to a score, to `Days.kt`, or
to `ble.py`. Each run takes approximately 2 minutes.

1. Check the synthetic person:

   ```bash
   uv run python -I .claude/skills/phone-test/scripts/parity.py <scratchpad>/parity
   ```

2. Check the real data. Make the sample first (see "Screen mockups", step 3):

   ```bash
   uv run python -I .claude/skills/phone-test/scripts/parity.py <scratchpad>/parity-real --sample <scratchpad>/sample --now 2026-11-10T17:00
   ```

3. After a change to the body settings, also give one synthetic setting:
   `--body '{"from": "2026-11-09", "maxHr": 150}'`.
4. After a change to the rule of the Polar snapshots, also give two different snapshots:
   `--polar '[{"from": "2026-10-20"}, {"from": "2026-11-04", "resting_heart_rate": 50, "maximum_heart_rate": 200, "vo2_max": 55}]'`.
   Do a second run with `--polar-before '[{"from": "2026-10-20"}]'`. The phone then gets the second snapshot
   in an update.
5. The script must show `Parity: OK`. Each other line names a date, a column and the two values.

## Check on the phone

These steps need adb through Wi-Fi. See the `phone-deploy` skill.

- Screen: `.claude/skills/phone-deploy/scripts/phone-shot.sh <scratchpad>/shots <name>`.
- Local copy of the app (debug build only). The data is health data, thus use the scratchpad:

  ```bash
  mkdir -p <scratchpad>/phone
  ~/Android/Sdk/platform-tools/adb exec-out run-as nl.neverhealth.loop tar -C files -cf - local | tar -C <scratchpad>/phone -xf -
  ```

- Activity blocks and the first class of each block, for each day:

  ```bash
  python3 -I .claude/skills/phone-test/scripts/blocks.py <scratchpad>/phone/local
  ```

  Compare the block starts with the sync times in `phone-log`. Each sync starts a new block.

- Put all band data of the laptop on the phone, one time (for example after a reinstall). The script
  combines each record with the rules of `records.py`. It adds the AccessLink heart rate where the
  band has no sample within 2 minutes. Run it first without `--apply`, and read the list:

  ```bash
  uv run python -I .claude/skills/phone-test/scripts/port.py <scratchpad>/port
  uv run python -I .claude/skills/phone-test/scripts/port.py <scratchpad>/port --apply
  ```

  - The script keeps the old local copy in `<scratchpad>/port/phone-before.tar`.
  - It moves the score rows to `files/scores-before-port-<time>/`. At the next start of the home
    screen, the app calculates all rows again.
  - Install an app version with `BandMerge.kt` (0.5.3 or later) first. An older version replaces
    the ported days at its next read.

## Debug a sync

1. Run `uv run neverhealth phone-log`. It gets the newest state and app log from R2.
   - `--lines 0` shows all lines. `--date YYYY-MM-DD` shows a different day.
   - `--sdk` shows the Bluetooth log of the Polar SDK.
   - Lines with "(oud)" are from before the last start of the app.
   - The state shows `flow_installed`, `associated`, `local` (records for each kind), `work` (the
     background jobs) and `exits` (why Android stopped the app).
2. For live output, run `~/Android/Sdk/platform-tools/adb logcat -v time | grep -i neverhealth`.
3. Find the cause with this table:

| Message | Cause |
|---|---|
| `verbinding met de Loop viel weg` | The Bluetooth connection dropped. In the SDK log: `status=147 (GATT_CONNECTION_TIMEOUT)`. |
| `Loop is bezig` | The band has a connection, but it refused the start of the sync. |
| `PftpResponseError ... 202 (SYSTEM_BUSY)` | The band was busy with a different transfer or client. |
| `PolarDeviceDisconnected` for each kind | The connection dropped during the read. The next run reads the day again. |
| `Loop niet bereikbaar binnen een minuut` | The band was not near, or Bluetooth on the phone was off. Also when the band refuses each connection: in the SDK log, `Connection watchdog triggered: SESSION_OPENING timed out` and `status=147`. A Loop can always advertise `connectable=false`. That flag alone is normal. |
| `de Loop heeft de koppeling met deze telefoon verwijderd` | The SDK reports that the band removed the pairing. Android asks the user to pair again. |
| `encryptionChangeCallback: status=6` in `dumpsys bluetooth_manager` | The band lost the key of the phone (key missing). Android shows a pairing request. When the user taps it, the bond is new. |
| `Uitlezen gestopt: Android beëindigde de taak` | Android stopped the sync job, for example on a low battery, or a new job replaced it. This is not a fault of the band. The next job reads the open days again. |
| `Companion device appeared` directly after a sync | Normal. The app starts a sync from this event not more than one time in 30 minutes. |
