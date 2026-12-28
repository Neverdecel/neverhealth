# neverhealth on the laptop

This document is the reference for the command line, the database and the notes. To install neverhealth, read
[setup.md](setup.md).

## Daily use

```bash
uv run neverhealth status                     # amount of data, last sync and errors
uv run neverhealth sync                       # get the new data from your own storage, then build the database
uv run neverhealth build                      # build the database again from data/raw
uv run neverhealth scores                     # the scores of the last 14 days
uv run neverhealth test-constants             # test the provisional constants of the scores on your data
uv run neverhealth body --max-hr 190          # body data, from today (then run phone-setup)
uv run neverhealth phone-pair <code>          # pair the laptop with the phone one time, for install through Wi-Fi
uv run neverhealth phone-backup <file>        # an encrypted file of your history, for the phone app without a bucket
uv run neverhealth phone-log                  # state and logs of the phone app, for debugging
uv run neverhealth compare                    # band data against AccessLink, on the days with both
uv run marimo edit analysis/explore.py        # explore interactively
```

You can also ask your question to an AI agent, for example Claude Code, in this directory. Example: "What has an
effect on my HRV?" The agent gets its rules from `AGENTS.md` and from the skill in
`.claude/skills/health-analysis/`. Read "Privacy" in the [README](../README.md) first.

## How the data gets to the database

```
your R2 bucket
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

## Context: only afterwards, only for deviations

You do not have to record anything. Each day, neverhealth compares six night values with your own
baseline:

- HRV at night
- heart rate at night
- breathing rate at night
- the Sleep score of neverhealth (see [docs/scores.md](scores.md))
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

The notes are in `data/notes.txt`. You can edit this file by hand. The notes that you make in the phone app come with
`neverhealth sync`. They stay in `data/raw/_phone_notes/`, and you change them on the phone. The database shows the notes as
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
[docs/phone-app.md](phone-app.md), "Laptop".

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
| `scores` | The own scores Sleep, Readiness and Load for each day, with their parts and the normal range of each score. Method: [docs/scores.md](scores.md). |
| `note_days`, `day_baselines`, `day_flags` | Notes for each day, of the laptop and of the phone. Baseline for each metric and day. Deviations of 2σ or more (candidates for flagged days). |

Quick query:

```bash
uv run python -c "import duckdb; print(duckdb.connect('data/neverhealth.duckdb', read_only=True).sql('SELECT date, sleep_score, night_hrv_rmssd_ms, steps FROM daily ORDER BY date DESC LIMIT 7'))"
```

In Python, `from neverhealth import analysis` gives these helpers: `connect()`, `load_daily()`,
`with_baseline()` (personal 28-day baseline and z-scores), `lagged_spearman()`,
`sleep_regularity()` and `hr_by_hour()`.

## Local pages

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

## Project structure

```
src/neverhealth/
  auth.py       OAuth2 and registration with the client
  client.py     AccessLink HTTP client (rate limits, retries, 204/404 = no data)
  sync.py       which endpoints, how often, idempotent writes to data/raw
  store.py      raw JSON store (envelope with fetched_at)
  remote.py     encrypted copy of data/ in your own bucket (R2)
  backup.py     the backup file for the phone app (`phone-backup`)
  phone.py      build, configure and install the phone app (`phone-setup`, `phone-pair`)
  body.py       body settings: height, weight, birth date, sex, heart rates, VO2max (`body`); joins the changes of the app
  build.py      normalisation to DuckDB (schemas at the top)
  timeutil.py   time conventions
  notes.py      read and write data/notes.txt; joins the notes of the phone
  constants.py  test of the provisional constants (`test-constants`)
  flags.py      baselines, flagged days and periods (the same rules as Periods.kt)
  review.py     interactive `review`
  analysis.py   helpers for notebooks
  demo.py       synthetic data
android/                       phone app: Loop → encrypted → R2 (see android/README.md)
analysis/explore.py            marimo notebook
ui/mockups/                    local UI mockups
docs/features.md               each feature of the app, with an image
docs/setup.md                  how to set up your own band
docs/laptop.md                 this document
docs/images/                   images of the app, made from synthetic data (see android/README.md)
docs/phone-app.md              design of the phone app, and how to stop the use of Polar Flow
docs/scores.md                 the method of each score
AGENTS.md                      mission, vision, roadmap and rules for agents
```

`uv run pytest` runs all Python tests, with synthetic data only. See [CONTRIBUTING.md](../CONTRIBUTING.md).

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
