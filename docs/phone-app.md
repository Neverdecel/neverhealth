# Phone app: Loop → phone → R2, without the Polar app and the Polar cloud

This document describes the design of the phone app, and why each rule exists. The version numbers tell
in which version of the app a rule or a screen came. To build and install the app, see
[android/README.md](../android/README.md).

The findings in this document are from tests with one band. A different band or a
different firmware can operate differently.

## Known limits

- The automatic cleanup of the band (made for version 0.17.0) has unit tests, but no test with a real band yet (see
  "Clean the band").
- The app does not update the firmware of the band. Polar Flow does this. The app shows the version (see
  "The firmware version of the band").
- The day totals can be too low after a reset of the band (see "Day totals after a reset").
- The setup of the band after a factory reset needs all body values, from Polar (`physical_info`) or from the user.
  If a value is missing, the app first shows a button to the screen *About you* (see [scores.md](scores.md), "Body settings").

## Why, and what it costs

The source code of the Polar BLE SDK is public, but its license is not an open source license. Polar
supports the SDK officially for the Loop. The SDK reads the data directly from the band. Then
neverhealth does not need Polar Flow or AccessLink.

The band itself gives this data:

- Sleep: start, end, stages (wake, REM, NREM1-2, NREM3), cycles, skin temperature during the night
  and its deviation.
- Nightly Recharge: ANS status, RMSSD, RRI, breathing rate and the baselines that Polar calculates.
- Heart rate 24/7.
- PPI 24/7 (the time between two heart beats).
- Skin temperature for each 5 minutes.
- Steps for each minute. MET for each 30 seconds.
- Day totals.
- Training sessions.

Polar calculates these values in its cloud, thus the BLE route loses them:

- sleep score and its part scores,
- continuity,
- cardio load, strain and tolerance,
- SleepWise.

We calculate our own replacements where necessary:

- interruptions from the hypnogram,
- our own HRV from PPI,
- a TRIMP-like load from heart rate.

In the raw data, "lighter" NREM and "light" NREM are one stage: NREM1-2.

## Design

### Basis

- The app is our own small app on the Polar BLE SDK. The SDK license lets us use the SDK in our own
  software, with the copyright notice of Polar.
- Polar has an example app: `examples/example-android/background-syncing`. We use it only to see
  how to call the SDK. Its README gives no license for the example code. Thus, we copy nothing from
  it.
- Requirements: Android 13 or later (minSdk 33), JDK 17, Android SDK platform 35.

### Records and upload

1. The app writes each record as an envelope, the same as `store.py`:
   `{kind, key, source, first_fetched_at, fetched_at, data}`.
   - Kinds with the date as key: `ble_sleep`, `ble_nightly_recharge`, `ble_hr247`, `ble_ppi247`,
     `ble_activity_samples`, `ble_daily_summary`, `ble_skin_temp`.
   - Kind with the start time as key: `ble_training`.
   - Kind from the phone itself, with the start time as key: `phone_training` (see "Training
     mode").
2. The app encrypts each record the same as `remote.py`:
   `MAGIC + crypto_box_seal(gzip(json), public key)`. It uses libsodium through lazysodium-android.
   The phone gets only the public key.
3. The app sends each record to R2 as `raw/<kind>/<key>.json.nh`, with the phone token.
4. An outbox on the phone keeps each file until R2 accepts it. The outbox remembers a hash of each
   record, so the app does not send an unchanged day again.
   - The outbox writes each file and its index completely or not at all. Each file is on the disk
     (`fsync`) before it gets its name, and the file comes before the index. A damaged index loses no
     data: the next read puts each record in the outbox again.
   - A pending file ends with the SHA-256 of the encrypted object. Before an upload, the app checks this
     hash and sends the object without it: the format in R2 stays the same. A file that is not complete does
     not go to R2, does not count as uploaded, and does not stop the other files. The app makes it again
     from the copy on the phone. Without a copy, the next read gets that day from the band again. The app
     log shows `was beschadigd op de telefoon`.
   - Do not install a version before 0.17.0 while files wait in the outbox. The old version uploads the hash
     with the object, and the laptop cannot open it. Empty the outbox first. To repair such an object, remove
     its last 37 bytes.
   - A read can put a newer version of a record in the outbox during an upload. The newer version
     stays for the next upload.
   - The band data goes up first, then the score rows, the state and the logs.
5. When the app reads the band, and which days it reads: see "Sync times".

### Two reads of one day

A later read of a day normally holds all of the earlier read, and more. After a reset of the band,
a later read holds less. An early version of the app replaced each record. Thus one short read after a
reset replaced the activity of a full day, on the phone, in R2 and on the laptop.

Thus no read replaces a record. The app and the laptop combine the two versions of each record. The
newer version is the version with the later time of the read (`fetched_at`). The order in which the
laptop gets the versions has no effect:

| Kind | Rule |
|---|---|
| `ble_activity_samples`, `ble_hr247`, `ble_ppi247` | All sample blocks of the two versions, by start time. For two blocks with the same start time, the block with the most samples stays. When the numbers are equal, the newer block stays. |
| `ble_daily_summary` | The version with more steps stays. |
| `ble_skin_temp` | The version with the most samples stays. When the numbers are equal, the newer version stays. |
| `ble_training` | The bigger version stays. |
| `ble_auto_raw` | No merge. The name holds the hash of the content (see "Clean the band"). |
| `ble_sleep` | The version with the longer sleep period stays. When they are equally long, the newer version stays. When the two versions have the same period, a night without a skin temperature gets the one of the other version. |
| `ble_nightly_recharge` | The version whose `createdTimestamp` is equal to `lastModified` of the sleep record that stays. Without a match, or without a night, the newer version stays. |
| `phone_training` | The version with more heart rate samples stays (laptop only, because the phone writes each training one time). |
| Other kinds | The newer version stays, but not when it is empty. |

- "Newer" is the time of the read of the full record. A block has no time of its own. When three versions have
  the same block, with equal numbers and different values, the order in which they come can select the value.
- The phone applies the rules before it writes a record to its local copy and to the outbox
  (`BandMerge.kt`).
- The laptop applies the rules in `neverhealth sync`, also when only the bucket has a new version
  (`records.py`).
- The recharge has no sleep period of its own. The band writes the recharge and the night at the same
  moment: in a test, the two times were equal to the second in each record. The merge compares
  the moments, not the texts. A time without a zone is UTC.
- The laptop is the authority for the recharge. At the end of each sync, it selects again from the
  record and all its parts, thus a night that comes later changes the recharge. Before it replaces a
  recharge, it keeps that version as a part in `raw/_phone_parts/`, on the laptop and in the bucket.
- The phone uses the same rule for its own copy and its new read. It has no other versions. Thus the
  phone can show a different recharge than the laptop when the night changes later. It uploads each
  changed recharge as a part, not over its own object.
- The laptop and the phone run the same cases for the sleep rule and the recharge rule (`tests/fixtures/merge/`).
- If the newer version holds all blocks of the older version, it stays unchanged.

### An object of a different phone (version 0.16.0)

Before version 0.16.0, the phone replaced each object without a check. A new phone, or an app without its data, has
no local copy. After a reset of the band, its short day replaced the full day in the bucket.

Now R2 checks each upload of a health record (`ble_*` and `phone_training`), because the phone cannot
read the bucket:

1. The outbox remembers the etag of the object that this phone wrote. The upload replaces only that
   version (`If-Match`). Without an etag, it only makes a new object (`If-None-Match: *`).
2. When R2 refuses, the phone uploads the record as
   `raw/_phone_parts/<kind>.<key>.<hash>.json.nh`. The app log shows
   `In de opslag staat een andere versie`. Later versions of the day replace this part.
3. A refusal is the status 412 or the code `ObjectLockedByBucketPolicy`. Each other error, also a
   different 409, keeps the file in the outbox for the next upload.
4. When the local copy of the day is gone, the new version does not hold the old one. Then the phone
   forgets the etag, and step 2 follows. If the old version still waits for its upload, it gets its own
   part name and goes to the bucket too.
5. `neverhealth sync` keeps a copy of each part. It merges the part into `raw/<kind>/<key>.json` with
   the rules above, and uploads the result (`remote.py`). It deletes no part.

- R2 must return an ETag for each upload. If it does not, each later version of the day becomes a new
  part, and the app log shows `De opslag gaf geen ETag terug`.
- The phone token needs no new rights, and no other data leaves the phone.
- The state, the logs and the score rows of the app always replace: the newest version counts.
- An older laptop version copies the parts, but it does not merge them. No data is lost: the next sync
  with a new version merges them. Thus update the laptop before the phone.
- An older app version replaces objects without a check, as before.
- Directly after the update from an older app, the open days go to a part one time. This is normal.
- A restore gets the days and the parts from the bucket, and merges them.

### Day totals after a reset

Known limit (open): the day totals hold one count for the full day. After a reset, the band counts
again from 0. The total of the old version stays until the new count is bigger. Then the steps from
before the reset are not in the total. The activity samples keep all steps. A fix: calculate the day
totals from the activity samples.

### Without a laptop

Version 0.20.0. An APK of a release has no settings. The setup wizard then makes them on the phone (`Config.choose`): only the
device ID of the band.

- The step *Find the Loop* shows the Polar devices near the phone and those in the Bluetooth pairings (`FoundBand`). The user
  taps their own Loop, because the Loop of a neighbour can also be near. When the phone is paired with exactly one Loop, the app
  selects it without a question.
- The search stops after 2 minutes. *Search again* starts a new one. When the connection fails, the user can select a
  different Loop.
- There is no storage. The outbox keeps only hashes (`outbox-local/`), no job uploads, and the app makes no diagnostic records.
- The phone has the only copy. Thus the cleanup deletes nothing from the band until the user turns on a backup outside the phone (see
  "Clean the band"). Without it, the band can become full after some weeks.
- *Share the app log* gives the app log of the last two days to an app that the user selects (`LogShare`). It removes the device
  ID, each Bluetooth address and the lines of the live data test.
- The choice never replaces the settings of `phone-setup`. Settings of a later `phone-setup` replace the choice, but Android
  permits this only for an app with the same key. Then only new and changed records go to the bucket.

This part has no test with a real band yet.

### The backup file

Version 0.21.0, for an app without a bucket. The user chooses a place with the file screen of Android, and sets a password. The app keeps one
file there. Thus Google Drive needs no key, no account and no permission in the app.

**Content.** All that only this phone has: the band records with the archive, the body values, the notes and the score rows. The file
never holds a setting, a key or a log. The score rows are necessary, because the phone cannot calculate the rows of old days
again.

**Format** (`BackupFile.kt`). All numbers are big-endian.

| Part | Bytes |
|---|---|
| `NHB1` | 4 |
| Passes and memory in KiB of Argon2id | 4 + 4 |
| Salt | 16 |
| Start of the nonce | 16 |
| Parts of 1 MiB, each with 16 bytes more for the check | the remainder |

- Argon2id makes the key from the password (NFC, UTF-8), with 3 passes and 64 MiB. A reader refuses more than 16 passes or 256 MiB.
- XChaCha20-Poly1305 encrypts each part. The nonce is the start, the number of the part (7 bytes) and 1 for the last part or 0
  for a different one. The header is the additional data. Thus a changed, missing or moved part and an early end give an error.
- The content is a list of entries: the length of the name (2), the name, the length of the data (4), and the data as gzip. An empty
  name ends the list, and then the number of entries follows (4).
- The names are `backup.json` (first; it holds the version of the format), `raw/<kind>/<key>`, `body/<file>`, `notes/<file>` and
  `scores/<file>`. A key can come more than one time, because the archive keeps each version.

**Make a backup** (`Backup.save`). The app makes the new file in its own storage, opens it again and counts the entries. Only then it
writes to the chosen place. After this, it reads the file back and compares all bytes. Only a file that passes this counts as the last
good backup.

- A job runs every 6 hours, and makes a backup when the last one is 20 hours old. For a place that is not on the phone, it waits
  for Wi-Fi, but not longer than 72 hours.
- The app shows one failure only when there is no good backup of the last 72 hours, or when the file is gone.
- The app stores the key in its private storage, next to the data that the key protects. It never stores the password.
- The app refuses a chosen file that has content: it can be the backup of an earlier phone.

**Take in a file** (`Backup.load`). The app copies the full file and opens all of it first. Thus a wrong password or a damaged file
changes nothing. Then each entry goes in:

- A band record merges with the record that is here (`LocalStore.restore`). The record that is here counts as the later read. Older
  days go directly to the archive.
- A change of the body values or of a note comes in when its file name is not there yet.
- A score row comes in when the day has no row, or when the row of the backup knows more nights before it. After this, a read does not
  calculate the rows before the last day of the backup again: the phone has a shorter history. A new method version still
  calculates the days of the local copy again.

**A file from the laptop** (`backup.py`). `uv run neverhealth phone-backup <file>` writes the history of the laptop in the same format.
The app takes it in like each other file. This is optional. The file holds the `ble_*` and `phone_training` records, the score rows,
the notes and the body values. The values of the Polar snapshots become changes of the body values, because this app has no snapshots.
The AccessLink records are not in it: the app cannot read them. Their days are in the score rows, thus in *Trends*. The app and the
laptop read the same two files in `tests/fixtures/backup/`.

**Limits.** The app writes the full file each time. If the phone breaks during the write to the chosen place, that file can be
incomplete. Android gives the job 10 minutes, and this can be too short for a history of some years. Google Drive can give the app a
local copy before the upload is complete. No one used this with a real phone yet.

### Settings

With a laptop, `neverhealth phone-setup` builds the settings into the APK. You type nothing on the phone. The
settings are:

- the R2 endpoint and bucket,
- the phone token (never `storage.key`),
- the public key,
- the device ID of the Loop,
- the physical data for first use after a factory reset (from the last `physical_info` that has all these values),
- the values of Polar that the scores use, each with its start date (see [scores.md](scores.md),
  "The Polar snapshots"),
- the body settings of `neverhealth body` and the changes of the app that are in the bucket, each with its start
  date (see [scores.md](scores.md), "Body settings").

Because the APK holds the phone token, the APK is a secret. Send it only to yourself.

### Diagnostics

The app sends its state and its logs with each sync, also when the sync fails. They go through the
same outbox and encryption as the band data. The kinds are `_phone_state`, `_phone_log` and
`_phone_sdklog`, with the date as key. `neverhealth phone-log` shows them on the laptop. The score
rows go the same route, as `_phone_scores` (see [scores.md](scores.md)). Each change of the body values also goes
this route, as `_phone_body`, and each change of a note, as `_phone_notes`. The logs never hold a body value or the text
of a note. Details:
[android/README.md](../android/README.md), "Diagnostics".

- `Logs.kt` writes one file for each day: the app log and the Polar SDK log. It keeps 14 days. It
  limits the SDK log to 2 MB for each day. At the limit, it deletes the oldest half of the file, thus
  the newest lines stay.
- `Diagnostics.kt` makes the snapshot. The snapshot never holds the R2 token.
- The wizard sends the logs after each connection test, but not more than one time in 2 minutes.

### Laptop

`ble.py` writes the `ble_*` kinds to the existing tables: `sleep`, `sleep_hypnogram`,
`nightly_recharge`, `continuous_hr`, `activity_steps`, `activity_zones`, `daily_activity`,
`skin_temperature`, `body_temperature` and the `exercise*` tables. The new tables `ppi_247` and
`activity_met` hold PPI and MET. The test fixtures in `tests/test_ble.py` are synthetic, with the
shapes of the first real read.

- Training sessions are Polar protobuf files. `ble.py` reads them without Polar code. The field
  numbers come from the generated classes in the SDK.
- `build.py` merges the two sources. The rules are in the comment above `merge_sources`. In short:
  AccessLink first, the band fills the gaps. For the day totals, the later snapshot comes first.
  Time series are the union. The `source` column shows the source of each row.
- `uv run neverhealth compare` shows each field that both sources have, on the same day.

Result of a comparison of one night and two training sessions:

| Data | Result |
|---|---|
| Sleep times, deep sleep, REM, cycles, long interruptions | Equal |
| Light sleep, short interruptions | One epoch of 30 seconds different, at the end of the night |
| Nightly Recharge: HRV, beat-to-beat interval, heart rate, breathing rate | Equal |
| Training: start, duration, calories, average and maximum heart rate, time in each zone | Equal |
| Recharge status (1-6), ANS rate (1-5) | Not checked yet. Polar did not calculate them, because the baseline needs more nights. |
| ANS status of the band | Not the same scale as the ANS charge of AccessLink (±15.7 against ±10). It has its own column: `ans_status`. |
| Calories of the day totals | Not checked yet. The two snapshots were from different times. |

## Next to Polar Flow

The app can operate next to Polar Flow on the same phone.

- The app uses the Bluetooth pairing that Polar Flow made on this phone.
- While Polar Flow is on the phone, the app only reads. It deletes nothing from the band, and it changes
  nothing in Polar Flow.
- While Polar Flow is on the phone, the app does not set the clock of the band.
- Polar Flow deletes data from the band after it reads it. In a test, the heart rate of the band
  started directly after the last AccessLink value, and the activity of earlier days was empty. Thus
  the band and AccessLink fill each other's gaps. The laptop merges them.

> **Warning:** Never unpair the Loop in the Bluetooth settings of Android. Never delete the Loop from
> Polar Flow. If you do, the Loop accepts this phone again only after a factory reset.

## Without Polar Flow

Do these steps only when the app data on the laptop has no errors.

1. Let the band sync with Polar Flow. Then run `uv run neverhealth sync`. All AccessLink data is
   then in `data/raw/` and in R2.
2. Uninstall Polar Flow from the phone.
3. Make sure that the app continues to read the band.

When Polar Flow is not on the phone, the app looks after the band at each read (version 0.5.1):

- It sets the clock of the band.
- It asks the band for the state of its setup. When the setup is not complete, for example after a factory reset,
  the app writes the physical data and the clock again. An unknown state changes nothing.
- It reads the free storage of the band. The Loop tab shows it.

When Polar Flow comes back on the phone, the app only reads again, and the Loop tab shows a warning.

The pairing (version 0.5.2):

- Android keeps the pairing of the Loop. Without Polar Flow, the app does not pair the Loop itself.
  On the first connection to a Loop without a pairing, Android asks the user to pair it. The setup
  step *Find the Loop* tells the user to tap *Pair*.
- When the Loop loses its key for this phone, Android asks again (a notification "pairing
  request"). The SDK can tell when the Loop deleted the pairing. The app then shows this as the
  cause of the failed read.

A read counts as a read only when data came in. When each data type fails, for example because the
connection dropped, the read is a failure. Then the time of the last read on the screens stays the
same.

You can always go back. Reset the band and pair it with Polar Flow again. The data that the app
collected stays in `data/raw/` and in R2.

### Clean the band (version 0.17.0)

Version 0.17.0 was never installed on a phone. Version 0.18.0 is the first version that runs this cleanup.

The band has 15 MB of storage. Without Polar Flow, nothing deletes old data from the band. The app
deletes the 24/7 heart rate and beat-to-beat files (`/U/0/AUTOS/`) of old days. These files fill the
band: approximately 0.5 MB each day. The app never deletes sleep, activity, day totals, Nightly
Recharge, skin temperature or training files.

The rules are in `BandCleanup.kt`. The unit tests are in `BandCleanupTest.kt`. `Loop.kt` has only the
calls of the SDK (`SdkAutoFiles`).

**When.** One time each day, after a read, on the same connection. The app has a bucket, or a backup file outside the phone. Polar Flow is not installed. When no
day is old enough, the app downloads nothing.

**A day can go only when all these conditions are true:**

1. The day is older than today and the 3 days before it.
2. The read before the cleanup had no error and no open day.
3. `retries.json` has no read error for the day, also not one that the app gave up. An error in a 24/7
   file, or in a list of files, has no day. It counts for each day. A kind that stayed empty
   (`leeg/…`) is not a read error.
4. No record of the day or of an earlier day waits for its upload. Without a bucket, see "Without a bucket" below.
5. The phone holds each block of the band, for the heart rate and for the beat-to-beat data: the same start
   time, the same trigger and the same values. The app can also explain each byte of the file. If not, see
   "A day that is different".
6. The battery of the band, measured on this connection, is above 20%.
7. No training runs, the app does not show live data, and no other job waits for the band.

The SDK deletes each day up to and including its date. Thus the app starts with the oldest day, and
the first day that must stay also keeps all days after it. The date in the file counts, not the file
name.

The app downloads and decodes all 24/7 files itself. The SDK read ignores a file name or a block
type that it does not know, but the SDK deletion deletes it. The cleanup stops when:

- the app cannot download or decode one file in full,
- the folder has a file with a different name.

**A day that is different.** The band file and the phone copy can differ: other values, a field that the app
does not know (at any level of the file), a wrong date, or no copy on the phone. The cleanup compares only with
the unpacked copy (`LocalStore`). It does not read the packed history. Thus a day older than 30 days
(`LocalStore.KEEP_DAYS`) counts as a day without a copy, unless the same sync read that day again. For such a
day:

1. The app puts the raw file in the outbox, as the kind `ble_auto_raw`. The key is
   `<date in the file>_<SHA-256 of the file>`. The record holds the exact bytes (base64). It goes to R2
   encrypted, like each other record.
2. The day stays on the band.
3. A later cleanup can delete the day when R2 accepted the record, and the file on the band still has the same
   hash. If the file changed, step 1 starts again.

The app looks at more days than it can delete, so these uploads cost no extra day. The laptop stores a
`ble_auto_raw` record as it is. It does not merge it, and `neverhealth build` does not use it. To read it
later, decode the field `file` as `PbAutomaticSampleSessions`.

This occurs in practice: a file of a band can have some bytes that the stored data does not explain.

**Without a bucket** (`BackupProof.kt`, version 0.21.0). The backup file takes the place of the bucket. Google Drive can give the
app a local copy before its upload is complete. Thus one good backup is no proof. The heart rate record, the beat-to-beat record and,
for a different day, the raw file must each pass these rules:

- The same bytes were in at least 2 good backups at the present place.
- The first of these backups is at least 24 hours old.
- The last good backup is less than 72 hours old.

A backup on the phone itself does not count, because the phone would then have the only copies. The app stores the hashes of the
records in `files/backup_proof.json`. A raw file (`ble_auto_raw`) goes to the days on the phone, and from there to the next backup.

**How many.** One day for each cleanup, until 3 clean results. Then a maximum of 3 days. The band gets
one new day each day. Thus the first 3 cleanups keep the number of days the same, and each later one
makes it 2 days smaller.

**The check.** Before the deletion, the app writes the days, and the hashes of their blocks, to
`files/cleanup.json`. After it, the app downloads all files again:

- Each older day that stays must have the same blocks with the same values.
- Today and yesterday can have new blocks, and more samples at the end of a block. Each block from before
  must still be there.
- The deleted days must be gone.

When a different day changed, the app stops the cleanup on this phone for all time. When only the deleted day
is still there, nothing is lost: the SDK hides its errors. The app tries again on a later day. After 3 such
results, one after the other, it stops. When the connection drops or Android
stops the job, the next read does the check first. It does not delete a second time before that. A
deletion that did not finish is not an error. An app that starts new (no `cleanup.json`) starts with
one day for each cleanup.

**A factory reset of the band while a check is open.** The band says that it has no setup (`isFtuDone` is
`false`). Only a reset does this, and a read error does not give `false`. Then the app forgets the open check.
The app cannot prove a reset when something else did the setup of the band before the next read, for example
Polar Flow. Then the check finds that all days are gone, and the cleanup stops for all time.

**The log.** The lines start with `Opruimen`. The reason why a day stays comes one time each day:
`Opruimen wacht: …`. For a difference, the line names the kind, the start time of the first block, and the
number of samples on the band and on the phone. It never shows the values. A stop is `FOUT bij het opruimen, automatisch opruimen gestopt`, and then
`Automatisch opruimen staat uit` one time each day. The app log also shows the seconds that the
cleanup added to the read.

**The screen.** The Loop tab shows one line when the cleanup stopped, or when the same day stays on the band
after a try on 3 days. A low battery, a training or an open app does not count for the 3 days. When less than
20% of the storage is free, the tab shows a card.

To start a stopped cleanup again: find the cause first. Then a new version of the app must delete
`files/cleanup.json`. There is no button for this.

**Time.** A cleanup downloads all 24/7 files 3 times: the app counts, the SDK deletes, the app counts
again. One download took approximately 5 seconds for each file in a test. Thus the first cleanup
adds approximately 3 minutes to one read each day. Each file that is gone saves approximately 9
seconds of each read in version 0.15.0, because that version downloads all files two times (see "One download
for each 24/7 file"). These are calculations from the log of version 0.15.0, not measurements of this version.

Test before this version (version 0.15.0): passed. It deleted only the oldest day. The heart rate block
counts of the other days did not change. It did not compare the beat-to-beat data.

**Later idea, not used.** The SDK also has `deleteFileOrDirectory`, which deletes one file by its path. Then one
day that must stay does not keep the later days on the band. Nobody tested this function on the Loop, and a
wrong path can delete other data. Test it first, with one file that is in R2 as `ble_auto_raw`.

### One download for each 24/7 file

Finding (SDK log): for each call of the 24/7 heart rate and of the PPI, the SDK downloads all files in
`/U/0/AUTOS/`. Then it discards the dates that the app did not ask for. A full day is approximately 0.4 MB and
takes approximately 6 seconds. With 15 files on the band, the two calls were approximately 90% of a read of
160 seconds. A band with 110 small files needed 13 seconds for one call.

Now the app gets the files itself, with `getFile`. The rules are in `AutoRead.kt`. The unit tests are in
`AutoReadTest.kt`.

1. One download of a file gives the heart rate and the PPI. The app converts the bytes with the same functions of
   the SDK as before (`Polar247HrSamplesData.fromProto` and `fromPbPPiDataSamples`). Thus the records stay the same.
2. The name of a file does not tell its date. `files/auto_files.json` remembers the date in each file, with the size
   and the times of the list. The read leaves a file on the band only when this date is known and is not a date of
   the read. A new or changed file always comes in. When the list gives no time for a file but gives one for other
   files, the read does not trust the date of that file. When no file has a time, only the size shows a change. The
   `Tijden` line then ends with, for example, `15 zonder tijd in de lijst`.
3. The read always downloads the files of its own days. It does not compare them with an earlier version. Thus a
   changed file with an equal size cannot stay hidden.
4. When a day of the read has no file, the read downloads the other files too. For today, it does this one time each
   day, because a band that is off has no file for today. For an earlier day, it does this at each read.
5. The first read after an install, after a lost index, after a reset of the band and after a deletion on the band
   downloads each file one time. The band can use a deleted name again, thus the cleanup clears the index directly
   before each deletion. The setup of a band clears it too.
6. The app stores each file directly after its download. When Android stops the job, only the file in transfer is
   lost. The days of the read stay open.

The read finds errors without the log of the SDK:

- A file that the app cannot decode, or a file that is shorter than the size in the list, is a read error. For a
  short file, the app asks again one time. Two equal answers are correct: then the list counts differently.
- An empty list is a read error when the band had files before.
- A file with an error leaves the index. Thus each read tries it again, and the cleanup waits.
- A lost connection keeps the days open. What came in before it is stored. The newest file comes first.
- An error counts two times in the `Sync vanaf` line, one time for each kind.

**The order of a read.** The newest day comes first in each step:

1. Sleep and Nightly Recharge.
2. The trainings, and then the 24/7 heart rate and the PPI.
3. Activity, day totals and skin temperature. The band writes its last data after the start of the sync. Thus these
   small files come after the large downloads.
4. Sleep and Nightly Recharge of today one more time, when an answer in step 1 was empty or the night had no end or
   no skin temperature. The rules of "Two reads of one day" select the version that stays.

Then the app calculates the scores and plans the read for a missing night, before the cleanup starts. Thus a cleanup of
some minutes does not delay the screen, and a stop in the cleanup does not remove the plan. The time of the last read
is also set at this moment. When Android stops the cleanup, the days stay open, but a job that starts again shortly
after it only uploads. A new read of the same night moves the plan: there is only one.

**The times.** Each read writes one line, for example (invented values): `Tijden (achtergrond): verbinden 4.1 s,
voorbereiden 2.0 s, nacht 0.4 s, trainingen 1.0 s, 24/7 ophalen 6.1 s, 24/7 opslaan 1.4 s, dagbestanden 0.9 s; 1 van
15 24/7-bestanden, 402 kB`. A second request for the night adds `nacht opnieuw`. The lines `Scores bijgewerkt` and `Upload` show their time in milliseconds. `Opruimen` shows
the seconds of the cleanup.

Not tested with a real band yet. The time of a normal read is a calculation: 15 to 25 seconds.

**The connection.** The SDK asks Android for a high connection priority only during the setup of a connection. Then it
asks for the balanced priority. It has no function to change this. The MTU was 498 in the log.

## Sync times

Three users of the data need different times:

| User | When | Age of the data |
|---|---|---|
| Laptop (analysis) | Some times each day, mostly in the morning | Some hours is good |
| Phone screen | When you open the app | Show at once, update in less than 1 minute |
| Training mode | During a training | Live, each second |

Each connection costs battery on the Loop and on the phone. Thus the app reads the band only when it
is necessary, and it reads only the days that can still change. The rules are in `ReadPlan.kt` and
`SyncWorker.kt`. The unit tests are in `ReadPlanTest.kt`.

### When the app reads the band (version 0.6.0)

- Every 2 hours (`SyncWorker.SYNC_HOURS`). This job needs no network. It does not read the band in
  these conditions:
  - A good read is younger than 60 minutes.
  - The Loop is away (see "Presence").
  - The battery of the phone is low: Android does not start the job. The band keeps its data, and the app reads
    it when you open it. A read that runs does not stop when the battery gets low.
- When you open the app or go back to it, if the last read is older than 15 minutes.
- When the Loop comes back after an absence of 10 minutes or more, and no read started in the last
  30 minutes.
- After each training, and when you tap. These reads have no minimum time. During a training, a
  sync only uploads, because the training mode holds the connection to the Loop.
- Two reads never run at the same time. The second job only uploads.
- An app update changes the planned job and keeps its start time.
- Android can delay background work. The companion device association makes the delay shorter.

### When the night is not on the band yet (version 0.6.1)

Finding (SDK log): the band writes the sleep file of a night some time after the wake-up. The delay can
be some seconds or one hour. A read before the band writes the file gets "no such file" for the night.
Without the rules below, the Today screen shows no Sleep until the next read, and does not tell why.

Since version 0.6.1, the app checks the night after each read (`NightWait` in `ReadPlan.kt`):

1. The night is not in yet when all these conditions are true:
   - The local copy has no sleep file for today.
   - The activity classes of today show 60 minutes of sleep or more (`NightWait.MIN_SLEEP_MIN`). A
     short nap or a short wake-up early in the night does not count.
   - The last activity class is not sleep. Thus the user is awake.
2. The wake-up is the end of the last sleep class. A sleep span of less than 10 minutes does not
   count (`NightWait.MIN_SPAN_MIN`). The band can mark approximately the first 6 minutes of a new
   block of activity samples as sleep (see "The cost of a sync for the activity data"). Without this
   rule, each read could move the wake-up, and the wait would not stop.
3. The app plans a read 30 minutes later (`NightWait.RETRY_MIN`). Each read moves the planned read
   to 30 minutes after that read.
4. The app stops the wait 3 hours after the wake-up (`NightWait.WAIT_HOURS`). We think that the band
   then does not make a sleep file for this night.

The planned read does not read the band in these conditions:

- A different read got the night first.
- A good read is younger than 10 minutes.
- The Loop is away (see "Presence"). The return of the Loop starts the next read.
- A training runs.

A failed night read has no retries after 5 and 10 minutes. The next planned read is the retry.

During the wait, the Today screen shows a note under the dials: "The Loop has not finished last
night yet. The app reads it again at 07:10." The app log shows each planned read, for example
`Nacht nog niet op de Loop (wakker om 06:30): opnieuw uitlezen om 07:10`. When the wait stops
without a night, the log shows `Geen nacht van de Loop 3 uur na het wakker worden`.

### The battery of the band (version 0.14.0)

A band with a battery of approximately 5% can stop its measurements. The reads continue without errors,
thus the user sees no fault. The app must give a warning before this occurs.

After each read without a failure, the app examines the battery (`BandBattery.kt`):

- It gives one notification at 20% or less, and one at 10% or less.
- It gives no notification from 22:00 to 08:00. The first read of the day gives it.
- A level ends when the battery is 5% above its limit. Then the app can warn again.
- The notification goes away at the first read after a charge.

### The firmware version of the band (version 0.18.0)

The Loop tab shows the firmware version of the band, and the date on which the app read it. The phone state has
the same data (`status.band_firmware`), thus `neverhealth phone-log` shows it. The app does not ask a server for a
newer version, and it gives no notification.

To examine if the band has the newest version:

1. Open the Loop tab, or run `uv run neverhealth phone-log`. Find the version.
2. Open the release page of Polar: <https://support.polar.com/en/updates>. Select *Polar Loop* in the list of
   products.
3. Find the newest *firmware update* of the Polar Loop. Ignore the versions of the Polar Flow app.
4. Compare the numbers from left to right. The first number that is different tells which version is newer.
   Example: 1.10.0 is newer than 1.9.5.

How the app reads the version (`BandFirmware.kt`):

- The band has a small file with its version: `/DEVICE.BPB`. The update check of the SDK uses the same file and
  the same field (`device_version`). The app gets the file with `getFile`, the function that the cleanup also uses.
- It reads the file one time in each read of the band, after the data and the cleanup. It stops after 5
  seconds. The SDK can then need a maximum of 7 seconds more to end the transfer. The live data and a training
  do not read it.
- It does not read the file when a training, a different read or the live data needs the band. The cleanup has the
  same rule (`BandGate.busy`). The live data runs while the app is open, thus the version comes from a read in the
  background.
- A failure gives one line in the app log: `Firmwareversie van de Loop niet gelezen`. It is not a read error. It
  has no effect on the days of the next read or on the cleanup. The last version stays, with its date.
- When Android stops the job during this file, the data of the read is already complete, and it counts.
- The app uses only the version from the file. It writes no other field, and no error text, to the app log.

A lost connection cannot stop the app through this read. The app does not ask for `FEATURE_DEVICE_INFO`, thus
the SDK does not start its monitors of the device information (see "A crash when the connection drops").
`getFile` starts no monitor. It runs in the coroutine of the read, and the SDK throws the lost connection to its
caller. There, `BandFirmware.read` catches each exception.

#### Why the app does not update the band

The SDK has the function `updateFirmware`. These facts come from the source of SDK 9.0.0 (`BDBleApiImpl.kt` and
`PolarBackupManager.kt`). We did not run the function.

1. It does a factory reset of the band before it writes the firmware. After the reset, a failure can leave a band
   without its settings.
2. It does not check the battery of the band. The band has an error code for a low battery
   (`BATTERY_TOO_LOW`), but an answer to the write comes after the reset.
3. It keeps the backup of the settings only in the memory of the app. When Android stops the app after the reset,
   the backup is lost. The function also continues when it cannot save or restore a file: it only writes a line to
   its log. When it cannot make a folder, the restore stops, and the files after it do not come back.
4. It ignores a lost connection during the write, because the band also disconnects when it starts again. It then
   connects again and reports a successful update. It does not read the version again.

Polar Flow can update the band. Read "Next to Polar Flow" first: Flow deletes data from the band after it reads it.

### Presence

Finding (SDK log): the Loop sends its advertisements with gaps. While the Loop is
near, Android reports "disappeared" and "appeared" approximately every 10 seconds. Before version
0.6.0, each "appeared" event started a sync when the last sync was 30 minutes old. Thus the app read
the band every 30 minutes, not every 2 hours.

Since version 0.6.0:

- Only a return after an absence of 10 minutes or more starts a read (`Presence.AWAY_MIN`).
- While the Loop is away, the periodic job does not read the band. After 12 hours away, it tries
  again. This is for the case that Android stopped the presence events.
- The app keeps the time of the last "appeared" and "disappeared" event. `neverhealth phone-log`
  shows them in the state (`status.presence`).

### Which days a read gets

- A day is final after a read without errors that started 6 hours or more after the end of the day.
  Thus a read gets today, and also yesterday until the first good read after 06:00
  (`ReadPlan.from`).
- After a gap, a read starts at the first day that is not final, at most 60 days back.
- With an empty local copy (new install, cleared app data), a read gets the last 30 days.
- The 24/7 heart rate and the PPI come from one file for each day (see "One download for each 24/7 file").
  The list of trainings comes with one call. The other data types are in a folder for each day on the band.
- The app downloads a training file one time. It downloads the file again only when its size on the
  band changes.

### When a read or an upload fails

- The Loop was not near: no retry. The return of the Loop starts the next read. Before version
  0.6.0, each failure had 3 retries, after 30 seconds, 1 minute and 2 minutes. Thus the app tried to
  read a Loop that was not near many times in one hour.
- The connection dropped, or the Loop was busy: 2 retries, after 5 and 10 minutes.
- The upload failed: the files stay in the outbox, and a separate upload job waits for a network.
  It tries up to 8 times. It waits 1 minute the first time, and two times longer each next time. It
  never reads the band.

### A job that Android stops again and again

Finding (app log and the source of WorkManager 2.10.0 and Android 17): the periodic job can start
thousands of times in some minutes. Each start stops before it reads the band. The loop needs three conditions at the same
time:

1. The job has the constraint "battery not low", and it runs in the foreground (`setForeground`). For a foreground
   job, WorkManager examines the constraints itself (`SystemForegroundDispatcher`).
2. Android and WorkManager do not agree about "low". WorkManager wants more than 15% when it starts to examine
   the battery, also on a charger (`BatteryNotLowTracker`). Android sets "low" at 20% without a charger, and "not
   low" at 25%. But when the phone starts on a charger, Android says "not low" at each level (`BatteryService`,
   `JobSchedulerService`). Thus Android starts the job, WorkManager stops it, and Android starts it again.
3. The last run of the job is hours ago. After a stop, WorkManager waits 5 minutes, then 10, up to 5 hours. But it
   counts this time from the end of the last run, not from the stop (`WorkSpec.calculateNextRunTime`). After more
   than 5 hours without a run, there is no wait.

A phone that was off for hours with an empty battery can give the three conditions when it starts on a charger. The
database of WorkManager holds the job, thus a restart of the app does not end the loop. `SyncLoopTest.kt` makes the
loop with the real WorkManager.

The rules since then (`SyncWorker.kt`, `JobGuard.kt`):

- The periodic job and the night job keep the constraint, but they do not read. They start a second job without a
  constraint (`periodic-read`, `night-read`), and that job reads in the foreground. Never give a job that calls
  `setForeground` a constraint. An upload has a constraint (network), thus it does not run in the foreground.
- A stored job of an older version does the same after the update. Its loop ends at its first start.
- Safety limit for a cause that we do not know: after 5 starts without a normal end in 10 minutes, the next start of
  that kind of job does nothing. It plans the same job 10 minutes later (`<kind>-later`). It makes no day final, thus
  no read is lost. The count is on the disk, thus a restart of the app keeps it.
  - A stop by Android and the end of the process are not normal ends. A result of the job is a normal end, also a
    failure or a retry, and it clears the count. A result that comes after a stop does not clear it.
  - A new job from the user, the return of the band or the end of a training (`now`, `forced`) always reads. WorkManager
    can repeat such a job by itself after a stop, and only these repeats have the limit.
- The line `Uitlezen gestopt` shows the kind of job, the stop code of Android, the battery of the phone, the charger,
  and the minutes since the phone started. Code 5 is "battery not low". The state holds the same battery data
  (`phone`).
- The app log writes a repeated line 5 times. After that, it writes only number 10, 100, 1000 and so on, with the
  count. A line without a repeat in 10 minutes starts again. The numbers in `Uitlezen gestopt` do not make it a new
  line. The log never hides a line that the Loop screen uses (`Sync vanaf`, `Uitlezen mislukt`).
- For a frozen app (ANR), the state holds the stack of the main thread (`exits`, `main_thread`). It has only names
  from the code.

### Hidden read errors (version 0.16.0)

The Polar SDK 9.0.0 hides errors. When the read of a file fails, the SDK writes a line to its log and
returns an empty or partial result (see the source of the SDK). This applies to sleep, Nightly
Recharge, activity, day totals, skin temperature and the files of a training. The app gets the 24/7 files itself
and finds their errors without the log (see "One download for each 24/7 file"). Before version 0.16.0, such a day became final, and a training without samples stayed so.

The rules are in `BandRead.kt`. The unit tests are in `BandReadTest.kt` and `BandDaysTest.kt`.

1. The app reads the SDK log lines of each call (`SdkFaults`). `NO_SUCH_FILE_OR_DIRECTORY` is a normal
   answer: the band has no such file. Each other failure is a read error, and the day stays open.
2. The band gives a list of the files of each training, with their sizes. A training is complete when
   each file with a size is in the result, and it has its two summary files. An incomplete training is
   a read error. The app does not store it and reads it again. The app also reads a stored training
   again when it is incomplete and its day is still open.
3. A training without a samples file on the band is complete. The log shows one time:
   `geen hartslagmetingen op de Loop voor deze training`.
4. One bad file does not hold the days open for all time. The app stops after 3 failures or more in 24
   hours or more. The log then shows `opgegeven na herhaalde leesfouten`. The app stores the part of
   the training that it has. A failure without a connection does not count. For a 24/7 file, the app
   counts by the path of the file. After a good read of the file, the count starts again.
5. A finished day can be empty without an error. When the heart rate covers 6 different hours or more,
   the user wore the band. Then the app expects activity, day totals and skin temperature. It expects
   sleep when the activity shows 60 minutes of sleep or more. It expects a Nightly Recharge after a
   night of 4 hours or more. The log names each empty kind: `leeg, maar de Loop heeft hartslag van …`.
   A day of the last 2 days stays open for approximately 6 hours more. The screens show nothing.
6. A day without the band gives no line and no more reads.

The counts are in `files/retries.json`. The SDK log text belongs to version 9.0.0. After an SDK update,
examine the text again (`SdkFaults`). SDK 9.1.0 has `getSleepResults`, which gives the cause.

### Too little memory, or a disk error

A record can be 10 to 20 MB. When the app has too little memory to read its own copy, the copy is not absent and
not damaged. The same applies when the storage of the phone gives an error. Without a special rule, a shorter new read
could replace a full day. The code is in `Memory.kt`. The unit tests are in `NoMemoryTest.kt`.

1. Too little memory (`NoMemory`) or a disk error (`DiskError`) is an error of that day. The file on the phone does not change.
   The day stays open, and the next read gets it again. The other days go on.
2. A damaged file keeps its own rule: it goes to the archive, and the new read takes its place.
   An error in the content of a file (no correct JSON, a file that ends too early, a bad gzip) means "damaged". Each other
   read error is a disk error.
3. The merge of two reads (`BandMerge.kt`) hides each error and then keeps the larger one. Thus `MergeCheck.kt` calculates
   the correct result by itself. When the merge gave a different one, the day is an error. This applies to the sample
   series, the sleep, the day totals, the skin temperature and the nightly recharge. A training needs no
   check: its rule is "the larger one".
4. A score row that cannot be calculated for this reason does not change. This also applies to a row that the app cannot
   write. The other rows go on, and the days stay open. The app log shows `Scores berekenen mislukt: ScoresOpen`.
5. A damaged file in the outbox stays there when the copy of the phone is not readable for this reason. The next
   upload tries again, and the other files go up.
6. A training that does not fit in the memory (`Pb.kt`) is an error, and not a training without a heart rate.
7. The state of the cleanup (`CleanupState`) stops the cleanup for good only when its file is damaged. When the app
   cannot read it for this reason, the cleanup waits for the next read.

The same applies to the body values that the user gave in the app (`BodyStore.kt`). When the app cannot read one of them,
it does not mark the file as damaged and it does not calculate a score without it. The sync tries again, and the screen
stays or tries again. Only a training starts without these values: the recording is more important than the zones.

The app writes a score row in the same way as a record: a new file, `fsync`, the new name, and `fsync` of the folder. Thus
an error or a power loss never leaves half a row.

A journal of a training (`Journal.kt`) is the only copy of that training. The app deletes it only after the save. When the
app cannot read or save it, the journal stays, and the next start of the app tries again. A new training first gives an old
journal a different name.

### A crash when the connection drops (version 0.16.0)

Version 0.13.1 could stop with an uncaught `BleDisconnected`. The cause is in the SDK. After each
connection, the SDK starts coroutines that watch the device information and the battery
of the band. When the connection drops before they listen, they throw this exception. Nothing in the SDK
catches it, and our code cannot catch it.

- The app no longer asks for the device information (`FEATURE_DEVICE_INFO`). It never used it. The
  crash came from this part.
- The battery part of the SDK has the same fault, and the app needs the battery. Thus the app accepts
  exactly this exception from exactly this place in the SDK (`SdkCrash.kt`). It writes a line to the app
  log. Each other uncaught exception stops the app as before.
- The read itself gets its own error from the SDK, and ends as a normal lost connection.

### The laptop side

- `neverhealth sync` shows when the phone last read the Loop, and when its last message arrived. It
  shows a warning when the last read is older than 6 hours.
- Each write of the laptop to the bucket has a condition. It replaces only the object version that
  the laptop read (`If-Match`), and it makes only objects that do not exist (`If-None-Match`). When
  the phone uploaded a new version in between, R2 refuses the write. The next sync merges the new
  version. Without this rule, the laptop could overwrite a phone upload that it never saw.
- A damaged object stops only its own file. `neverhealth sync` names it. The sync never replaces an
  object that it cannot decrypt, because the cause can be a wrong key: check `storage.key` with a
  different object, and only then replace the object by hand.
- When the bucket refuses one file (for example `403 AccessDenied`), the sync names the file and
  continues. When it refuses the first 5 files and accepts none, the sync stops with one message about
  the token.
- The sync never uploads a damaged file (`remote.damage`): an empty file, half a JSON file, half a
  line in `notes.txt`, or a changed FIT file. It puts the good version of the bucket back. It moves
  the damaged file to `data/damaged/` and names it: `Beschadigd bestand, niet geüpload`.
- When a record of the phone changed on the laptop, the sync merges it with the object before it replaces the
  object (`records.py`).
- `scripts/install-timer.sh` runs `neverhealth sync` every 4 hours.

### Bucket locks

Bucket lock rules are optional. Use them when you no longer have a Polar account: then the AccessLink
data has no other source. Lock rules without an end date on these prefixes protect it:

`raw/activities/`, `raw/cardio_load/`, `raw/continuous_hr/`, `raw/exercise_fit/`, `raw/exercises/`,
`raw/nightly_recharge/`, `raw/physical_info/` and `raw/sleep/`.

- R2 refuses each change and each deletion of an object with one of these names. It accepts a new
  object. A download is always possible, thus a restore works.
- R2 answers with the code `ObjectLockedByBucketPolicy`, also when the condition of the write fails.
  `neverhealth sync` then shows `Vergrendeld in de opslag` and continues with the other files.
- Never add a lock on the `ble_*` and `phone_*` kinds. The laptop must merge these records.

The effect of the locks on `neverhealth sync --polar`:

- New days and new trainings go to the bucket.
- When Polar changes a day that is in the bucket, the new version stays only on this laptop. Each
  sync shows the message again. A different machine and a restore get the old version.
- To let the bucket accept the change, delete the lock rule of that kind in the Cloudflare dashboard:
  R2 → the bucket → *Settings* → *Bucket lock rules*. The user decides this.

### The cost of a sync for the activity data

Each sync has a cost for the activity data of the band (finding in the SDK log, not checked yet):

- After each sync, the band starts a new block of activity samples.
- The first activity class of each block is `SLEEP`. The band changes the class only after
  approximately 6 minutes.
- A sync every 2 to 6 minutes thus makes the band classify most of the day as sleep. Its own daily
  summary then gives many hours of sleep and almost no light activity.
- With so many syncs, the band can also give no sleep result for the night. A possible cause is that
  the band does not detect the end of the night.

Next step: compare the block starts with the sync times in the app log, after some days with the
new limits. If each sync still costs approximately 6 minutes of `SLEEP`, test a sync without
`sendInitializationAndStartSyncNotifications`.

For the newest data on the laptop: open the app, wait 1 minute, then run `uv run neverhealth sync`.

## Phone screen

Decisions:

- The app keeps all band data in its private storage. The screens use the last 30 days. Older days are
  packed. The data is also in R2 and on the laptop.
- When you open the app, it shows the local data at once. Then it syncs in the background. The data
  of today comes first. The screen updates when new data arrives.
- The phone calculates the scores (see "Where the scores come from").

### The screen (version 0.4.0)

Each sync writes each band record to two locations: the outbox (for R2) and the local copy in the
private storage of the app (`files/local/<kind>/<key>.json`). After each sync, the app packs local
records that are older than 30 days and keeps them (`files/archive`). Before version 0.19.0, it deleted
them. If the local copy is empty, the next sync reads the last 7 days of the band. This occurs at the
first start and after an update from version 0.2.

The home screen has these parts since version 0.4.0. The text is in English.

- **Top bar**: the date, and the time of the last read with a colored dot. The dot is amber when the
  app needs help or did not read the band for 6 hours.
- **Date strip**: the last 7 days. Each day shows three small bars: Sleep, Readiness and Load. A tap
  on a day shows that day.
- **Dials**: Sleep, Readiness and Load from the score rows (see [scores.md](scores.md)). The thin
  outer arc is the normal range of the score. Until 14 nights have HRV, Readiness shows "n/14".
- **Night values**: five gauges, HRV, RHR, RESP, SKIN and SLEEP. The light band is the normal range
  of the previous 28 nights. The value is amber when it is outside the range. SKIN shows the
  difference with the normal value. The floors of the spread are the same as in `flags.py`.
- **Energy** (version 0.7.0 to 0.8.0): the Energy of the current minute, and its curve from the wake-up. Four
  parts: reservoir, body clock, waking up and physical load. Under the parts: the lowest Energy of the
  day so far, and the minutes with a raised heart rate at rest. The physical load shows "–" until the
  app has a daytime resting heart rate. For a different day, the card shows the last awake minute.
  Without a night on the date, the card does not show.
- **Day**: steps, active time, the heart rate of the day (5-minute means), and a lane with the sleep
  and the trainings.

The button *Fix* shows only when Bluetooth is off or not allowed.

Version 0.5.0 adds the detail screens and the bottom menu.
Version 0.5.2 gives the setup steps English text and makes them work without Polar Flow (see
[android/README.md](../android/README.md), "Install and configure").

- **Details**: a tap on a dial opens its detail screen. Each screen shows its score with the parts or
  inputs of the calculation (see [scores.md](scores.md)), and the last 30 days.
  - Sleep: the sleep stages, and the four parts with their weights.
  - Readiness: the heart rate through the night against the normal band, and the four inputs with
    their points. The band data has one HRV value for each night, thus there is no HRV curve.
  - Load: the Load through the day, the time in the heart rate zones, and the part of each training.
    Since version 0.11.0, the Load comes from the MET of the band (see the paragraph of version
    0.11.0).
- **Trends**: Sleep, Readiness, Load, HRV and RHR for a week, a month (days) or 6 months (weeks).
  The data comes from the score rows, thus the trends go back further than 30 days. The card *Unusual periods* at the
  end opens the periods and their notes ([scores.md](scores.md), "Unusual periods").
- **Loop**: the band, the battery, the reads of today, where the data goes, the upload queue and
  Polar Flow.

Version 0.6.0 adds the tab *Training* (see "Training mode").

Version 0.9.0 makes the scores easier to read. The rules are in
[scores.md](scores.md), "Words on the screen".

- **Dials**: each dial shows a word under its name, for example "Normal" or "Hard day". The value arc
  of Readiness starts at the top of the dial, at the normal of the user.
- **Energy card**: the card shows only the value, its word and the curve. The four parts and the notes
  moved to the Energy screen. A tap on the card opens the Energy screen.
- **Energy screen**: the value of the current minute, the lowest value of the day, the time of the
  wake-up, the curve with the limits of the words (90 and 77), the four parts with their meaning, the
  formula, and Energy 2 hours after the wake-up for the last 30 days.
- **Details**: each detail screen shows the word and the reason under the dial.

Version 0.10.0 calculates with method version 3. The method is in
[scores.md](scores.md), the research in [recharge-research.md](recharge-research.md).

- **Readiness**: the dial shows "n/3" until 3 earlier nights have an HRV value. With 3 to 13 nights,
  the dial shows an early score from HRV and RHR, with the word "early" under the value. From 14
  nights, the score is complete.
- **Energy**: the value is a battery in percent. 100% is fully rested, 0% is equal to 21 hours awake.
  The words change to 67% and 23%. A night with body signals below the normal fills the reservoir
  more slowly. The Energy screen then shows the speed of the fill, and the formula shows the
  alertness E and the step to the battery.

Version 0.11.0 calculates with method version 4. The method is in
[scores.md](scores.md), the research in [battery-load-research.md](battery-load-research.md).

- **Energy card**: a battery with 5 bars, the percent and the word. Each bar is 20%. With 1 bar or
  none, the bars and the word "Low" are amber: consider going to bed.
- **Energy**: the battery is the reservoir minus the physical load. It has no body clock and no
  inertia, thus it goes down during the whole day. The value in the score row and in the 30 days is
  the battery at the wake-up.
- **Energy screen**: the battery, two parts (reservoir and physical load) and the formula. The curve
  shows dashed lines at 60% and 20%, the limits of the words.
- **Load**: the activity of the whole day from the MET of the band, also without a training. A heart
  rate above the raised limit counts as an effort, also when the band measures little movement. The
  words are "Light day" (less than 50), "Active day" (50 to 70) and "Hard day" (71 or more). They do
  not need 14 days of history.
- **Load screen**: the MET-hours above rest and the part from a raised heart rate, the Load through
  the day with dashed lines at 50 and 71, the heart rate zones, and the Load of each training.
- The app gets the VO2max from the settings of the band.

Version 0.12.0 calculates with method version 5. The method is in [scores.md](scores.md), the research
in [settle-research.md](settle-research.md).

- **Sleep**: a fifth part, Settle: the time until the night heart rate settles. The word "Slow to
  settle" names it. The Sleep screen shows the part with the text "calm after 3:15".
- **Energy**: the minutes asleep before the heart rate settles fill the reservoir at half speed. The
  Energy screen shows the time of the settle point, for example "Half speed until 01:45, then 79%".
- **Readiness**: an early score uses only the published spread. One unusual night cannot make the
  normal range wide.

Version 0.13.0 adds method version 6: the stress while still. See
[scores.md](scores.md), "Stress while still".

- **Energy screen**: a card "Stress while still" under the parts of Energy, with the stress minutes
  and their part of the still time. Amber marks on the curve show the stress periods. The value is
  information only. Stress itself does not drain the battery. A clearly raised heart rate can.
- The app reads the beat-to-beat record (`ble_ppi247`, 10 to 20 MB each day) as a stream. It keeps
  the still periods of each date in the score row. Thus each update reads only the records of the
  dates that change.

Method version 7 adds one sentence to the formula on the Energy screen. It
tells when the charge stops. In Energy, a wake period of 60 seconds
or less does not start the 5 minute delay of the reservoir fill again. See [scores.md](scores.md),
"Short wake periods". After the update, the app calculates the score rows of the local copy again
(up to 31 days). Sleep, Readiness and Load do not use this rule.

Version 0.13.1 changes no screen and no score.

- When Android stops a sync job, the read stops at once. Android stops a job, for example, when the
  phone battery gets low, or when the sync after a training replaces a job that runs. Before this
  version, the read continued with each day and counted each day as an error. Then the screen showed
  a wrong cause, and the next job only uploaded. The app log now shows `Uitlezen gestopt: Android
  beëindigde de taak`. The next job reads the open days again.
- A failure that the app does not know shows on the screen as "an unexpected error". Before this
  version, the screen showed the Dutch text of the app log.

Version 0.17.0 adds the automatic cleanup of the band. It was never installed on a phone.

Version 0.18.0 changes no score. It has these changes:

- The Energy screen shows what used the battery, and compares the day with your earlier days. See "The split of
  the battery" and "The headline".
- A past day on the Energy screen and on the Today screen ends before the sleep of the next night. A past day
  without data after the wake-up has no battery value.
- The Loop tab shows the firmware version of the band. See "The firmware version of the band".
- A normal read is much shorter: the app downloads each 24/7 file one time, and only the files of the days that it
  reads. The scores come before the cleanup. See "One download for each 24/7 file".
- A job that Android stops does not start again in a loop. See "A job that Android stops again and again".
- It also contains the automatic cleanup of version 0.17.0. Thus the first read after the update can delete old
  24/7 files from the band, when all conditions are true. See "Clean the band".

Version 0.18.1 changes no score. The Sleep screen and the Readiness screen show the real share of each part in the
score: the weight divided by the sum of the weights used. The percents have the sum 100. A part that the score does not
use shows "–". Before this version, the five parts of Sleep showed their weights, with the sum 120%, and an early
Readiness showed 50% and 25% for its two inputs.

### The split of the battery

The Energy screen answers the question "What used my battery today?". The battery stays the battery of
[scores.md](scores.md), "Energy". The split adds no rule and no constant.

The card "What used your battery today" goes from the start value to the present value:

| Row | Calculation, in points of the battery (100 points are 30% of the reservoir) |
|---|---|
| Start | The battery at the wake-up, as `energy` in the score row |
| Time awake | The change of the reservoir in the minutes awake since the wake-up |
| Asleep again | The change of the reservoir in the minutes asleep since the wake-up. The row shows only for today, when the next night is already known. |
| Movement | D × L, with the MET as the effort of each sample |
| Raised heart rate | The remaining part of D × L. The heart rate can only make an effort larger (scores.md, "Load", step 4). |
| Now | The battery of this minute. For a past date: of the last awake minute before the sleep of the next night. |

Example with invented values: start 77%, time awake −53, movement −11, raised heart rate −6, now 7%.

Rules:

1. The rows add up on the screen. The start and the present value have the usual rounding. The parts get
   whole points with the largest remainder method. Thus each part is less than 1 point from its exact
   value.
2. The sum can be less than 0. Then the last row shows 0% and gives the sum. The bars then show the part
   below 0% in amber. A start value below 0 shows with its sign.
3. A part with a missing input shows "–". The battery does not count it. Without VO2max or MET samples,
   the two effort parts are not known. Without a daytime resting heart rate, only the raised heart rate
   is not known.
4. When the last movement sample is more than 30 minutes old, the card gives its time. The time awake
   continues without a read, but the effort does not.
5. Without a night on the date, there is no battery and no split. This is also the state before the first
   read of the day. The screen tells why.
6. When the last heart rate sample of a past day is before the wake-up, the day has no battery and no split.
   The band was off, or its battery was empty. The Energy screen and the Today screen then show "No data from
   the Loop for this day after you woke up."

### The headline

The headline of the split tells what is unusual on this day, against the own earlier days. It is not a
score. It uses the rule of [scores.md](scores.md), "The personal normal".

1. Three values count: the start value, the points that the movement used, and the points that the raised
   heart rate used. The time awake does not count, because it uses the same points on each day at the
   same time after the wake-up.
2. The app compares the movement and the raised heart rate at the same number of minutes after the
   wake-up. For today, this is the time of the last read. An earlier day that ended before that number of
   minutes counts with its value at the end of its date.
3. The earlier days are the 28 days before the date. Each value needs 14 earlier days.
4. The normal range is the median ± 2 × spread. The spread is at least 2 points, as for the arc of a
   score. Thus a difference of 4 points or less is never unusual.
5. A value is unusual only when it is outside the normal range **and** rare. Rare: at most 10% of all days
   have an equal or more extreme value in the same direction. The day itself is one of these days, thus the
   test is (n + 1) / (days + 1) ≤ 10%, with n the number of such earlier days:

   | Earlier days | Permitted equal or more extreme earlier days |
   |---|---|
   | 14 to 18 | 0 |
   | 19 to 28 | 1 |

   The comparison of rule 5 uses whole points, as on the screen. An equal value is a tie, and it counts as
   an earlier day that is as extreme. The reason for this rule: a person who trains 1 to 3 times each week
   has a median near 0, thus each training is outside the range. With this rule, only the largest trainings
   are unusual. The 10% has no source. It is a reading aid.
6. A value counts only when its inputs are known. For the movement and the raised heart rate, the samples
   must cover 90% of the time since the wake-up. A MET sample covers at most 60 seconds and a heart rate
   sample at most 10 minutes, as in the calculation. The 90% has no source. It is a reading aid.
7. The start value of the first night of a run does not count, because the battery then always starts
   full.

| Case | Headline | Line under it |
|---|---|---|
| One or more values are unusual | The value with the largest distance from its median, in points. For example "Movement used more than usual" or "Started lower than usual" | The median of each unusual value |
| The three values are known, and none is unusual | "A usual day so far", or "A usual day" for a past date | The number of earlier days |
| No unusual value, and a value has fewer than 14 earlier days | Neutral, for example "77% at the start, 7% now" | The number of complete days up to now |
| No unusual value, and a value of the date itself is not known | Neutral | The start is not measured, or a part of this day is not known |

The comparison is in `EnergyUsual.kt`. It reads the earlier days from the local copy, without the curve of
the reservoir. The screen does not wait for it. It shows the neutral headline until the comparison is
ready.

### The start value and the method

For a past day, the number, the dot of the graph, the last row of the split and the lowest value all end at
the last awake minute before the sleep of the next night. The stored `energy_low` (scores.md, "The values in
the score row") stays the lowest value of all awake minutes of the date, also of the wake moments after the
start of the next night. Thus the lowest value on the screen can be higher than `energy_low`. It is never
lower. The two values are different only when the user is awake or makes an effort after the start of the next
night and before midnight, before the sleep charges more than this uses. Each hour awake uses 3.5 points. An
effort uses more.

The card "Why it started at …" gives facts of the last night: the time asleep and the sleep need, the
number of wake moments longer than 1 minute, the time of the settle point, and the fill factor q. When the
heart rate did not settle in the night, the card tells that. It gives no points for them, because they depend on each
other: q and the half speed multiply each other, they apply only to minutes asleep, and an emptier
reservoir fills faster. The nights and days before also have an effect. The first night of a run always
starts with a full reservoir. Then the card tells only that.

The text under the word tells that the app calculates the battery, and that the battery does not know how
the user feels. The part "How the battery is calculated" is closed. A tap opens the full method with the
inputs: the formula, the scale, the reservoir, the charge, the physical load, the raised heart rate, and
what is provisional.

The split is only in `EnergySplit.kt`. The laptop does not calculate it, because no laptop screen shows
it.

### The data of the screen

| Value on the screen | Kind |
|---|---|
| Sleep time, sleep stages, skin temperature | `ble_sleep` |
| HRV, heart rate and breathing rate of the night | `ble_nightly_recharge` |
| Heart rate curve | `ble_hr247`, and the heart rate samples of `ble_training` |
| Activity class, steps in each 15 minutes | `ble_activity_samples` |
| Steps, active time | `ble_daily_summary` |
| Sleep, Readiness and Load | The score rows in `files/scores/` |
| Stress while still | `ble_ppi247`, and the still periods in the score rows |
| Trainings | `ble_training`, and `phone_training` when the band has no file for that time |

While Polar Flow is on the phone, Flow deletes data from the band after it reads it. Then the phone
screen has gaps, mostly in the heart rate curve. The screen shows a note about this. On the laptop,
AccessLink fills the gaps.

Code, in `android/app/src/main/java/nl/neverhealth/loop/`:

| File | Content |
|---|---|
| `Local.kt` | The local copy: the last 30 days, and older days through `Archive.kt` |
| `Archive.kt` | The packed history of the older days |
| `Memory.kt` | Too little memory for a record is an error of that day |
| `Pb.kt` | A small protobuf decoder for the training files. The app does not use the Polar SDK classes for this, so the unit tests can run on the laptop. |
| `Days.kt` | Makes the night and the day from the local copy. Calculates the normal range. |
| `Scores.kt` | The formulas of the scores. A copy of `scores.py` on the laptop. See [scores.md](scores.md). |
| `Energy.kt` | Energy. A copy of `energy.py` on the laptop. See [scores.md](scores.md), "Energy". |
| `EnergySplit.kt` | The split of the battery for the Energy screen, without SDK classes |
| `EnergyUsual.kt` | The headline of the split: the day against the own earlier days |
| `Stress.kt` | The stress while still. A copy of `stress.py` on the laptop. |
| `ScoreRows.kt` | Makes the score rows from the local copy and keeps them in `files/scores/<date>.json` |
| `TodayScreen.kt` | The home screen and the colors of the redesign |
| `DetailScreens.kt` | The detail screens of Sleep, Readiness, Load and Energy |
| `TabScreens.kt` | The bottom menu, Trends and Loop |
| `Periods.kt`, `PeriodsScreen.kt`, `NoteStore.kt` | The unusual periods, their screen and their notes |
| `TrainingMode.kt` | The training mode without Android classes: zones, the recording each second, the record |
| `TrainingService.kt` | The foreground service of a training: the band, GPS, barometer and notification |
| `TrainingScreens.kt` | The tab *Training* and the live screens |
| `SetupScreens.kt` | The setup steps. `MainActivity.kt` runs the steps, this file shows them. |
| `Theme.kt` | The Material theme of the app |
| `BandRead.kt` | Stores the results of a read and finds the errors that the SDK hides, without SDK classes |
| `BandCleanup.kt` | The cleanup of the band: the rules, the check after it and its state, without SDK classes |
| `BandBattery.kt` | The rules for the battery warning, without Android classes |

To see the screens without a phone, see [android/README.md](../android/README.md), "Screen images".

## Training mode

A training always starts in the app. The tab *Training* shows the zones and two buttons:

- **Ride**: a bike ride. The phone measures the speed with GPS.
- **Workout**: heart rate only. GPS stays off.

### The screens

- The live screen shows the heart rate, the zone (in color), the time in each zone, the elapsed
  time and the average. The screen stays on. With the screen off, the training continues and the
  notification shows the heart rate, the speed and the distance.
- Ride: the top half shows the heart rate dial. The bottom half shows the
  speed in km/h, at the same size. Under them are the distance, the average speed, the average heart
  rate and the time in each zone.
- Workout: the screen shows the heart rate dial, the average and the maximum, the time
  in each zone and the heart rate of the last 5 minutes.
- Stop needs two taps. The first tap changes the button to *Tap again to stop*. After 3 seconds
  without a second tap, the button changes back. Thus a bump on the handlebar does not stop a ride.
- While the Loop connects, the dial shows "Connecting to the Loop". While GPS has no fix, the speed
  shows "searching GPS".
- Back puts the app in the background. The training continues.

### Zones

Zones use the heart rate reserve (Karvonen): limit = rest + p × (maximum − rest), with p = 50, 60,
70, 80 and 90 %.

- Rest and maximum come from the newest score row. Thus they are the same values as the Load,
  including a maximum that rose after a training (see [scores.md](scores.md), "Load").
- Without a score row, they come from the physical data. Without physical data, the start values
  are maximum 190 and rest 60.
- The zones do not change during a training.

### The band

- The app reads the heart rate with `startHrStreaming` of the SDK (heart rate and RR intervals).
- The app also starts an exercise on the band (`startExercise`, profile `CYCLING` for a ride). Then
  the band records its own training file. The SDK looks for the sport profile in the files of the
  band. If the band does not accept the start, the app log shows it. Then the recording of the phone
  is the only record of the training.
- The band accepts one connection at a time. During a training, the training mode holds the
  connection, and the normal sync only uploads. After the training, the app syncs.
- When the connection drops, the SDK connects again, and the heart rate stream starts again.
- At the stop, the app stops the stream and the exercise, and disconnects. If the exercise does
  not stop (for example, the band is out of range), the next sync stops it. The band does not sync
  while an exercise runs.

### GPS: speed and distance only

Decision: the app keeps the speed and the distance. It never keeps a position.

- The app uses the GPS provider of Android (`LocationManager`), one fix each second. It does not
  use Google Play Services.
- The app reads only the speed of each fix. GPS measures this speed from the Doppler shift. The app
  does not write a position to the storage, to the journal or to R2.
- Distance: the mean speed of two fixes × the time between them. A gap of more than 10 seconds adds
  no distance (tunnel, lost fix).
- A speed below 2.5 km/h counts as 0. This is GPS noise when you stand still.
- The app ignores a fix with a speed accuracy worse than 2 m/s.
- Moving time: the seconds with a speed of 3 km/h or more. Average speed: the mean speed of the
  moving seconds.
- Climb: from the barometer of the phone. A rise counts from the lowest point before it, when it is
  more than 3 m. Then each new high counts, until a descent of more than 3 m.
- Without location permission, or with location off, a ride records the heart rate but no speed.
  The screen then shows "location is off or not allowed".

### The record

At the stop, the app writes one record of kind `phone_training`. The key is the start time, for
example `2026-11-10T18-00-00`. The record goes to the local copy and, encrypted, to R2.

| Field | Content |
|---|---|
| `sport` | `ride` or `workout` |
| `start`, `end`, `duration_s` | Local wall-clock time |
| `band_exercise` | True when the band started its own training file |
| `zones` | `rest`, `max` and `from_bpm` (the first bpm of Z1 to Z5) |
| `hr_avg`, `hr_max`, `zone_s` | The heart rate totals, and the seconds in Z1 to Z5 |
| `distance_m`, `moving_s`, `speed_avg_kmh`, `speed_max_kmh`, `climb_m` | Ride only |
| `interval_s`, `hr` | One heart rate each second. Null when the band gave none in the last 5 seconds. |
| `speed_kmh`, `distance_cum_m` | Ride only: the speed and the distance up to that second, each second |
| `rr_ms` | The RR intervals from the band, in ms. The heart rate service of the Loop gives none. |
| `placement` | `wrist` or `upper_arm` (version 0.8.0) |
| `skin_c` | The live skin temperature of each second, in °C. Null when none came in the last 10 s. Only when the stream gave values (version 0.8.0). |
| `ppi` | Each PPI beat: `t_ms` (the time of the beat, ms after the start), `ms`, `error_ms`, `blocker` and `contact` (1 or 0). Only when the stream gave beats (version 0.8.0). |

During the training, the app writes each second to a journal in its private storage
(`files/training/active.jsonl`). If Android stops the app during a training, the next start of the
app makes the record from the journal.

### Scores and the laptop

- When a training file of the band overlaps the recording of the phone, the band file is the
  training. The recording only adds the speed, the distance, the skin temperature, the PPI and the
  placement.
- Without a band file, the recording is the training, with its own heart rate.
- The phone (`Days.trainingsOf`) and the laptop (`ble.py`) use the same rule. Thus the Load is the
  same on the two sides.
- On the laptop, a recording without a band file is an exercise with the ID `phone-<start>` and the
  source `phone`. The speed and the distance are in `exercise_samples` (sample types 1 and 10).
- Since version 0.8.0, `exercise_samples` also holds the skin temperature (sample type 12) and the
  PPI: the interval (13), the error estimate (14) and the blocker bit (15). These types come only
  from the phone. The column `placement` of `exercises` holds `wrist` or `upper_arm`.

### First ride: what to check

1. Run `uv run neverhealth phone-log`.
2. Find the line "Training gestart op de Loop" or "Training op de Loop starten mislukt". This tells
   if the band accepts `startExercise`.
3. After the sync, make sure that a `ble_training` record exists for the time of the ride.
4. Compare the distance with a known route.

## Live data

Version 0.8.0 has the live data on the Today screen and in a training. The requirements:

1. During a ride, the user can wear the Loop in an armband on the upper arm. The Loop stays the only
   sensor. The app connects to no other device.
2. The Today screen shows the live heart rate while the app is open. The live screen of a training
   also shows it.
3. The Today screen shows the live skin temperature while the app is open. A training also shows it,
   if the band can give it.

### The live heart rate against the training file of the band

When the heart rate is stable, the phone recording and the training file of the band have almost the
same values. The two come from the same sensor. Thus this result is about the connection, not about the
accuracy.

- When the heart rate increases fast, the live stream stays low for some time (less than one minute).
  The training file of the band shows the increase at once. Thus the maximum of the phone recording is
  lower than the maximum of the band file.
- When a training starts while a read of the band ends, the two can use the same connection. The
  connection then drops, and the recording has no heart rate for more than a minute. Cause:
  `Loop.ready` keeps the features of the old connection until the SDK reports the disconnection. See
  "The start of a training".
- The heart rate service of the Loop gives no RR intervals. `rr_ms` is empty in each
  `phone_training` record.
- During a ride, the skin temperature at the wrist shows mostly the temperature of the air.

### Decisions

- Arm position: the Ride screen gets a switch "Wrist / Upper arm". The app keeps the last choice.
  At the start of a ride, the app writes the position to the band (`setUserDeviceLocation`). At the
  stop, the app writes the wrist position again. The `phone_training` record keeps the position.
- During a read of the band, the live stream stops. The screen shows the last value in grey until
  the stream starts again.
- The live data test comes first (see "The live data test"). The next steps depend on its result.

Decision: a training also records the PPI of the band. The live screen continues to show the heart rate
of the heart rate service. The record permits a comparison of the two streams.

### The live data test (version 0.7.1)

The first read of the band on a phone also runs a test, on the same connection. Version 0.7.1 ran
the test after each new build. Since version 0.8.0, the test runs one time on each phone
(`Status.liveTestBuild`). The test only reads and streams. It changes nothing on the band. It takes approximately
3 minutes. Each result goes to the app log, as a line that starts with `Live-test:`.

The test reads:

1. the wear location of the band (`getUserDeviceSettings`),
2. the live streams of the band (`getAvailableOnlineStreamDataTypes`) and the data types of the
   heart rate service,
3. 30 s of heart rate without an exercise on the band, with the signal quality (`ppgQuality`), the
   field `correctedHr` and the skin contact,
4. 45 s of beat-to-beat intervals, if the band offers PPI,
5. 60 s of skin temperature and of temperature, if the band offers them.

To read the result:

1. Run `uv run neverhealth phone-log`.
2. Find the lines that start with `Live-test:`.

### Result of the test

| Item | Result |
|---|---|
| Wear location | The band gives it, `WRIST_LEFT` or `WRIST_RIGHT`. |
| Live streams of the band | HR, ACC, PPG, PPI, SKIN_TEMPERATURE. No TEMPERATURE. |
| Heart rate without an exercise | 30 values in 30 s. Thus the Today screen can show it without an exercise on the band. |
| Extra fields of the heart rate | `correctedHr` 0, `ppgQuality` 0, no skin contact, no RR intervals. The heart rate service of the Loop does not fill them. |
| PPI | Values during the full 45 s, mean error estimate 9 ms, skin contact on each value. Each value had the blocker bit. |
| Skin temperature | Sample rates 1, 2 and 4 Hz. 239 values in 60 s at 4 Hz. |

- The test added approximately 2 minutes to the read (166 s in total).
- Open question: the meaning of the blocker bit on each PPI value. In the documentation of Polar,
  the bit can mark a PPI value that is not valid. The test cannot tell if the user moved.

### The live data on the Today screen (version 0.8.0)

While the app is in front, it holds a connection to the band (`LiveBand.kt`, `Loop.live`). The
connection gives the heart rate service and the skin temperature stream (1 Hz). A card under the
title of the Today screen shows the two values.

| State | The card shows |
|---|---|
| Live | The two values. A heart rate older than 5 s and a skin temperature older than 15 s show "–". |
| Paused during a sync | The last values in grey. A read of the band or a training holds the connection. |
| Connecting to the Loop | The last values in grey. |
| The Loop is not near | No values. The band did not answer within a minute. The app tries again after 30 s. |

- A read of the band and a training go first. When one of them waits, the live connection stops,
  disconnects and gives the band to it (`Loop.exclusive`). After it, the live connection starts
  again.
- The live connection stops when the app goes to the background (`onStop`). It changes no data on
  the band.
- The stream keeps the optical sensor of the band on. Thus it uses more battery of the band while
  the app is open.

### The start of a training (version 0.8.0)

A new connection waits up to 5 s for the end of the disconnect before it (`Loop.connect`). It also
forgets the features of the old connection. Each disconnect waits for its end before the next user
gets the band (`Loop.disconnect`). This prevents a loss of heart rate at the start of a training.

### During a training (version 0.8.0)

- The Training tab has the switch "Loop on: Wrist / Upper arm", for Ride and Workout. The app keeps
  the last choice (`Status.trainingPlacement`).
- Upper arm: after the connection, the app reads the wear location of the band. It writes the upper
  arm on the same side (`UPPER_ARM_LEFT` or `UPPER_ARM_RIGHT`). At the stop, it writes the wrist
  again. If that write fails, the next read of the band writes the wrist (`Status.bandLocationRestore`).
- Next to the heart rate, the training streams the PPI and the skin temperature (1 Hz). A failure of
  one of these streams stops only that stream.
- The live screen shows the skin temperature under the heart rate ("SKIN °C").
- The record keeps the placement, the skin temperature of each second and each PPI beat (see
  "Training mode", "The record").

### After a first ride: check the live streams

1. Run `uv run neverhealth phone-log`.
2. For a ride with the Loop on the upper arm, find the line `Draagplaats op de Loop: UPPER_ARM_LEFT` (or
   `UPPER_ARM_RIGHT`) at the start, and the line with the wrist at the stop.
3. Find lines that start with `Live PPI gestopt` or `Live huidtemperatuur gestopt`. Each of these
   lines shows a stream that failed.
4. Compare the PPI with the heart rate of the record and of the band file: speed of the response
   to an effort, the share of beats with the blocker bit, the error estimate.

## Where the scores come from

The vision in [AGENTS.md](../AGENTS.md) puts a daily view in the app, with scores and trends.
The phone has only the public key, thus it cannot read the bucket. There are three options:

1. **Calculate on the phone.** The phone calculates the scores from the band data before encryption.
   It keeps a local history. Cost: a second implementation of each calculation, in Kotlin and in
   Python.
2. **Calculate on the laptop.** The laptop calculates the scores. It sends an encrypted summary to
   the bucket, for a key that only the phone has. Cost: the view is only as recent as the last
   laptop sync.
3. **Give the phone the storage key.** Cost: a lost phone exposes the full history.

Decision: option 1. The phone keeps the band data and calculates the scores. The laptop has a Python
copy of each formula and compares its result with the phone. The methods are in
[scores.md](scores.md).
