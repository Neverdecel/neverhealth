# neverhealth: agent guide

This file is for AI agents that work in this repository. It holds the mission, the vision, the
roadmap and the rules. What the app does: [README.md](README.md) and
[docs/features.md](docs/features.md). Setup: [docs/setup.md](docs/setup.md). Use on the laptop:
[docs/laptop.md](docs/laptop.md). How to contribute: [CONTRIBUTING.md](CONTRIBUTING.md).

If `private/STATUS.md` exists, read it first. It holds the private status of the maintainer. Git ignores
it. Never copy its text into a public file.

## Mission

Give one person full control of the health data from their Polar Loop. Use that data to answer the
questions of this person about their own body. Ask for no daily effort.

## Vision

neverhealth is a personal and private health app. The WHOOP app was an inspiration.
The app compares the user with their own normal range, not with a population average.
Trends over weeks and months show the effect of changes in the life of the user.

The Polar Loop is only a sensor. The neverhealth phone app reads the data directly from the band.
The phone encrypts the data and sends it to the bucket of the user. Polar Flow and the Polar cloud
are not part of the final system. No other party can read the data. The full history stays
available for all time, not only the 28 days that the Polar API gives.

```
Polar Loop ──BLE──► neverhealth app (phone) ──encrypted──► R2 bucket of the user
                                                               │  neverhealth sync
                                                               ▼
                               data/raw/ ──► data/neverhealth.duckdb ──► Claude Code, notebooks, UI
```

The phone app must operate fully without a laptop: install, setup and daily use. The bucket and the laptop are optional.
Without them, all data stays on the phone.

### What the app gives

- Daily scores from the data of the band.
- Each value against the normal range of the user.
- Trends over weeks and months.

### What we do differently

- **No journal.** neverhealth never asks daily questions. It asks only about periods that deviate,
  and only afterwards.
- **Open methods.** Each score has a documented calculation. The app shows the inputs of each score.
- **No vendor cloud and no subscription.** The data goes only to storage that the user controls.
- **Own design.** The scores, scales, names and screens are our own. Do not copy them from
  another product.

## Principles

1. **The data belongs to the user.**
   - `data/raw/` is the source of truth. Never delete data from it.
   - Data leaves a machine only after encryption with the public key of the user (`remote.py`).
   - Never send plaintext health data to an external service.
2. **No daily effort.** The user wears the band. The user does nothing more.
   - Never suggest daily tracking, check-ins, reminders or a journal.
3. **Personal baselines.** Compare the user only with their own normal range. Use the rules for
   n-of-1 data in `.claude/skills/health-analysis/SKILL.md`.
4. **Open methods.** Document the calculation of each new score in `docs/`. Show the inputs in the
   UI.
5. **Independent of the Polar cloud.** Polar calculates some values in its cloud: sleep score,
   cardio load and SleepWise. The BLE route loses these values. neverhealth calculates its own
   replacements.
6. **Always reversible.** The user can go back to Polar Flow at all times. Data that neverhealth
   collected stays.

## Roadmap

| Phase | Content | Status |
|---|---|---|
| 1 | Pipeline on the Polar AccessLink API: sync, raw store, DuckDB, deviation flags, notes | Done. Optional: only with a Polar account. |
| 2 | Phone app as a sync bridge: band → phone → encrypted → R2 | Done. Design: [docs/phone-app.md](docs/phone-app.md). |
| 3 | Own scores from the raw data: Sleep, Readiness, Load and Energy, plus the stress while still | Done, method version 7. Some constants are provisional. Method: [docs/scores.md](docs/scores.md). |
| 4 | Daily view in the phone app: scores, trends and training | Done. The ride and the live data need more tests with a band. |

Open work:

1. A test of the automatic cleanup with a real band (docs/phone-app.md, "Clean the band"). It has only
   unit tests. Version 0.17.0 was never installed, thus 0.18.0 is the first version that runs it.
2. A test of the new read of the 24/7 files with a real band (docs/phone-app.md, "One download for each 24/7 file").
   Examine the line `Tijden` in `neverhealth phone-log`: the time of each step, the number of downloads, and the
   text `zonder tijd in de lijst`.
3. Firmware updates of the band. The app shows the version, but it does not update the band. The update function
   of the Polar SDK 9.0.0 has risks (docs/phone-app.md, "Why the app does not update the band").
4. Day totals after a reset of the band (docs/phone-app.md, "Day totals after a reset").
5. Tests of the provisional constants with sufficient data: D, k and the fill factor 0.5 of Energy, the
   margin of the settle time, the limits of the stress while still, and the 60 seconds of a short wake
   period. Run `uv run neverhealth test-constants` on the laptop (docs/scores.md, "Test the provisional constants").
   Put only the conclusion in the documentation, never an effect or a measured value.
6. A limit for reads that fail on the same day each time. A read with an error does not move the start
   of the next read (`lastCompleteRead`). Thus each read can go back up to 60 days. Only the errors that
   the SDK hides have a limit (docs/phone-app.md, "Hidden read errors").
7. The app without a bucket: a test of the backup file with Google Drive on a real phone, and the band cleanup for days that are in a backup. Until then, the cleanup is off for this app, and
   the band can become full (docs/phone-app.md, "The backup file").

## Rules for agents

### Privacy

- Never commit these paths: `data/`, `.env`, `.secrets/`, `private/`, `ui/mockups/data.js`.
- Never commit measured values of a person or the serial number of a band. Docs, tests, commit messages
  and issues use invented example values.
- Never push, and never change the settings of the GitHub repository, without the approval of the
  maintainer.
- `.secrets/storage.key` is the only key that can read the bucket. Never copy it to a phone or to
  an external service.
- The APK from `neverhealth phone-setup` holds the phone token. Treat the APK as a secret.
- Never commit a third-party app or decompiled code. Never copy code from a third-party app.
- The Polar SDK example code has no license. Never copy code from it.

### Language

- Reply in the language that the user writes. The user writes Dutch or English.
- Write all documentation in English, to ASD-STE100. Use strict mode for procedures and rules. Use
  the STE-flavored mode for descriptions.
- Write CLI messages in Dutch.
- Write the text of the phone app in English. The app log stays in Dutch, because the CLI shows it.
- Write code, comments and identifiers in English.

### Context and notes

- The user can tell what happened on a day (ill, alcohol, travel, stress, late night, hard
  training). Record it with `uv run neverhealth note <date|date..date> "<text #tags>"`. Then tell the user
  in one line that you recorded it.
- Night values belong to the date on which the user woke up.
- During an analysis, ask about deviating periods only. Ask one time, briefly. Get the periods with
  `uv run neverhealth review --list`.
- For each analysis question, follow `.claude/skills/health-analysis/SKILL.md`.

### Code

- Run commands with `uv run ...`. Run the tests with `uv run pytest`.
- `uv run neverhealth demo` writes synthetic data to `data-demo/`.
- `data/raw/<kind>/<key>.json` is the source of truth. Never delete raw data. After a user deletes the
  Polar account, the AccessLink data has no other copy.
- `neverhealth sync` gets only the data from the own storage. `sync --polar` also calls AccessLink, but
  only with a Polar account. Keep the AccessLink code, for the principle "Always reversible".
- `data/notes.txt` holds the notes of the user from the laptop. The notes of the phone are the kind `_phone_notes`
  (`NoteStore.kt`, one record for each change). Read them together with `notes.load_all`. Never write a note of the phone to
  `notes.txt`, and never write the text of a note to a log. `Notes` in `NoteStore.kt` and `notes.from_phone` have the same
  rules. Both run `tests/fixtures/notes/cases.json`.
- `data/neverhealth.duckdb` is disposable. `neverhealth build` makes it again (atomic swap). Open it
  read-only.
- All timestamps are naive local wall-clock time. See `timeutil.py`.
- AccessLink API reference: <https://www.polar.com/accesslink-api/>. A new endpoint needs three changes:
  1. a step in `sync.py`,
  2. a schema and a normaliser in `build.py`,
  3. a fake response in `tests/test_sync.py`.
- Band data (`ble_*` kinds) goes into the same tables as the AccessLink data. A new `ble_*` kind needs
  three changes:
  1. a read step in `Loop.kt`,
  2. a normaliser in `ble.py`,
  3. a synthetic fixture in `tests/test_ble.py`.
- The training mode of the phone app writes the kind `phone_training` (`TrainingMode.kt`). `ble.py`
  joins it to an overlapping band training file. Keep this rule the same as `Days.trainingsOf` on
  the phone. The record holds the GPS speed and distance, never a position. Do not add a position
  without a new decision of the user.
- The body values are records with a start date: `_phone_body` from the app (`BodyStore.kt`, one record for each
  change) and `body_settings` from the laptop (`body.py`). `body.py` and `Body.kt` join them. Keep the two rules the
  same. Both run `tests/fixtures/body/cases.json`. A new value must not change a score of an earlier date. Only the
  first values of a person without any value, and a correction on that same day, apply to all dates (`Body.firstDay`).
- The app marks an estimated body value with the word "estimated" (docs/scores.md, "Estimated values"). Never write a
  body value to a log.
- A Polar snapshot (`physical_info`) applies from its own date. Only the very first one also applies to the days
  before it (`body.base_on`, `Body.baseOn` on the phone, docs/scores.md, "The Polar snapshots"). Keep the two rules
  the same.
- `merge_sources` in `build.py` merges the two sources. Keep its rules in the comment above it.
- A later read of the band can hold less than an earlier read, for example after a reset of the
  band. `records.py` (laptop) and `BandMerge.kt` (phone) combine the two versions of a `ble_*`
  record. No read replaces a record. Keep the two copies the same. Both run the test cases in
  `tests/fixtures/merge/`. The order in which the versions come must not change the result.
  On the phone, always merge through `MergeCheck.combine`: `BandMerge` hides a lack of memory. After a change to a merge
  rule, change `MergeCheck.kt` too.
- The phone never deletes a band record. After 30 days, `LocalStore.prune` moves it to the archive (`Archive.kt`).
  An unpacked file goes away only after the app read the packed file back and compared all bytes. The screens, the
  scores and the band cleanup do not see the archive. `LocalStore.put` merges a later read with it. Each step has a
  test in `ArchiveTest.kt` that stops it. Keep this so.
- The backup file (`BackupFile.kt`, `Backup.kt`, `Backups.kt`) holds only the names that `BackupTest` lists: never a setting, a
  key or a log. Data that only the phone has must be in it: add a new store there. An import only adds
  (`LocalStore.restore`, `ScoreStore.restore`), and it holds `SyncWorker.readLock`. Never write to a file that the app did
  not make. Never log or store the password.
- `backup.py` (`neverhealth phone-backup`) writes the format of `BackupFile.kt`. Keep the two the same. Both read the files in
  `tests/fixtures/backup/`.
- The scores Sleep and Readiness are in `scores.py` (table `scores`) and in `Scores.kt` on the
  phone. Load and Energy are in `energy.py` and `Energy.kt`, with their columns in the same table.
  The stress while still is in `stress.py` and `Stress.kt` (method version 6). The phone reads the
  `ble_ppi247` record as a stream: it is 10 to 20 MB for each day. `ScoreRows.kt` makes the rows on
  the phone. Energy uses the Readiness value R of each night
  (method version 3). Load and Energy use the same effort of each MET sample (method version 4). Their method
  is in [docs/scores.md](docs/scores.md). Keep the two copies the same. Both run the test cases in
  `tests/fixtures/scores/`. To change a method, follow "Change a method" in docs/scores.md.
- Deviation detection is in `flags.py`. The SQL views `day_baselines` and `day_flags` find the
  deviations. Python applies the alert rule and makes the periods. The metric `sleep` is the own
  Sleep score from the table `scores`. Thus `build.py` makes the views after that table.
  The phone has the same rules in `Periods.kt` (docs/scores.md, "Unusual periods"). Both run `tests/fixtures/periods/cases.json`.
  The screen never asks for a note: do not add a reminder, a badge or a notification.
- The table `ppi_247` has approximately 80 000 rows each day. `build.py` writes it one record at a
  time (`ble.ppi_rows`). Do not return its rows from `normalize`. The rows of one year need more
  than 10 GB of memory.
- The phone token can write any object name to the bucket. `remote.sync` writes only the names that
  `valid_name` accepts: `raw/<kind>/<file>` and `notes.txt`. Give a new kind a name with only
  lowercase letters, digits and `_`.
- The phone never replaces an object that it did not write. It uploads such a record to
  `raw/_phone_parts/`, and `remote.sync` merges it (docs/phone-app.md, "An object of a different
  phone"). Never delete a part. Give a new kind with health data the same check in `uploadPending`
  (`Outbox.kt`) and in `_from_phone` (`remote.py`).
- A bucket can have lock rules on the AccessLink kinds (docs/phone-app.md, "Bucket locks"). Never add a
  lock on a `ble_*` or `phone_*` kind: the merge must replace these objects.
- DuckDB 2.x: use `con.execute(sql).fetchone()`, `.fetchall()` or `.df()`. Relations have no
  `fetchone()`.
- Notebooks are marimo (`analysis/*.py`). Define each variable in exactly one cell. Start the names
  of cell-local variables with `_`.
- Phone app: `android/`. Build and install: [android/README.md](android/README.md).
- In the phone app, the calls of the Polar SDK are suspend functions. In a suspend function, use
  `catching` (`Catching.kt`), not `runCatching`. Before you handle an `Exception`, call
  `rethrowIfStopped(e)`. If not, a read that Android stops continues and counts each day as an
  error.
- The Polar SDK hides read errors and returns an empty result. Do each read of band files through
  `BandRead` (`take`, `files` or `training`). Do not use the result of the SDK directly.
- The 24/7 files come through `AutoRead.kt`: one download for each file, and only the files that the read needs.
  Never use `get247HrSamples` or `get247PPiSamples`: each call downloads all files. A file can stay on the band
  unread only when its date is known and outside the read (docs/phone-app.md, "One download for each 24/7 file").
- Only `BandCleaner` (`BandCleanup.kt`) deletes data from the band, and only `AUTO_SAMPLE`. A deletion is
  permanent. Each rule has a test in `BandCleanupTest.kt` that fails without the rule. Keep this so.
- `ble_auto_raw` holds raw 24/7 files of the band that differ from the phone copy. It is the only copy of that
  difference. Never merge or delete it. `build.py` does not use it.
- Never give a job that calls `setForeground` a constraint: WorkManager can start it in a loop. The body of each job
  runs inside `JobGuard.limited` (docs/phone-app.md, "A job that Android stops again and again").
- Phone screens are pure composables. Render them on the laptop with `-Pscreenshots` (see
  [android/README.md](android/README.md), "Screen images"). Read the PNG files to check a change.
  Keep the screen code and the parse code free of Polar SDK classes. The SDK classes do not load in
  the unit tests.
- `docs/images/` shows the present screens. CI compares them. After a change to a screen or a score, make them again
  and look at them (android/README.md, "Images for the documentation"). Also update `docs/features.md`. Never put an
  image there by hand, and never an image with real data.
- Use only synthetic data in the Android tests (`Fixtures.kt`, `Demo.kt`). Images with real data stay outside
  the repository.
- To debug the phone app, run `uv run neverhealth phone-log`. It shows the state of the phone and the
  app log. Add `--sdk` for the Bluetooth log of the Polar SDK.
- Never make a laptop step the only way to do something in the phone app.
- Phone app UX: keep it carefree. Automate each step that can run without the user. Show a button
  only where Android needs the user or where something needs a fix.
