# Scores: Sleep, Readiness and Load

This document is the method of each score. The laptop (`src/neverhealth/scores.py`, `energy.py` and
`stress.py`) and the phone app (`Scores.kt`, `Energy.kt`, `Stress.kt` and `ScoreRows.kt`) calculate the
scores with these rules. `neverhealth build` writes them to the table `scores`. `uv run neverhealth
scores` shows the last 14 days.

The scores are not a medical measurement. Some constants have no source. This document names each of
them as provisional.

## Method versions

| Version | Change | Research |
|---|---|---|
| 1 | Sleep, Readiness and Load | |
| 2 | Energy: the SAFTE model with the physical load | [energy-research.md](energy-research.md) |
| 3 | An early Readiness from 3 nights. Energy charges less after a night with body signals below normal, on a battery scale. | [recharge-research.md](recharge-research.md) |
| 4 | Energy is a battery that only drains while the user is awake. Load is the strain of the whole day: movement, training and each raised heart rate. | [battery-load-research.md](battery-load-research.md) |
| 5 | Sleep has a fifth part: the settle time of the night heart rate. In Energy, sleep before the heart rate settles charges at half speed. Early Readiness uses only the published spread. | [settle-research.md](settle-research.md) |
| 6 | The stress while still, from the beat-to-beat data. It is information only. It has no effect on a score. | [settle-research.md](settle-research.md) |
| 7 | In the fill of the Energy reservoir, a wake period of 60 seconds or less does not start the 5 minute delay again. | "Short wake periods" in this document |

## Overview

The app shows three scores from 0 to 100 as dials. The thin outer arc of the dial shows the normal
range of the user for that score. Energy is a fourth value, which changes each minute.

| Score | Type | What it shows |
|---|---|---|
| Sleep | Fixed formula | How well the night met the sleep need of the user, and how fast the heart rate settled |
| Readiness | Personal | How the body signals of the night compare with the normal of the user |
| Load | Fixed formula | The strain of the day on the body: movement, training and each raised heart rate |
| Energy | Published model | A battery: the sleep reservoir less the physical load. It goes down while the user is awake and charges during sleep. A night with body signals below normal charges it less. Sleep before the heart rate settles charges it at half speed. |

The two types:

- **Fixed formula.** The formula and its constants do not change with the user. A value means the
  same thing each month. Only the sleep need uses the personal normal.
- **Personal.** The score is the distance from the personal normal. A typical night gives
  approximately 50. The score cannot be compared across people.

Polar calculates a sleep score and a cardio load in its cloud. neverhealth does not use these values.

## Common rules

These rules apply to all three scores. They are the same rules as `flags.py` and `Days.kt`.

### The personal normal

1. Use the values of the 28 days before the date. Do not use the value of the date itself.
2. If there are fewer than 14 values, the normal is not available. The screen shows "building".
3. The normal value is the median of the values.
4. The spread is 1.4826 × MAD. If the spread is less than the floor of the input, use the floor.
5. The normal range is the normal value ± 2 × spread (`THRESHOLD` in `flags.py`).
6. The z value is (value − normal value) / spread. Limit z to −3 to +3.

### Dates

- Night values belong to the date on which the user woke up.
- Load belongs to the calendar day, from 00:00 to 24:00 local time.

### The arc on the dial

The arc is the normal range of the score itself. Apply the personal normal rule to the score history.
The floor of the spread is 2 points. Limit the arc to 0 to 100. The arc shows after 14 days of the
score.

### Missing inputs

- If an input is missing, calculate with the inputs that are available. Divide by the sum of the
  weights that you used.
- Each score has one required input. Without it, the score is not available for that date.
- A date without a sleep record has no Sleep and no Readiness. The screen does not show "building"
  for that date.

## Body settings

The user gives height, weight, birth date, sex, maximum heart rate, resting heart rate and VO2max in the
app, on the screen *About you* of the Loop tab. A new value applies from the day on which the user sets
it. Earlier days keep their scores. This is not a change of a score method.

The laptop can also set the first five values:

```bash
uv run neverhealth body                          # show the values of today
uv run neverhealth body --max-hr 190 --weight 80
uv run neverhealth body --sex man --birth-date 1990-05-01 --height 182
```

### Source of the values

1. The base comes from the snapshots of Polar (`physical_info`). See "The Polar snapshots".
2. Each change in the app writes a record with the field `from`, the time `written`, and only the values that
   changed. The app keeps the records in `files/body/`, apart from its configuration. Thus they stay after an app
   update and after a new `phone-setup`. A copy of each record goes to the bucket as its own object
   `raw/_phone_body/<time>.json`. No change replaces an object of a different change.
3. Each command on the laptop writes a record `raw/body_settings/<date>.json` with the field `from`. A second
   command on the same date keeps the fields of the first. `written` holds the time of each field.
   `neverhealth sync` sends the record to the bucket, encrypted, as each raw record.
4. The value of a date is the base, then each change of the app and of the laptop with `from` on or before the date.
   The later `from` wins. For an equal `from`, the last written value wins, for each field. A field that was never
   set keeps the value of Polar.
5. `neverhealth phone-setup` writes the base and all records of the laptop and of the bucket into the app. `body.py`
   and `Body.kt` have the same rules for the base and for the records. Both run `tests/fixtures/body/cases.json`.

### Bad records

The app and the laptop count only a record that they can have written: dates as `YYYY-MM-DD`, a time with a time zone,
the values within the limits of the app, and whole numbers for the heart rates and the VO2max. The rules are in
`body.py` and `BodyReader` (`Body.kt`). Both read the records of `hostile` in the shared cases.

- **On the laptop**, a bad record does not count, and each command that reads it prints the name of the file. It does
  not stop the command. A bad object in the bucket comes back with each `sync`, thus a stop would block the scores for
  ever.
- No command deletes or replaces a bad record. `neverhealth body` stops when the record of the same date is damaged.
- `phone-setup` does not write a bad record into the app. The app also ignores one in its configuration.
- **In the app**, an unreadable file stays, and *About you* shows a line until the next tap on Save. While such a file
  exists, the app never asks for first values again.
- Without the bad record, a score can differ. After you repair or replace the file, the next `build` gives the scores
  with it.

### The first values

When there is no value of Polar, of the laptop or of the app, the first values of the app apply to all days: `from`
is `0001-01-01`. The app then asks for all seven values. The app calculates the last 22 days again. The laptop
calculates all days. A correction on the same day replaces the first values for all days: it is a new record, also with
`from` `0001-01-01`. From the next day on, a change applies from its own day.

The day of the first values is the local date of the oldest `written`. When the laptop set a value after the first
values, a correction applies from its own day. A snapshot of Polar and a value of the laptop are never first values.

These values stay above a later snapshot of Polar.

**A second set of first values.** A new phone or an erased app does not always know the first values, and can ask for them
again. Only the oldest set applies to all days. A record with `from` `0001-01-01` that was written more than 48 hours
after the oldest such record applies from its own date (UTC). Thus the earlier scores do not change.

**Limit: time zones.** The app uses the time zone of the moment, thus after a flight the change of a day can start one
day earlier or later.

**Limit: first values with a wrong clock, or without the data of the laptop.** When the clock of the phone is far wrong at
the first values, their `written` is also wrong, and the 48-hour rule can then use the wrong set for all days. When only the
laptop has data of Polar and the app does not know it, the app asks for first values, and on the laptop these come above
the values of Polar for all days: earlier scores can change.

### Estimated values

A user can choose "I don't know" for three values. The app then calculates an estimate one time and stores it as the
value. A birthday or a later weight does not change it. When the user corrects the birth date or the sex, the app
calculates the estimates from it again, and on the day of the first values also after a new weight. "I don't know" after
an empty field also gives a new estimate. The new estimate applies from the same day as each other change. The field `estimated` of the record holds the names. The app
shows the word "estimated" on *About you*, and with Load, Energy and the heart rate zones that use the value.

| Value | Estimate | Source |
|---|---|---|
| Maximum heart rate | 208 − 0.7 × age | Tanaka et al. 2001 |
| VO2max | 79.9 − 0.39 × age − 13.7 (female) − 0.28 × weight in kg | Myers et al. 2017 |
| Resting heart rate | 60 | The start value of the zones |

- The estimate is a whole number. The first two are for the ages 20 to 79. For a different age, the app asks for the
  value. It also asks when the VO2max is not from 10 to 95, the limits of the Loop.
- An estimate can be far from the real value.
- When a training showed a heart rate above an estimated maximum, the app uses the measured value, and the word
  "estimated" does not show for it.

**Limit: two laptops.** When two laptops set a value on the same date, `sync` keeps only the record
that was written last. The fields that only the other record had are lost. Set body values on one
laptop.

Without a resting and a maximum heart rate for a date, from Polar or from the user, the heart rate has no effect on
its scores. There is no start date in the past, apart from the first values. The record holds `from`, thus it stays
possible.

### The Polar snapshots

`neverhealth sync --polar` writes one snapshot of the body data for each day on which it runs. A snapshot
applies from its own date. Thus a later snapshot does not change the scores of earlier days.

1. The base of a date is the newest snapshot on or before the date. It applies to the full day.
2. Only the very first snapshot also applies to the days before it. It gives only the values that it has.
3. The resting heart rate, the maximum heart rate and the sex stay together. They come from the newest
   snapshot that has the two heart rates.
4. The VO2max comes from the newest snapshot that has a VO2max.
5. When the first snapshot does not have a value, the days before the first snapshot with that value have no
   value. Without the heart rates, a day has no TRIMP, and the heart rate does not count in its Load. Without the
   VO2max, a day has no physical load, and the heart rate does not count in its Load.
6. The body settings and a measured peak come after the base. Thus a setting also stays above a later
   snapshot.

**One change of the present scores.** Before this rule, the newest snapshot applied to all dates. The first
`neverhealth build` with this rule calculates each day with the snapshot of that time. With one snapshot, or with
equal snapshots, no score changes. With different snapshots, the days before the last change can get different
values of TRIMP, Load and Energy. The normal range of Load can change for 28 more days. Sleep and Readiness do
not change. The formulas are the same, thus the method version does not change.

**Limit: the first snapshot.** The first body data changes earlier days:

- The first snapshot also applies to the days before it, thus these days get values.
- A second `sync --polar` on the same day replaces the snapshot of that day. When it is the first snapshot, the
  new values also apply to the days before it.
- A snapshot with an earlier date can arrive later, for example from a second laptop. It changes the days from
  its date. If it becomes the first one, it also changes the days before it.

**The phone.** `phone-setup` writes each different base into the app, with its start date. The first one starts at
the oldest possible date. The app uses the base of each date, also for the Today screen and for the usual Energy of
the 28 days before a date.

- After a `phone-setup` with a new or a changed base, the app calculates the days from its start date again. See
  "Days between the command and the install" for the columns and for the limit of 22 days.
- An app from before this rule does not know which base its rows used. At the first start after the update, an app
  with one base calculates nothing again. An app with more bases calculates the last 22 days again.
- Older days on the phone keep their values. Thus they can differ from the laptop after a change of an old base.
- The setup of the band after a factory reset needs a snapshot with all values, or all seven values of the user. If
  not, the app opens *About you* first. The scores still use the values that Polar gave.

### Effect of each value

| Value | Effect |
|---|---|
| Maximum heart rate | TRIMP, Load, the physical load of Energy and the training zones, from `from` |
| Sex | TRIMP (information) from `from`, and the setup of the band |
| Resting heart rate | TRIMP (information) and the training zones, from `from`. Load and Energy use the measured daytime value. |
| VO2max | Load and the physical load of Energy, from `from` |
| Birth date, height, weight | No direct effect on a score. The app uses birth date and weight for an estimate. The band gets them only at its setup, after a factory reset. |

A change of birth date does not change the maximum heart rate.

### A measured peak

The maximum heart rate of a date is the larger of these values:

- the value of the date (see "Source of the values"),
- the highest heart rate that a training up to the date showed.

Only a measured peak goes to later days. Thus a lower setting applies, but not below a measured peak.
The training zones of the phone use the value of today and the measured peak of the newest score row.
Thus a new value applies before the first row of its day.
The phone keeps the peak in the score row (`peak_hr`), because its copy of the band data holds 30
days. A row from an app before `peak_hr` counts as a peak only when its maximum is higher than each
value of Polar. Thus one case can differ from the laptop: a training older than the copy of the phone,
with a peak below the value of Polar and above a new, lower setting.

### Days between the command and the install

A change in the app applies at once. The phone gets a new value of the laptop only with the next `phone-setup`. At its first start, the app calculates
TRIMP, Load and Energy again for the days from `from`, and the arc of Load. It takes the daytime resting heart
rate, the raised limit and the Readiness values from the stored rows. Thus no other value changes.

The app does this for the last 22 days, because Energy needs the 8 days before a date. Install the app
within 21 days of the command. After that, the older days on the phone keep the old value and differ
from the laptop. Until the install, the days from `from` can differ too.

## Readiness

Readiness compares the body signals of the night with the normal of the user. Sleep is not an input,
because sleep has its own dial.

| Input | Source | Direction | Weight | Floor of the spread |
|---|---|---|---|---|
| HRV | ln of `nightly_recharge.hrv_rmssd_ms` | Higher is better | 0.50 | 0.05 |
| RHR | `nightly_recharge.hr_avg` | Lower is better | 0.25 | 1.5 bpm |
| Skin temperature | `skin_temperature.skin_temp_c` | Only a rise counts | 0.15 | 0.15 °C |
| Breathing rate | `nightly_recharge.breathing_rate_avg` | Only a rise counts | 0.10 | 0.4 /min |

HRV is the required input. The band measures RMSSD over approximately the first 4 hours of sleep.

### Calculation

1. For each input, calculate z against the personal normal of that input.
2. Calculate the points p of each input:
   - HRV: p = z.
   - RHR: p = −z.
   - Skin temperature and breathing rate: p = −max(0, z − 1).
3. Calculate R = the sum of weight × p, divided by the sum of the weights used.
4. Calculate Readiness = 50 + 20 × R. Round it and limit it to 0 to 100.
5. If fewer than 14 nights have an HRV value, use "Early Readiness" (method version 3).

The log of RMSSD makes the spread more equal at low and high HRV. Skin temperature and breathing rate
have a dead zone of 1 spread. A small change is noise. A clear rise can be an early sign of illness.

With all four inputs, the highest possible value is 95, because the two one-sided inputs cannot add
points. Without the one-sided inputs, the limit is 100.

### Early Readiness (method version 3)

With fewer than 14 nights, the own spread is not reliable. Then
Readiness uses a minimum spread from published studies (see
[recharge-research.md](recharge-research.md)).

1. If fewer than 3 earlier nights in the window have an HRV value, show "building, n of 3" and no
   score. Plews et al. (2014) found that 3 nights give a valid average.
2. With 3 to 13 earlier nights with HRV, the score is early:
   1. Use only HRV and RHR. The skin temperature and the breathing rate wait for 14 nights.
   2. An input needs 3 or more earlier values. Without them, do not use the input.
   3. The normal value is the median of the earlier values.
   4. The spread is the larger of these values: the floor of the input, and the published variation
      × the absolute normal value. The published variation is 0.054 for ln RMSSD and 0.076 for RHR
      (Bellenger et al. 2022). Do not use the own spread (1.4826 × MAD): with few nights, one unusual
      night makes it too large (method version 5).
   5. Calculate z, the points and R with the steps above. Divide by the sum of the weights used.
3. The score row holds `readiness_early` = true. The dial shows "early".

### Example

| Input | z | p | Weight × p |
|---|---|---|---|
| HRV | +1.2 | +1.2 | +0.60 |
| RHR | −0.8 | +0.8 | +0.20 |
| Skin temperature | +0.4 | 0 | 0 |
| Breathing rate | +1.6 | −0.6 | −0.06 |

R = 0.74. Readiness = 50 + 20 × 0.74 = 64.8, thus 65.

## Sleep

Sleep compares the night with the sleep need of the user. It has five parts. Each part is a value
from 0 to 100.

| Part | Weight | Formula | 100 when | 0 when |
|---|---|---|---|---|
| Duration D | 0.45 | 100 × (A / N − 0.5) / 0.5 | A ≥ N | A ≤ N / 2 |
| Continuity C | 0.20 | 100 × (1 − (W − 10) / 80) | W ≤ 10 min | W ≥ 90 min |
| Restoration S | 0.20 | 100 × F / 0.40 | F ≥ 40 % | F = 0 |
| Regularity G | 0.15 | 100 × (1 − abs(Δ) / 120) | Δ = 0 | abs(Δ) ≥ 120 min |
| Settle E | 0.20 | 100 × (1 − (T − 30) / 240) | T ≤ 30 min | T ≥ 270 min |

Limit each part to 0 to 100. The symbols:

- A: the time asleep (light + deep + REM) in `ble_sleep`.
- N: the sleep need. N = max(7 h, the personal normal of A). Until there are 14 nights, N = 7 h.
- W: the time awake after the start of sleep (`total_interruption_s`).
- F: (deep + REM) / A.
- Δ: the midpoint of the sleep minus the personal normal of the midpoint, in minutes.
- T: the settle time of the night heart rate, in minutes (see "The settle time").

### Calculation

1. Calculate the five parts.
2. Until there are 14 nights, do not use Regularity.
3. Without a settle time, do not use Settle.
4. Calculate Sleep = the sum of weight × part, divided by the sum of the weights used. Round it.

The five weights have the sum 1.20, thus the app divides by 1.20 when it uses all parts. The Sleep screen shows the
real share of each part: its weight divided by the sum of the weights used, in whole percents with the sum 100. With all
parts, Duration is 45 / 120 = 37.5% of the score.

A is the required input. Only the main sleep of the night counts.

The 7 h floor prevents a long period of short nights from becoming the normal need. Each 1 % of sleep
below the need costs 2 points of Duration. A night longer than the need gives no extra points.

The band estimates the sleep stages from the wrist. Thus Restoration has a low weight.

The band cannot see the difference between a person who lies still and awake and a person in light
sleep. The heart rate shows it. Settle uses the heart rate for this (method version 5).

### The settle time (method version 5)

The settle time is the time from the start of the night until the heart rate comes down to its level
of the night. The research is in [settle-research.md](settle-research.md).

1. Use the heart rate samples of Load from the start to the end of the night, both included: the
   24/7 samples, and the training samples during a training.
2. If there are fewer than 12 samples, or fewer than 6 samples from the midpoint of the night, the
   night has no settle time.
3. The settled level H is the median of the samples from the midpoint of the night to the end.
4. For each sample from 30 minutes after the start, in time order: calculate the median of the
   samples after the time of the sample minus 30 minutes, up to and including the sample.
5. The settle point is the time of the first sample with a median of H + 3 bpm or less. Without such
   a sample, the settle point is the end of the night.
6. The settle time T is the time from the start of the night to the settle point, in minutes.

The scale uses the window of Firstbeat for the recovery of the night: from 30 minutes to 4 hours 30
minutes after going to bed. **The margin of 3 bpm is provisional.** No study gives this value.

The score row holds the part (`sleep_settle`) and T (`settle_min`).

### Example

A = 7 h 42 min. The normal of A is 7 h 20 min, thus N = 7 h 20 min. W = 23 min. Deep + REM = 3 h
10 min. The midpoint is 13 min earlier than normal.

| Part | Value | Weight × part |
|---|---|---|
| Duration | 100 (A > N) | 45.0 |
| Continuity | 84 | 16.75 |
| Restoration | 100 (F = 41 %) | 20.0 |
| Regularity | 89 | 13.38 |

Sleep = 95.1, thus 95.

## Load

Load is the strain of the day on the body (method version 4). It counts the movement of the day, the
trainings and each raised heart rate. A raised heart rate counts also when the movement does not
explain it. The cause does not matter. The research is in
[battery-load-research.md](battery-load-research.md).

### Calculation

1. Get the MET samples of the date from the band (`ble_activity_samples`, one each 30 seconds).
   Sort them by time, then by value.
2. The duration Δt of a sample is the time to the next sample of the date, at most 60 seconds. The
   last sample of the date has Δt = 0.
3. The heart rate of a sample is the last heart rate sample of the date at or before its time. It
   must not be older than 10 minutes. The heart rate samples are the samples of the TRIMP (see
   below).
4. The effort e of a sample is its MET. When all these conditions are true, e is the larger of the
   MET and MET_hr:
   - `rest_day_hr` and the raised limit are available (see "Energy").
   - The heart rate of the sample is more than the raised limit.
   - VO2max is available.
5. MET_hr = 1 + x × (VO2max / 3.5 − 1), with x = (HR − rest_day_hr) / (max − rest_day_hr). Limit x
   to 0 to 1. Max is the max of the TRIMP.
6. A = the sum of max(0, e − 1) × Δt, in hours. A is the activity above rest in MET-hours.
7. H = the sum of (max(0, e − 1) − max(0, MET − 1)) × Δt, in hours. H is the part of A that comes
   from the heart rate.
8. Load = 100 × A / 33.6. Round it and limit it to 0 to 100.
9. A date without MET samples has no Load. The AccessLink data has steps and activity zones, but no
   MET. Thus a date with only AccessLink data has no Load.

| Constant | Value | Source |
|---|---|---|
| 33.6 MET-hours (Load 100) | (2.4 − 1) × 24: a PAL of 2.4 | FAO/WHO/UNU (2004): a PAL of 2.40 or more is difficult to keep for a long period |
| MET_hr | The percent heart rate reserve is equal to the percent oxygen uptake reserve | Swain and Leutholtz (1997) |
| VO2max | The value of the date, see "Body settings" | |

The method assumes that the MET of the band is equal to the activity cost of FAO/WHO/UNU (a multiple
of the basal metabolic rate). Then PAL ≈ 1 + A / 24. Load 50 is PAL 1.7 and Load 71 is PAL 2.0.

The relation of Swain and Leutholtz comes from exercise. neverhealth also uses it for a raised heart
rate at rest, from `rest_day_hr`. This is an assumption. Below the raised limit, the heart rate does
not count: the normal variation of the heart rate while sitting would add a Load each hour.

During the day, Load shows the value up to the last sync.

### Examples

| Day | A | Load |
|---|---|---|
| 15 hours awake at MET 1.3, sleep at MET 0.9 | 4.5 | 13 |
| The same, with 3 hours of housework and walking at MET 3.5 | 11.1 | 33 |
| The same, with also a training of 2 hours at MET 10 | 28.5 | 85 |

### TRIMP (information)

The column `trimp` keeps the TRIMP of Banister (method version 1). It does not change the Load.

1. Get the heart rate samples of the day. Use the training samples (each second) for the time of a
   training. Use the 24/7 samples for the remaining time. A training is a training file of the
   band. A recording of the training mode of the phone (`phone_training`) is a training only when no
   band file overlaps it.
2. For each sample, calculate the heart rate reserve fraction:
   HRr = (HR − rest) / (max − rest). Limit HRr to 0 to 1.
3. Ignore a sample when HRr is less than 0.30.
4. Calculate the duration Δt of each sample in minutes. Δt is the time to the next sample. The
   maximum Δt is 10 minutes.
5. Calculate the TRIMP of each sample: Δt × HRr × a × e^(b × HRr).
6. TRIMP = the sum of the TRIMP of the day.

| Constant | Value |
|---|---|
| a, b (male) | 0.64, 1.92 |
| a, b (female) | 0.86, 1.67 |
| rest, max | The values of the date, see "Body settings" |

The training mode uses the same rest and max for its zones. When a training shows a heart rate above
max, the app uses that heart rate as the new max (see "Body settings", "A measured peak").

## Energy

Energy is a battery. Sleep charges it. Time awake and physical effort empty it. The basis is the
sleep reservoir of the SAFTE model (Hursh et al. 2004). The physical load uses the maximum acceptable
work time of Wu and Wang (2002). The sources and the reasons are in
[energy-research.md](energy-research.md) and [battery-load-research.md](battery-load-research.md).

Energy = (R% − D × L − 70) / 30 × 100, limited to 0 to 100 (method version 4).

| Part | Name on the screen | What it is |
|---|---|---|
| R% | Reservoir | The sleep reservoir in percent. Sleep fills it, time awake empties it. A night with body signals below normal fills it more slowly. |
| D × L | Physical load | The physical load since the wake-up |

Method version 3 used the effectiveness of SAFTE: R% + C + I − D × L. C is the body clock and I is
the sleep inertia. Since method version 4, C and I are not in Energy. With C,
the battery went up in the evening, also without rest. The body clock still changes the speed of the
sleep (step 3 below).

### The nights

1. A night is a sleep record of the band. The night belongs to the date of the wake-up.
2. A minute is asleep when its start is in a stage of the night that is not "wake". A minute in a
   gap between stages is awake.
3. A date without a sleep record can get a night from the activity classes:
   1. Use the spans of class SLEEP of 10 minutes or more, from 18:00 on the day before to 14:00.
   2. Join two spans when the gap between them is 30 minutes or less.
   3. The night is the joined period with the most minutes asleep. It must have 180 minutes asleep
      or more. Only the spans are asleep.
4. The wake-up of a date is the end of its night.

### The reservoir (SAFTE)

The calculation runs for each minute. T is the time of day of the minute in hours.

1. A date without a night has no Energy. The physical load and the raised heart rate stay available.
2. Find the run of nights without a missing date that ends at the date, at most 7 nights. The
   calculation starts at the end of the first night of this run, with a full reservoir. A missing
   night breaks the run, because the band has no data and the model does not know if the user
   slept.
3. The asleep minutes come from the nights of the run and from the night of the next date.

For each minute:

1. Body clock rhythm: c = cos(2π(T − 18)/24) + 0.5 × cos(4π(T − 21)/24).
2. Awake minute: R = R − 0.5. R stays 0 or more.
3. Asleep minute: SI = −0.55 × c + 0.0026564 × (2880 − R). Limit SI to 0 to 4.4. From the sixth
   minute of each part of sleep, R = R + q × SI. q is the fill factor of the night (see below). Before
   the settle point of the night, R = R + 0.5 × q × SI (see "The settle point in Energy"). R stays
   2880 or less. The first 5 asleep minutes after the sleep onset give no recovery. The same applies
   after each wake period longer than 60 seconds (see "Short wake periods").
4. R% = 100 × R / 2880.
5. C = c × (7 + 5 × (2880 − R) / 2880). C is not in Energy (method version 4).
6. I = −5 × e^(−0.04 × t / SI_end) for t = 0 to 120. t is 0 at the first awake minute after an
   asleep minute, 1 at the next minute, and so on. SI_end is the SI of the last asleep minute. When
   SI_end is 0, I = 0. The first wake-up of the run has no I. I is not in Energy (method version 4).

The default SAFTE model also moves the body clock after travel and shift work. neverhealth does not
do this.

### Short wake periods (method version 7)

SAFTE gives no recovery in the first 5 minutes after each
wake-up, for brief arousals. A short wake period does not start this delay again.

1. A wake period is the time between the end of one stage of sleep and the start of the next stage of
   sleep. Each stage that is not "wake" is a stage of sleep.
2. Thus wake stages that follow each other are one wake period. A gap between stages is part of the
   wake period.
3. A wake period of 60 seconds or less is short. Its length comes from the times of the stages, not
   from the number of awake minutes.
4. An awake minute in a short wake period is a normal awake minute: no fill, and R = R − 0.5.
5. After a short wake period, the delay does not start again. The delay counts only asleep minutes.
   Thus, when a delay runs, the remaining minutes of the delay continue after the wake period.
6. After a wake period longer than 60 seconds, the delay of 5 asleep minutes starts again.
7. The delay at the sleep onset stays. A wake period at the start of a night does not change it.

The body clock, the fill factor q, the settle point and D do not change. Sleep, Readiness, Load and
the stress while still do not change.

The reasons:

- The band records many more wake periods in a night than healthy people have on polysomnography. A
  study of PSG nights gave a median of 20 (PMC7966352), and a different study gave a mean of 13
  (PMC2266273).
- In a home study of a different Polar watch, only 36% of its wake epochs were wake on EEG
  (PMC8957400).
- The Polar AccessLink API calls an interruption of less than 90 seconds "short", and one of 90
  seconds or more "long" ([API documentation](https://www.polar.com/accesslink-api/)). The band has steps of
  30 seconds, thus "less than 90 seconds" is equal to "60 seconds or less".

The evidence on the other side: a study of a newer Polar prototype found no significant difference
from PSG in the total time awake. The watch also found 65% of the wake epochs (PMC11014025).

**The limit of 60 seconds is provisional.** No study tested it. The main risk: a person with many
real short arousals, for example with sleep apnea, loses most of the penalty.

These findings show that the rule is wrong:

- A night with EEG shows that most short wake periods of the band are real.
- After approximately 6 weeks of data: at equal sleep length, nights with more short wake periods for
  each hour come before clearly worse independent signals. An independent signal is not Energy and does
  not use the sleep stages.

Sources:

- Hursh SR, Balkin TJ, Van Dongen HPA. Sleep and performance prediction modeling. Chapter 72 in
  Principles and Practice of Sleep Medicine.
  [PDF](https://saftefast.com/_files/ugd/c8faa9_aad2705e47be417c8ff18d5b8254d410.pdf). This SAFTE
  chapter is the source of the delay after a brief arousal.
- [Sleep-Wake Survival Dynamics in People with Insomnia](https://pmc.ncbi.nlm.nih.gov/articles/PMC7966352/)
  (PMC7966352).
- [Wake Detection Capacity of Actigraphy During Sleep](https://pmc.ncbi.nlm.nih.gov/articles/PMC2266273/)
  (PMC2266273).
- [Performance of Four Commercial Wearable Sleep-Tracking Devices Tested Under Unrestricted
  Conditions at Home in Healthy Young Adults](https://pmc.ncbi.nlm.nih.gov/articles/PMC8957400/)
  (PMC8957400).
- [Performance Evaluation of a New Sport Watch in Sleep Tracking: A Comparison against Overnight
  Polysomnography in Young Adults](https://pmc.ncbi.nlm.nih.gov/articles/PMC11014025/)
  (PMC11014025).

### The fill factor q (method version 3)

The SAFTE-FAST developers put sleep quality on the rate of repletion of the reservoir. Firstbeat
measures the recovery of a night from the heart rate and HRV of the first hours of sleep, against the
history of the person. Readiness does the same with the data of the band. The sources are in
[recharge-research.md](recharge-research.md).

1. q = 1 + k × min(0, R), limited to 0 to 1. R is the Readiness value of the night: the full or the
   early R.
2. Without a Readiness value for the night, q = 1.
3. k = 1/6. **k is provisional.** No study gives this value. With k = 1/6, a night with R = −3
   fills the reservoir at half speed. A night at or above the normal does not change SAFTE.
4. q changes only the fill. The inertia I uses SI without q.

### The settle point in Energy (method version 5)

Each night of Energy has a settle point, from the rules of "The
settle time" (Sleep). This also applies to a night from the activity classes. Sleep and Energy use the
same settle point.

1. An asleep minute before the settle point fills the reservoir at 0.5 × q.
2. A night without a settle time fills at q, as in method version 3.
3. The factor 0.5 changes only the fill. The inertia I uses SI without it.

**The factor 0.5 is provisional.** No study gives this value. Pietilä et al. (2018) found that
alcohol decreased the recovery state of the first 3 hours of sleep by 9 to 39 percentage units.

### The battery scale (method versions 3 and 4)

Method version 3 used two values of SAFTE-FAST as anchors for the
effectiveness: 100 (fully rested) is 100%, and 70 (21 hours awake) is 0%.

Method version 4 keeps the formula, but applies it to R% − D × L, without the body clock and the
inertia. Thus 100% is a full reservoir, and 0% is the reservoir after approximately 29 hours awake
without physical load. Without load, the battery goes down 3.5% each hour awake. No study gives this
use of the anchors.

### The bars

The screen shows the battery with 5 bars. Each bar is 20%: 81% to 100% is 5 bars, 61% to 80% is 4
bars, 41% to 60% is 3 bars, 21% to 40% is 2 bars, 1% to 20% is 1 bar and 0% is no bar. One bar
means: consider going to bed (see "Words on the screen").

### The physical load

1. Use the MET samples, their duration Δt and their effort e from Load.
2. The daytime resting heart rate (`rest_day_hr`):
   1. Use the samples of the 28 days before the date that are awake, in class SEDENTARY and outside
      a training. Awake means outside the period from the start to the end of a night.
   2. Keep the first sample of each 5-minute slot of the clock.
   3. With fewer than 100 samples, also use the samples of the date. With fewer than 100 samples
      after that, the physical load is not available.
   4. `rest_day_hr` is the median.
3. For each MET sample from the wake-up: x = (e − 1) / (VO2max / 3.5 − 1). Limit x to 0 to 1. When
   the heart rate gives the effort, x is equal to the x of MET_hr.
4. When x is 0.24 or more, the sample adds Δt / MAWT to L. MAWT = 26.12 × e^(−4.81 × x) hours.
   Thus L = 1 is one full acceptable workload.
5. At a time t during a sample, the sample adds only the part of Δt before t.
6. Without a night on the date, L starts at 00:00.
7. Without VO2max or without MET samples, the physical load is not available.
8. Without `rest_day_hr`, the effort is the MET.
9. D = 10. **D is provisional.** No study gives this value. 10 is the effect of 5-hour nights in
   SAFTE. After approximately 6 weeks of data, test D (see energy-research.md, "Decisions and open items").

### The values in the score row

| Column | Value |
|---|---|
| `energy` | Energy at the wake-up: the charge of the night, rounded. Empty when the last heart rate sample of the date is before the wake-up. |
| `energy_low` | The lowest Energy (battery) of an awake minute from the wake-up to the last heart rate sample of the date, rounded |
| `physical_load` | L at the last heart rate sample of the date. Empty without `rest_day_hr`. |
| `raised_hr_min` | The minutes with a raised heart rate at rest (see below) |
| `hr_raised_limit` | The raised limit (see below) |
| `active_met_h`, `hr_met_h` | A and H of Load |
| `rest_day_hr` | The daytime resting heart rate |
| `still_min`, `stress_min`, `calm_hr`, `calm_rmssd` | The stress while still (see below) |

The screen shows the Energy of the current minute and what used it since the wake-up. See
[phone-app.md](phone-app.md), "The split of the battery".

### Raised heart rate at rest

This value is information only. It has no effect on Energy.

1. Find the median and the spread of all samples that `rest_day_hr` used, not only one each 5
   minutes. The spread is 1.4826 × MAD, at least 3 bpm. The raised limit is the median + 2 ×
   spread.
2. A sample of the date counts when all these conditions are true:
   - The sample is from the wake-up, or from 00:00 without a night.
   - The sample is awake, in class SEDENTARY and outside a training.
   - Its heart rate is more than the raised limit.
3. `raised_hr_min` is the sum of the Δt of these samples, in minutes. Δt is the same as in the
   physical load.
4. When the screen shows Energy, it uses the `rest_day_hr`, `hr_raised_limit` and `raised_hr_min`
   of the last score row of the date.
5. The raised heart rate is information for Energy. In Load, a heart rate above the raised limit
   counts (see "Load").
6. The laptop also has the activity zones of the AccessLink data. The phone has only band data. Thus,
   while dates with AccessLink data are in the window of 28 days, the raised limit on the laptop can be
   different from the phone. The Load and Energy of these days can then be different too.

### Stress while still (method version 6)

This value is information only. It has no effect on Energy or on another score. The research is in
[settle-research.md](settle-research.md), "Part 3".

The value uses the beat-to-beat intervals (PPI) of the band, kind `ble_ppi247`. The reference is the
calm level of the user, not the normal day. Thus, when the normal day has much stress, a normal day
also shows stress.

1. Use the intervals of the record of the date. The start of each interval is the start of its
   block plus the intervals before it in the block. An offline interval is a gap, not a beat.
2. A beat is good when all these conditions are true:
   - The band has skin contact.
   - The interval is not offline.
   - The error estimate is less than 30 ms.
   - The interval is 333 to 1500 ms (180 to 40 bpm).
3. Put the good beats into periods of 5 minutes of the clock, by their start. A period is valid
   when it has 150 good beats or more.
4. For each valid period, calculate:
   - The heart rate: 60000 / the median interval.
   - The RMSSD: the root mean square of the differences between successive good beats. Two beats
     are successive when the second starts where the first ends (±0.5 ms). Do not use a difference
     of 20% of the mean interval or more: it is an artefact. A period needs 100 differences or more.
5. A still period is a valid period whose start is awake, in class SEDENTARY and outside a
   training. This is the same rule as the rest heart rate of Energy.
6. The calm level comes from the still periods of the date and the 28 days before it. It needs 100
   still periods or more (approximately 8 hours):
   - The calm heart rate is the 25th percentile of their heart rates.
   - The calm RMSSD is the 75th percentile of their RMSSD values.
   - A percentile is linear between the two nearest ranks.
7. A still period of the date is stress when both conditions are true:
   - Its heart rate is more than the calm heart rate + 5 bpm.
   - Its RMSSD is less than 0.8 × the calm RMSSD.
8. `still_min` is 5 × the number of still periods of the date. `stress_min` is 5 × the number of
   stress periods. Without a valid period on the date, all four values are empty. Without a calm
   level, `stress_min` is empty.

The margin of 5 bpm and the factor 0.8 are provisional. The phone keeps the still periods of each
date in its score row (`still`: the minute of the day, the heart rate and the RMSSD). Thus the
phone reads only the beat data of the dates that change. The Energy screen marks the stress periods
on the curve.

The laptop also has the activity classes of the AccessLink data. The phone has only band data. Thus,
while dates with AccessLink data are in the window, the calm level and the stress minutes on the laptop
can be a little different from the phone.

### Example

After seven nights from 23:00 to 07:00, without activity, Energy is approximately 100% at the
wake-up, 72% at 15:00 and 44% at 23:00. With nights from 01:00 to 06:00, Energy is approximately 28
to 32 points lower at the same times.
After the first night of a run, the reservoir is full. Thus Energy is high on that day, also after a
short night.

## Words on the screen

Each score shows one or two words under its value. The word tells
what the value means, so that the user does not read each number as a grade. The words do not change
the scores or the method version. Only the phone shows them (`Reading.kt`, tests in
`ReadingTest.kt`).

| Score | Word | Rule |
|---|---|---|
| Sleep | Good night | Sleep is 85 or more. |
| Sleep | Short night, Restless night, Light sleep, Off schedule, Slow to settle | Sleep is less than 85. The word names the part that lost the most points (see below). |
| Readiness | Above normal | Readiness is 70 or more. |
| Readiness | Normal | Readiness is 31 to 69. |
| Readiness | Below normal | Readiness is 30 or less. The word is amber. |
| Load | Hard day | Load is 71 or more (PAL 2.0). |
| Load | Active day | Load is 50 to 70 (PAL 1.7 to 1.99). For today: "Active so far". |
| Load | Light day | Load is less than 50. For today: "Light so far". |
| Energy | Plenty | Energy is more than 60%: 4 or 5 bars. |
| Energy | Fair | Energy is 21% to 60%: 2 or 3 bars. |
| Energy | Low | Energy is 20% or less: 1 bar or no bar. The word is amber. |

Rules:

1. Sleep: for each part that the score used, calculate weight × (100 − part). The word is the part with
   the highest value: Duration "Short night", Continuity "Restless night", Restoration "Light sleep",
   Regularity "Off schedule", Settle "Slow to settle". If two parts have the same value, use the first
   part in this list.
2. Load: the words do not use the arc. The arc shows the normal range of the user.
3. Readiness without a score ("building") has no word. An early score has the same words.

The reasons for the limits:

- Sleep 85 has no source. It is a reading aid and it is provisional.
- Readiness 70 and 30 are one spread from the normal of the user (R = +1 and R = −1). 50 is the
  normal, thus a typical night gives "Normal".
- Load 50 and 71 are PAL 1.7 and PAL 2.0, the limits of the lifestyle classes of FAO/WHO/UNU (2004):
  1.40 to 1.69 sedentary or light, 1.70 to 1.99 active, 2.00 to 2.39 vigorous.
- Energy 20% and 60% are whole bars. Method version 3 used 23% and 67%: the limits 77 and 90 of
  SAFTE-FAST for effectiveness on the battery scale. Since method version 4, Energy has no body
  clock. Thus the SAFTE-FAST limits do not apply exactly. The bars are a reading aid.

### Readiness on the dial

50 is the normal of the user, thus the value arc of Readiness starts at the top of the dial. A value
below 50 goes to the left. A value above 50 goes to the right. A short mark shows 50. The 30-day bars
of Readiness also start at 50. The other dials and bars start at 0.

### The reason on the detail screen

Each detail screen shows the word and one sentence with the reason:

- Sleep: the part that the word names, with its value. Example: "Duration: 6:10 of 7:20." For
  Settle: "Settle: calm after 3:15." This is the time until the heart rate settled.
- Readiness: each input with 0.5 points or more, up or down. Example: "Against your normal: HRV lower,
  resting heart rate higher." The points of these inputs are amber.
- Load: the activity above rest and the part from the heart rate. Example: "11.1 MET-hours above
  rest, 0.5 from a raised heart rate."
- Energy: the battery is calculated and does not know how the user feels. The word "Low" adds: consider
  going to bed. The ranges of the words are in the part "How the battery is calculated".

## Unusual periods

An unusual period is one or more nights that differ from the normal of the user in the unfavourable direction. It is
not a score. The phone shows the periods on the screen *Unusual periods* (`Periods.kt`). The laptop uses them for
`neverhealth review` (`flags.py`). The two have the same rules, thus they find the same periods.

### Rules

The inputs are columns of the score row. Each input has one unfavourable direction.

| Input | Column | Unfavourable | Floor of the spread |
|---|---|---|---|
| HRV | `hrv_ms` | lower | 3 ms |
| Resting heart rate | `rhr_bpm` | higher | 1.5 bpm |
| Breathing rate | `resp_rate` | higher | 0.4 per minute |
| Sleep score | `sleep` | lower | 4 points |
| Sleep time | `asleep_s` | lower | 0.4 hours |
| Skin temperature | `skin_temp_c` | higher | 0.15 °C |

1. Calculate the normal value and the spread of each input, as in "The personal normal". Do not limit z.
2. An input deviates when z is 2 or more in the unfavourable direction.
3. A day counts when one input has a z of 3 or more, or when two inputs deviate.
4. Days that count and that are at most 2 days apart are one period. Thus one usual day in the middle of a cold does not
   split the period.
5. A value that is exactly on a limit counts. The two copies permit a difference of 10⁻⁹ for this.

Example: the normal HRV is 50 ms with a spread of 3 ms, and the HRV of the night is 38 ms. Then z = (38 − 50) / 3 = −4.
This is one strong deviation, thus the day counts.

The skin temperature is the measured value, not the deviation that Polar calculates. The band gives no deviation. Before
this rule, the laptop used the deviation of Polar, and thus found no skin temperature in the data of the band.

### Where the two can differ

- The laptop can hold more days than the phone, for example after a new phone, or from AccessLink. The normal of the first
  weeks on the phone can then differ.
- A score row that is older than the local copy keeps its method version. Its Sleep score can differ from the laptop.

### Notes

- A note is optional. The app never asks for one, and it sends no reminder.
- The phone keeps each change of a note as one file in `files/notes/` (`NoteStore.kt`). It never replaces a file.
- Each change goes encrypted to the bucket as `raw/_phone_notes/<time>.json`. It holds the id of the note, the first and the
  last day, the text, the tags and the time of the change.
- Of each note, the last written change counts. A change without a text and tags removes the note.
- The tags are the same as in `neverhealth review`: `ziek`, `alcohol`, `laat`, `stress`, `training`, `reizen`, `eten`.
  The app shows them in English.
- `notes.load_all` on the laptop joins these notes and `data/notes.txt`. It never writes a note of the phone to
  `notes.txt`. It skips a record that the app cannot write, for example one with more than 366 days.
- The phone cannot read the bucket. Thus it does not show the notes of the laptop, and a new phone starts without notes.
- The logs never hold the text of a note.

### Test cases of the periods

`tests/fixtures/periods/cases.json` holds the shared cases of the periods, and `tests/fixtures/notes/cases.json` those of
the notes. `make_cases.py` writes the first file, without the code of `flags.py`.

## Test the provisional constants

Six choices in this document have no published source. The laptop can test them on the data of the user:

```bash
uv run neverhealth sync
uv run neverhealth test-constants
```

The command only reads the database. It changes no score. The report holds counts, standardised effects and changes of
scores. It holds no measured value. The effects still come from the health data of the user. Do not put them in a public
file.

### Part 1: evidence

Each test asks if the data shows the effect that a constant assumes. The outcome is a signal that does not use the
constant.

| Constant | The driver | The outcome | The constant is wrong when |
|---|---|---|---|
| D = 10 | The physical load L of the day | HRV of the next night | more L does not give a lower HRV |
| k = 1/6 | How far Readiness R is below 0 | Heart rate while still, on the day after the night | a lower R does not give a higher heart rate |
| Fill factor 0.5 | The part of the sleep before the settle point | The same heart rate | more of this sleep does not give a higher heart rate |
| Short wake period, 60 seconds | Short wake periods for each hour of sleep | The same heart rate | more short wake periods give a higher heart rate |
| Stress limits, 5 bpm and 0.8 | The part of the still time with stress | HRV of the next night | more stress does not give a lower HRV |
| Settle margin, 3 bpm | No test | No test | Only part 2 applies |

The rules:

1. The heart rate while still is the median of the samples after the wake-up that `rest_day_hr` can use. A day needs 12
   samples.
2. Each test is a linear regression. All tests use the weekend and the trend over time as controls. They also use the
   sleep time of the night of the outcome, and the outcome signal of one step earlier. The test of the fill factor also
   uses R. The test of stress also uses L.
3. The tests do not use a day with the tag `ziek` or `alcohol` on that day or on the next day.
4. The effect is in standard deviations (SD): the change of the outcome for 1 SD more of the driver.
5. Consecutive days are not independent. The errors are HAC errors with 3 lags. Holm corrects the p-values for five
   tests.
6. With fewer than 42 usable days, a test gives no result.
7. "Effect aangetoond" needs a corrected p-value below 0.05. "Geen effect van betekenis" needs a 95% interval that stays
   below 0.2 SD in the expected direction. All other results are "onbeslist".

A test can show that an effect exists. **It cannot give the value of a constant**, because the outcome is not in Energy
points. Thus D can stay provisional after a positive test. The data is of one person and no one controlled the days. A
different cause, for example stress on training days, can give the same result.

**The number of days.** A simulation with invented days gave the chance that a test finds a real effect. It used the
strictest Holm limit:

| Usable days | Effect 0.2 SD | Effect 0.3 SD | Effect 0.5 SD | No effect, but the test reports one |
|---|---|---|---|---|
| 42 | 24% | 45% | 86% | 3% |
| 60 | 28% | 58% | 95% | 3% |
| 90 | 43% | 76% | 99% | 2% |
| 180 | 67% | 97% | 100% | 2% |

Thus 6 weeks find only a large effect. "Onbeslist" after 6 weeks is not a reason to change a constant. Repeat the test
after 90 days and after 180 days. More repeats increase the chance of a false result.

### Part 2: weight

The command calculates the newest 60 days again with a lower and a higher value of each constant. It shows the change of
the lowest Energy of the day, of Sleep, or of the part of the still time with stress. It also shows on how many days the
word of Energy changes. A constant that changes almost nothing does not need more tests.

### The decision

1. Keep a constant when its test supports it, or when the weight is small.
2. Discuss a change with the user when a test speaks against the constant and the weight is not small.
3. In all other cases, the constant stays provisional.
4. To change a constant, follow "Change a method".

| Constant | State | Reason |
|---|---|---|
| D, k, fill factor 0.5, short wake period, settle margin, stress limits | Provisional | No test with real data yet |

## Where the calculation runs

The phone calculates the scores. The laptop has a copy of each formula.

- After each sync, the phone calculates the scores again, from the first date of the sync to today.
  The local copy holds 30 days, which is sufficient for the 28-day normal. The first time, the phone
  starts at the oldest date in the local copy.
- After an update to a new method version, the phone calculates the rows of the local copy again: up
  to 31 days (today and the 30 days before it). It
  keeps the method version of this calculation in `files/scores/method`. Rows older than the local
  copy keep their method version.
- The Energy on the Today screen is a calculation of the current minute. It uses the
  `rest_day_hr` of the score row, thus the screen does not read 28 days of heart rate again.
- Energy uses the laptop files `src/neverhealth/energy.py` and the phone file `Energy.kt`.
- The phone keeps one score row for each date, for all time, in `files/scores/<date>.json`. The
  30-day trend and the arc use these rows.
- The phone sends each changed score row encrypted to R2, as kind `_phone_scores` with the date as
  key. The laptop does not use this kind to build the database.
- The laptop calculates the scores again from the raw data in `src/neverhealth/scores.py`.
  `uv run neverhealth scores` shows the laptop values. The column "telefoon" shows the values of the
  phone that are different.
- Each score row holds the date, the scores, the parts and inputs, and the method version. The
  screens show the parts and inputs, as principle 4 in [AGENTS.md](../AGENTS.md) requires.

### Test cases

- `tests/fixtures/scores/` holds synthetic test cases: input days and the expected scores. The
  Energy cases are in `tests/fixtures/scores/energy/`. The cases for short wake periods are in
  `tests/fixtures/scores/wake/`.
- `tests/fixtures/scores/make_cases.py` writes the test cases. It calculates the expected values
  from this document, without the code of `scores.py` or `energy.py`.
- The Python tests and the Android unit tests read the same test cases.
- Use only synthetic data in the test cases.
- The parity check runs the phone code and the laptop code on the same band records. It compares each
  column of the score rows. See the `phone-test` skill, "Parity of the scores".

### Change a method

1. Change this document first.
2. Increase the method version.
3. Update the test cases.
4. Change `scores.py` and the Kotlin code. Run the two test suites and the parity check.
5. Calculate the history again on the laptop. Keep the method version in each score row.
