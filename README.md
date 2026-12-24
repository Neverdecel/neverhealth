# neverhealth

neverhealth reads the health data of a Polar Loop band and keeps it under your own control. An Android app
reads the band through Bluetooth, encrypts the data and sends it to your own storage. A command line tool
on your laptop makes a local database and calculates open scores for sleep, recovery, load and energy.

> **Not a medical device.** neverhealth gives no medical advice and no diagnosis. The values are estimates
> from a wrist sensor. Do not use them for a medical decision. If you worry about your health, ask a doctor.

> **Not affiliated with, or endorsed by, Polar or WHOOP.** Their names describe the band and other products
> only.

## Is this for you?

This is a personal project of one person, for one person and one band. It is for you when you can use a
command line and want to keep your own data. There is no app in a store and no service.

**Status:** in use by its author. The database and the scores have tests. The app has operated with one
Polar Loop and one Android phone.

**Limits:**

- You build the phone app yourself. It needs Android 13 or later. There is no iPhone app.
- Development and use are on Linux. The tool does not run on Windows. macOS is not tested.
- The messages of the command line are in Dutch. The phone app and the documentation are in English.
- The first setup needs a Polar account one time, for your body data (see "Set up your own band").
- The scores are not validated. Some constants are provisional. [docs/scores.md](docs/scores.md) names them.
- Polar can change the firmware or the SDK of the band. Then the app can stop until someone changes it.

## Quick start with synthetic data

You need [uv](https://docs.astral.sh/uv/) and git. You need no band, no account and no keys.

```bash
git clone https://github.com/Neverdecel/neverhealth.git
cd neverhealth
uv sync
uv run neverhealth demo                              # 90 days of synthetic data in data-demo/
uv run neverhealth --data-dir data-demo scores       # the scores of the last 14 days
uv run neverhealth --data-dir data-demo review --list  # the periods that deviate
NEVERHEALTH_DATA_DIR=data-demo uv run marimo edit analysis/explore.py   # a notebook in your browser
```

The data is invented. It contains some planted relations, for example a late bedtime and a lower sleep score.

### Local pages

`ui/mockups/` holds three pages. They need no server, no build step and no network.

- *Afgelopen nacht* (last night): the night as a recording, in WebGL.
- *24-uursritme* (24-hour rhythm): heart rate for each 5 minutes. Each row is one day, from 12:00
  to 12:00. In WebGL.
- *Trends*: 13 weeks with your normal range and the flagged periods.

```bash
uv run python ui/export_data.py                  # demo data -> ui/mockups/data.js
uv run python ui/export_data.py --data-dir data  # or your own data
xdg-open ui/mockups/index.html
```

`data.js` is in `.gitignore`. With `--data-dir data`, it holds your own health data.

## How the data flows

```
Polar Loop ──BLE──► neverhealth app (phone) ──encrypted──► your R2 bucket
                                                               │  neverhealth sync
                                                               ▼
                                  data/raw/<kind>/<key>.json   ← source of truth, only grows
                                                               │  neverhealth build
                                                               ▼
                                  data/neverhealth.duckdb      ← tables + view `daily`
                                                               │
                                                               ▼
                                  notebook / SQL / pandas / AI agent
```

## Privacy

- **No service of this project.** The project has no server, no account, no analytics and no advertising. The
  author gets no data from you.
- **On the phone:** the app keeps the band data of the last 30 days and all its score rows in its private
  storage.
- **In your bucket:** only encrypted data. The phone and the laptop encrypt each record with your public key
  before the upload. The storage provider sees no health values. It sees the names, sizes and times of the
  objects. A name holds the kind of the data and a date.
- **On your laptop:** `data/` holds all data **without** encryption. Use disk encryption.
- **The key:** only `.secrets/storage.key` can read the bucket. The phone does not have it. If you lose this
  key, nobody can read the bucket.
- **Location:** a bike ride uses GPS for the speed and the distance. The app never keeps a position.
- **Polar:** the app does not connect to the Polar cloud. The optional AccessLink import does. While you use
  Polar Flow, Polar also has your data.
- **AI agents:** the repository has instructions for Claude Code. When you let an AI agent read your data,
  the provider of that agent gets the health data that it reads. This is your choice. All other parts operate
  without an agent.

To delete all data: uninstall the app on the phone, delete the bucket and its tokens, and delete `data/` and
`.secrets/`.

## Set up your own band

You need:

- a Polar Loop, and an Android phone (Android 13 or later),
- a Polar account, for the first setup only,
- a Cloudflare account with R2,
- a laptop with uv, JDK 17 and the Android SDK (platform 35 and platform-tools). Set `JAVA_HOME` and
  `ANDROID_HOME`.

### 1. Get your body data from Polar

The app needs your sex, birth date, height, weight, heart rate limits and VO2max. Now, they come only from
Polar.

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

You can skip this step. Then the app operates without body data. Load does not count a raised heart rate,
Energy has no physical load, the training zones use default values, and the app cannot set up a band after a
factory reset. You must also give the device ID of the band at step 3.

### 2. Encrypted storage in R2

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

### 3. Install the phone app

```bash
uv run neverhealth phone-setup          # add --device-id <id> if there is no night from step 1
```

The command builds the app with your settings in it. It installs the app if the phone has a USB or Wi-Fi
debugging connection. The steps on the phone are in [android/README.md](android/README.md), "Install and
configure".

> **Warning:** This APK holds the token of your bucket and your body data. Never give it to another person.

### 4. Sync automatically (Linux with systemd)

```bash
scripts/install-timer.sh        # sync every 4 hours (to uninstall: --remove)
```

### 5. Stop the use of Polar Flow (optional)

The app can operate next to Polar Flow, but Flow deletes data from the band after it reads it. To stop, read
[docs/phone-app.md](docs/phone-app.md), "Without Polar Flow". You can always go back to Polar Flow.

> **Caution:** Without Polar Flow, the app deletes old heart rate and beat-to-beat files from the band. It keeps
> at least the last 3 days, and it deletes a day only after the upload. This part has no test with a real band
> yet. Read [docs/phone-app.md](docs/phone-app.md), "Clean the band".

### Add another machine

1. Clone the repository.
2. Copy `.env` with a token, and copy `.secrets/storage.key`.
3. Run `uv run neverhealth sync`.

## Get a new version

There are no releases and no automatic updates. The newest version is the branch `main`. You update the
laptop first and the phone second:

```bash
git pull
uv sync
uv run neverhealth sync           # also builds the database again
uv run neverhealth phone-setup    # builds the new app and installs it over the old one
```

The data on the phone and on the laptop stays.

## Daily use

```bash
uv run neverhealth status                     # amount of data, last sync and errors
uv run neverhealth sync                       # get the new data from your own storage, then build the database
uv run neverhealth build                      # build the database again from data/raw
uv run neverhealth scores                     # the scores of the last 14 days
uv run neverhealth body --max-hr 190          # body data, from today (then run phone-setup)
uv run neverhealth phone-pair <code>          # pair the laptop with the phone one time, for install through Wi-Fi
uv run neverhealth phone-log                  # state and logs of the phone app, for debugging
uv run neverhealth compare                    # band data against AccessLink, on the days with both
uv run marimo edit analysis/explore.py        # explore interactively
```

You can also ask your question to an AI agent, for example Claude Code, in this directory. Example: "What has an
effect on my HRV?" The agent gets its rules from `AGENTS.md` and from the skill in
`.claude/skills/health-analysis/`. Read "Privacy" first.

## Context: only afterwards, only for deviations

You do not have to record anything. Each day, neverhealth compares six night values with your own
baseline:

- HRV at night
- heart rate at night
- breathing rate at night
- the Sleep score of neverhealth (see [docs/scores.md](docs/scores.md))
- sleep duration
- skin temperature

The baseline is the median of the 28 days before that day. neverhealth flags a day when one value
deviates by 3σ or more. It also flags a day when two or more values deviate by 2σ or more. By
chance alone, this occurs approximately six times each year. neverhealth joins consecutive flagged
days into one period. Flagging starts when there are 14 days of baseline.

If you know what happened, tell Claude ("from Tuesday to Thursday I had a cold"). You can also
record it yourself:

```bash
uv run neverhealth review                     # asks "what happened?" for each flagged period (enter = later, ? = unknown)
uv run neverhealth review --list              # only shows the periods
uv run neverhealth note gisteren "concert #laat"                # gisteren = yesterday
uv run neverhealth note 2026-10-05..2026-10-07 "verkouden #ziek"
uv run neverhealth note                       # shows the last notes
```

The notes are in `data/notes.txt`. You can edit this file by hand. The database shows the notes as
`daily.note` and `daily.tags`. Night values belong to the date on which you woke up. Thus, if you
drink on Saturday evening, record it on Sunday. `review` does not ask about periods that are older
than 3 weeks.

## The database

All times are **local clock time** (the time on your wrist). Sleep and recovery values belong to the
date on which you woke up. Example: `daily.night_hrv_rmssd_ms` on 10 October is about the night from
9 to 10 October.

The data comes from the band, through the phone app (kinds `ble_*`), and optionally from AccessLink. The
tables hold both. Where both sources have a value, AccessLink comes first. The column `source` shows the
source of a row: `accesslink`, `ble`, or both (for example `accesslink+ble`). Details:
[docs/phone-app.md](docs/phone-app.md), "Laptop".

| Table | Contents |
|---|---|
| `daily` (view) | One row for each day, with all values: steps, sleep, HRV, resting heart rate at night, cardio load, skin temperature, training sessions. Start here. |
| `sleep`, `sleep_hypnogram`, `sleep_hr` | For each night: stages, score, `bedtime_h` and `midpoint_h` (hours after 12:00 noon, thus 23:30 = 11.5). The hypnogram as intervals. Heart rate for each 5 minutes. |
| `nightly_recharge`, `recharge_hrv`, `recharge_breathing` | ANS charge, HRV (RMSSD), breathing rate. Samples for each 5 minutes. |
| `daily_activity`, `activity_steps`, `activity_zones`, `inactivity_stamps` | Day totals, steps for each interval, activity zones. Polar does not send repeated step values. neverhealth adds them again, with `filled = true`. The band also gives the time in each activity class (`sedentary_s` to `vigorous_activity_s`, `nonwear_s`) and the calories in parts (`bmr_calories`, `training_calories`). |
| `ppi_247` | Only from the band: the time between two heart beats (ms) 24/7, with error estimate, skin contact and movement. |
| `activity_met` | Only from the band: MET value for each 30 seconds. |
| `continuous_hr`, `continuous_hr_daily` | Heart rate 24/7. The Loop measures each 5 minutes. It also gives parts with one sample each second (training sessions, short measurements), and it has gaps during training sessions. The day statistics use 5-minute blocks, so the per-second parts do not get more weight. `hr_coverage` is the part of the day with a measurement. |
| `exercises`, `exercise_samples`, `exercise_hr_zones`, `exercise_route` | Training sessions. Samples in long format (`sample_name` = heart_rate, speed, rr_interval, ...). The original FIT files are in `data/raw/exercise_fit/`. |
| `cardio_load` | Strain, tolerance, ratio, status. |
| `sleepwise_alertness(_hourly)`, `sleepwise_circadian_bedtime` | SleepWise. |
| `skin_temperature`, `body_temperature`, `skin_contacts`, `spo2`, `ecg(_samples)` | Biosensing, if your device measures it. The Loop gives skin temperature only through the band: each night in `skin_temperature`, each 5 minutes in `body_temperature`. |
| `physical_info` | One snapshot for each sync day (weight, VO2max, HRmax, ...). This shows changes over time. |
| `activity_steps_check` (view) | Check: the sum of the step samples against the total that Polar gives. |
| `scores` | The own scores Sleep, Readiness and Load for each day, with their parts and the normal range of each score. Method: [docs/scores.md](docs/scores.md). |
| `note_days`, `day_baselines`, `day_flags` | Notes for each day. Baseline for each metric and day. Deviations of 2σ or more (candidates for flagged days). |

Quick query:

```bash
uv run python -c "import duckdb; print(duckdb.connect('data/neverhealth.duckdb', read_only=True).sql('SELECT date, sleep_score, night_hrv_rmssd_ms, steps FROM daily ORDER BY date DESC LIMIT 7'))"
```

In Python, `from neverhealth import analysis` gives these helpers: `connect()`, `load_daily()`,
`with_baseline()` (personal 28-day baseline and z-scores), `lagged_spearman()`,
`sleep_regularity()` and `hr_by_hour()`.

## Project structure

```
src/neverhealth/
  auth.py       OAuth2 and registration with the client
  client.py     AccessLink HTTP client (rate limits, retries, 204/404 = no data)
  sync.py       which endpoints, how often, idempotent writes to data/raw
  store.py      raw JSON store (envelope with fetched_at)
  remote.py     encrypted copy of data/ in your own bucket (R2)
  phone.py      build, configure and install the phone app (`phone-setup`, `phone-pair`)
  body.py       body settings: height, weight, birth date, sex, maximum heart rate (`body`)
  build.py      normalisation to DuckDB (schemas at the top)
  timeutil.py   time conventions
  notes.py      read and write data/notes.txt
  flags.py      baselines, flagged days and periods
  review.py     interactive `review`
  analysis.py   helpers for notebooks
  demo.py       synthetic data
android/                       phone app: Loop → encrypted → R2 (see android/README.md)
analysis/explore.py            marimo notebook
ui/mockups/                    local UI mockups
docs/phone-app.md              design of the phone app, and how to stop the use of Polar Flow
docs/scores.md                 the method of each score
AGENTS.md                      mission, vision, roadmap and rules for agents
```

`uv run pytest` runs all Python tests, with synthetic data only. See [CONTRIBUTING.md](CONTRIBUTING.md).

## AccessLink (optional)

`neverhealth sync` does not call the Polar cloud. `neverhealth sync --polar` gets the data of the last 28 days
from the [AccessLink API v3](https://www.polar.com/accesslink-api/), with the token from `neverhealth auth`.
After you delete your Polar account, the AccessLink data that you have stays in `data/raw/`. It then has no
other source. Never delete it.

### Behavior of the real AccessLink API

The live API is different from the spec on some points. The code handles these differences:

- `POST /v3/users` returns 201, not 200.
- `inactivity_stamps` has a wrapper: `{"samples": [{"stamp": ...}]}`.
- Training samples and heart rate zones use underscores (`sample_type`, `recording_rate`,
  `in_zone`), not hyphens.
- The value -1 means "not available" (cardio load, tolerance, ratio, sleep charge, muscle load).
  neverhealth stores it as `NULL`.
- Cardio load also gives rows for days before you had the device. These rows do not count as days.

A night belongs to the date on which you woke up. SleepWise and some baselines need some nights of data.
The Loop has no GPS, thus there are no routes.

If you are not sure about a value, look in `data/raw/_responses/`. It holds the last raw response of
each endpoint.

## Contribute

Read [CONTRIBUTING.md](CONTRIBUTING.md). Never put health data in an issue or a pull request. Report a
vulnerability as [SECURITY.md](SECURITY.md) tells.

## License

[MIT](LICENSE). The license does not cover third-party parts, for example the Polar BLE SDK in the phone app.
See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
