# neverhealth app (Android)

The app reads the data of the Polar Loop directly from the band, with the Polar BLE SDK. It encrypts
each record with your public key and sends it to your R2 bucket. Design and the plan to stop the use of
Polar Flow: [../docs/phone-app.md](../docs/phone-app.md).

## Build

You need JDK 17 and the Android SDK (platform 35). Set `JAVA_HOME` to the JDK and `ANDROID_HOME` to the
SDK. With mise, the first command below finds the JDK. You need no band, no phone and no secrets.

```bash
cd android
export JAVA_HOME=$(mise where java@temurin-17)
export ANDROID_HOME=~/Android/Sdk
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

This APK has no settings in it. The app then finds the Loop itself and keeps all data on the phone. To make an APK with your
own storage in it, see "Install and configure". For the APK of the release page, see [../docs/release.md](../docs/release.md).

The unit tests check these items:

- the R2 request signature, against botocore,
- that the laptop can open what the app encrypts. `CryptoTest` makes
  `tests/fixtures/phone-sealed.nh`.
- that the app reads the night, the day and the trainings correctly from the band data (`DaysTest`,
  with synthetic data).

## Screen images

Roborazzi renders the screens on the laptop, without a phone or an emulator. The normal test run
does not make images.

1. To render the screens with synthetic data, run:

   ```bash
   cd android
   ./gradlew :app:testDebugUnitTest -Pscreenshots --tests '*ScreenshotTest*'
   ```

2. Open the PNG files in `app/build/screenshots/`. There is one image for each screen and state:
   today, building (5 nights), night not ready, empty, blocked, the four detail screens, the Energy
   screen on synthetic days and states (`energy-*`, 360 dp wide, the days also with a large font), trends,
   loop, four setup steps, and the training screens (the tab, a ride, a ride that waits for the Loop
   and GPS, and a workout). The directory `look/` has each screen on 360 dp in dark (`-10`, and `-13` and `-20` for the
   text sizes 1.3 and 2.0) and in light (`-light`), also the empty, blocked and fault states.
3. To render the screens with your own data, give a directory that has the `ble_*` directories in
   it, and a time for "now":

   ```bash
   ./gradlew :app:testDebugUnitTest -Pscreenshots --tests '*ScreenshotTest*' \
     -Psample=/path/to/sample -PsampleNow=2026-11-10T19:45
   ```

> **Caution:** Images and sample directories with your own data stay outside the repository. Use a
> temporary directory. The synthetic person is in `app/src/test/java/nl/neverhealth/loop/Fixtures.kt`.

## Colors

The app is dark or light, as the setting of the phone. `Palette.kt` is the only source of the colors. The first window that
Android shows takes its color from `res/values/themes.xml` and `res/values-night/themes.xml`: when you change `bg` of a
palette, change it there too. `AppLookTest` compares the two. `PaletteTest` calculates the contrast of the light colors: at
least 4.5:1 for text and 3:1 for the marks of a graph.

## Images for the documentation

The README and [../docs/features.md](../docs/features.md) show the images in `docs/images/`. `ShowcaseTest` makes them
from the real screen code. The data is an invented person (`Demo.kt`). The app code calculates the scores from this
data, thus the values agree between the screens. The test never uses `-Psample`. The images are dark. Only
`today-light.png` shows the light mode.

After a change to a screen, a score or `Demo.kt`:

1. Make the images again:

   ```bash
   cd android
   ./gradlew :app:testDebugUnitTest -Pscreenshots --tests '*ShowcaseTest*'
   ```

2. Look at the changed images in `docs/images/`. Make sure that the text of `docs/features.md` still agrees.
3. Commit the images together with the change.

CI makes the images again and compares them with the committed images. To run the same check:

```bash
./gradlew :app:testDebugUnitTest -Pscreenshots -Pshowcase=check --tests '*ShowcaseTest*'
```

The check fails when an image is missing, has a different size, or has a pixel that differs clearly. It permits small
differences at the edges of letters. When the check fails in CI, the artifact `app-images` of the run holds the new
images. The check also leaves them in `app/build/showcase/`.

The images are in the repository because a clone, a fork and the README then show them without a service. The job needs
no write access.

## Install and configure

1. Pair the laptop with the phone one time, for install through Wi-Fi. See "Install through Wi-Fi".
   If you do not do this, send the APK to yourself at step 3.
2. Make sure that these items are ready (see [../docs/setup.md](../docs/setup.md)):
   - `.env` has `NEVERHEALTH_S3_*`.
   - `.env` has the phone token `NEVERHEALTH_PHONE_S3_*`.
   - `.secrets/storage.key` exists.
   - Optional: `data/raw/physical_info/` has your body data of Polar. Without it, you give your values in the app.
3. Run `uv run neverhealth phone-setup`. The command builds the app with your settings in it. If the
   phone is on the same Wi-Fi network with wireless debugging on, or has a USB connection, the
   command also installs the app and opens it. If not, send the APK to yourself. Then install it on
   the phone.
4. Open the app. The app shows the steps of *Set up your Loop*. The app does not need Polar Flow.
   Most steps operate automatically:
   1. *How it works*: read how the app operates. Tap *Start*. If Polar Flow is on the phone, the step
      shows a warning: Flow deletes the data on the Loop after it reads it.
   2. *Permissions*: tap *Allow*. Allow each request from Android. If Bluetooth is off, the app asks
      you to enable it.
   3. *Find the Loop*: the app connects to the Loop automatically. It reads the battery, the clock
      and the free storage. It changes nothing. If the Loop is not paired with the phone, Android asks
      to pair it. Tap *Pair*. If the connection fails, the app tries again every 15 seconds, for
      approximately 5 minutes.
   4. *Set up the Loop*: this step shows only when the Loop has no setup, for example after a
      factory reset. The app writes your body data and the clock to the Loop
      automatically.
   5. *Read in the background*: tap *Allow*. Select the Loop in the Android window. If Android asks
      about the battery, allow it. Without this permission, the app reads the Loop only every 2 hours.
   6. *First read*: the app reads the last 7 days of the Loop automatically. This takes some minutes.
      You can close the app.
5. When the first read is complete, the app shows last night and today. Run `uv run neverhealth sync` on the
   laptop. The `ble_*` directories in `data/raw/` show the data from the band.

### Install through Wi-Fi

Android wireless debugging lets the laptop install the app without a cable and without a tap on the
phone. Pair one time:

1. On the phone, open Settings → About phone. Tap *Build number* 7 times.
2. Open Settings → System → Developer options. Turn on *Wireless debugging*. Allow the Wi-Fi network.
3. Tap *Wireless debugging*, then *Pair device with pairing code*. The phone shows a code of six
   digits.
4. On the laptop, run `uv run neverhealth phone-pair <code>`. The laptop finds the phone on the
   network.
5. If the laptop does not find the phone, also give the IP address and port from the pairing window:
   `uv run neverhealth phone-pair <code> <ip:port>`.

For each update:

1. Make sure that *Wireless debugging* is on. Android turns it off when the phone changes to a
   different Wi-Fi network. Tip: in Developer options, *Quick settings developer tiles* adds a tile
   for it.
2. Run `uv run neverhealth phone-setup`. The command installs the update and opens the app. The data
   of the app stays.
3. If the command does not find the phone, give the address from the *Wireless debugging* window:
   `uv run neverhealth phone-setup --phone <ip:port>`.

> **Caution:** Turn off *Wireless debugging* on a Wi-Fi network that you do not trust. Only paired
> computers can connect, but the port stays open while the setting is on.

> **Warning:** The APK holds the phone token. It does not hold your storage key. Send the APK only to
> yourself, and delete the message after the install. If you are not sure who has the APK, withdraw
> the phone token in Cloudflare. Then make a new token and build the app again.

> **Warning:** Never unpair the Loop in the Bluetooth settings of Android. Never delete the Loop from
> Polar Flow. If you do, the Loop accepts this phone again only after a factory reset.

## Use

After the first read, the app shows last night and today, from a copy of 30 days on the phone.
The app packs older days and keeps them on the phone (`Archive.kt`). Design: [../docs/phone-app.md](../docs/phone-app.md), "Phone screen". You do not have to do anything:

- The app syncs when the Loop comes near the phone, and every 2 hours. The sync when the Loop comes
  near occurs not more than one time in 30 minutes.
- When you open the app or go back to it, the app also syncs if the last read is older than 15
  minutes. The screen
  shows the local data at once. It updates when the sync is complete.
- If a sync fails, the app tries again automatically. The screen shows a message only when the last
  good read is older than 6 hours. A shorter gap is normal, for example when the Loop is out of range.
- The app shows a button only when it needs you, for example when Bluetooth is off.

### Training

A training always starts in the app. Design: [../docs/phone-app.md](../docs/phone-app.md),
"Training mode".

1. Open the tab *Training*. It has the pulse icon.
2. Tap *Ride* for a bike ride. Tap *Workout* for a training without GPS.
3. The first time that you tap *Ride*, Android asks for your location. Allow the precise location.
   Without it, a ride records the heart rate but no speed.
4. Put the phone on the handlebar. The screen stays on.
5. To stop, tap *Stop*. Then tap *Tap again to stop* within 3 seconds.

After the stop, the app saves the training and reads the Loop. The tab *Training* shows the last
training.

> **Note:** During a training, the app holds the connection to the Loop. The normal sync then only
> uploads. The app never keeps a GPS position. It keeps only the speed and the distance.

## Diagnostics

Each sync also sends the state and the logs of the app to R2, also when the sync fails. The app
encrypts them the same as the band data. On the laptop, `uv run neverhealth phone-log` shows them.

| Kind | Key | Content |
|---|---|---|
| `_phone_state` | date | A snapshot of the app and the phone: permissions, Bluetooth, pairing, wizard steps, last sync result, firmware version of the band, background jobs, and why Android stopped the app. It also counts the records of the local copy, for each kind. The last snapshot of a day replaces the earlier ones. |
| `_phone_log` | date | The app log of that day. A crash goes into this log. The next sync sends it. |
| `_phone_sdklog` | date | The Bluetooth log of the Polar SDK for that day. The app limits it to 2 MB for each day, and keeps the newest lines. |

The app keeps the logs for 14 days. The snapshot never holds the R2 token. The version name of the
app holds the build time, so the snapshot shows which APK is on the phone.

To read the diagnostics on the laptop:

```bash
uv run neverhealth phone-log                              # get new records, show the state and the newest app log
uv run neverhealth phone-log --sdk                        # the Bluetooth log of the Polar SDK
uv run neverhealth phone-log --date 2026-11-10 --lines 0  # all lines of one day
```

## License

The code of this app has the license of the repository: [../LICENSE](../LICENSE). `app/src/main/assets/licenses.txt` has
the texts of the licenses of all libraries, and each APK holds it. When you add a library, add its license there. The app uses the Polar
BLE SDK, © Polar Electro Oy, under the Polar SDK license. See
[../THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md).
