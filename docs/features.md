# What the app does

This document shows each feature of the neverhealth phone app (version 0.21.0). For each feature, it tells what you
see, which question it answers, and what its limits are.

All images show one invented person on one invented day. The screens are the real screens of the app. A test makes the
images from synthetic data (see [android/README.md](../android/README.md), "Images for the documentation").

> **Not a medical device.** The values are estimates from a wrist sensor. The scores are not validated. Do not use
> them for a medical decision.

Contents: [Today](#today) · [The day](#the-day) · [Sleep](#sleep) · [Readiness](#readiness) · [Load](#load) ·
[Energy](#energy) · [Stress while still](#stress-while-still) · [Trends](#trends) · [Unusual periods](#unusual-periods) · [Training](#training) ·
[Live ride](#live-ride) · [Loop](#loop) · [About you](#about-you) · [On the laptop](#on-the-laptop)

## Today

<img src="images/today.png" width="300" align="right" alt="The Today screen: live values, the last 7 days, three dials, Energy, and the night values">

**The question:** How is my day, on one screen?

**What you see:**

- The heart rate and the skin temperature of this moment, while the app is open.
- The last 7 days. Tap a day to see it.
- Three dials: Sleep, Readiness and Load. The thin outer arc is your normal range. A word tells what the value means.
- The Energy battery of this minute.
- Five night values, each against your normal range: HRV, resting heart rate, breathing rate, skin temperature and
  sleep time. A value outside your range is amber.

**Limits:**

- Your normal range needs 14 days of data. Before that, Readiness gives an early score after 3 nights.
- The live values use more battery of the band while the app is open.

<br clear="all">

### Dark and light

<img src="images/today-light.png" width="300" align="right" alt="The Today screen in the light mode: dark text on white cards">

The app is dark or light, as the setting of your phone. When the setting changes, the open screen changes too. A ride
continues, and the chosen day stays. The app has no setting of its own for this.

The screens also follow the text size of your phone. With large text, values that do not fit next to each other go under
each other. During a training, the *Stop* button is always visible.

The other images in this document show the dark mode.

<br clear="all">

## The day

<img src="images/today-day.png" width="300" align="right" alt="The lower part of the Today screen: steps, active time, and the heart rate of the day with the sleep and a training">

**The question:** What did I do, and what did my heart rate do?

**What you see:** the steps, the active time, and the heart rate from midnight to now. The line under the graph shows
your sleep and your trainings.

**Limits:**

- The band measures the heart rate each 5 minutes, except during a training. A short peak can be missing.
- The day totals can be too low after a reset of the band.

<br clear="all">

## Sleep

<img src="images/sleep.png" width="300" align="right" alt="The Sleep screen: the score, the sleep stages, and the five parts of the score">

**The question:** How long and how well did I sleep, and which part cost points?

**What you see:**

- The time asleep, and the sleep stages through the night.
- The five parts of the score, and the share of each part in the score: duration, continuity, restoration, regularity and settle. Settle is
  the time until your heart rate became calm.
- The score of the last 30 days.

**Limits:**

- The band estimates the sleep stages from the wrist. It cannot see the difference between light sleep and a person
  who is awake and does not move.
- Only the main sleep counts. A nap has no score.

Method: [scores.md](scores.md#sleep).

<br clear="all">

## Readiness

<img src="images/readiness.png" width="300" align="right" alt="The Readiness screen: the score, the heart rate through the night, and the four inputs against the normal range">

**The question:** Do the body signals of this night differ from my own normal?

**What you see:**

- The score. 50 is your own normal, thus the arc starts at the top of the dial.
- The heart rate through the night against your normal band.
- The four inputs, with their points and their share in the score: HRV, resting heart rate, skin temperature and breathing rate.

**Limits:**

- The score tells that a signal differs. It does not tell why.
- You cannot compare your score with the score of another person.
- With fewer than 14 nights, the score is early and uses only HRV and the resting heart rate.

Method: [scores.md](scores.md#readiness).

<br clear="all">

## Load

<img src="images/load.png" width="300" align="right" alt="The Load screen: the score, the load through the day, the heart rate zones, and the part of a training">

**The question:** How much did this day ask of my body, with and without sport?

**What you see:**

- The Load of the whole day, and how it grew.
- The time in each heart rate zone.
- The part of each training.
- The part that came from a raised heart rate without much movement, for example on a bike.

**Limits:**

- A raised heart rate counts for each cause: sport, stress, heat or illness. The app does not know the cause.
- The heart rate part needs your maximum heart rate and your VO2max. You give them on [About you](#about-you). When one
  is an estimate, the screen says so.

Method: [scores.md](scores.md#load).

<br clear="all">

## Energy

<img src="images/energy.png" width="300" align="right" alt="The Energy screen: a battery of 24 percent, and what used it since the wake-up">

**The question:** How full is my battery now, and what used it?

**What you see:**

- A battery. Sleep charges it. The time awake and effort use it.
- The split of today: the start value, the time awake, movement, a raised heart rate, and what is left. The numbers
  add up.
- A comparison with your own earlier days at the same time after the wake-up.
- Why the battery did not start at 100%.
- The full calculation. Tap "How the battery is calculated" to open it.

**Limits:**

- The battery is a calculation from a published sleep model. It does not know how you feel.
- The weight of the effort is provisional. No study gives this value.
- Without a night from the band, there is no battery for that day.

Method: [scores.md](scores.md#energy).

<br clear="all">

## Stress while still

<img src="images/stress.png" width="300" align="right" alt="The lower part of the Energy screen: the curve with amber marks, why the battery started at its value, and the stress minutes">

**The question:** When was my heart rate high and my HRV low while I sat still?

**What you see:** the minutes in which you were awake and still, with a heart rate above and an HRV below your own calm
level. Amber marks on the Energy curve show when. The image also shows the card "Why it started at …" of Energy.

**Limits:**

- The value is information only. It changes no score.
- It shows a state of the body, not a feeling. Coffee, heat or illness can give the same signals.
- The limits are provisional. The calm level needs approximately 8 hours of still time first.

Method: [scores.md](scores.md#stress-while-still-method-version-6).

<br clear="all">

## Trends

<img src="images/trends.png" width="300" align="right" alt="The Trends screen: Sleep, Readiness, Load, HRV and resting heart rate of a month">

**The question:** What changes over a week, a month or 6 months?

**What you see:** Sleep, Readiness, Load, HRV and the resting heart rate, with the average of the period and your normal
range. For 6 months, each bar is one week.

**Limits:**

- The trends start with the first data that the app read.
- The app shows the change. It does not tell the cause.

<br clear="all">

## Unusual periods

<img src="images/unusual.png" width="300" align="right" alt="The screen Unusual periods: the dates, the values that differed, and a note about a cold">

**The question:** Which nights were not normal for me, and what happened then?

Open this screen with the card *Unusual periods* at the end of the Trends tab.

**What you see:**

- The periods in which your nights were less good than your own normal range, the newest first.
- For each period, the values that differed, with the largest difference and your normal value of that night.
- Your note. Tap a cause, write a text, or do nothing. The app never asks for a note, and it sends no reminder.

You can change or remove a note at all times. The notes go encrypted to your bucket, and the laptop uses them.

**Limits:**

- Your normal range needs 14 nights.
- The app does not know the cause. Illness, alcohol, stress, heat and hard training can give the same signals.
- Approximately six days in a year deviate by chance.
- Notes that you make on the laptop do not show on the phone. A new phone starts without notes.

Method: [scores.md](scores.md#unusual-periods).

<br clear="all">

## Training

<img src="images/training.png" width="300" align="right" alt="The Training screen: the heart rate zones, the buttons Ride and Workout, and the last training">

**The question:** Which heart rate belongs to which zone, and how was my last training?

**What you see:**

- Your five heart rate zones.
- Two buttons: *Ride* measures the speed with the GPS of the phone. *Workout* records only the heart rate.
- A switch for the place of the band: wrist or upper arm.
- Your last training.
- The word "estimated" when the zones use an estimated heart rate.

**Limits:**

- You start a training in the app. There is no automatic detection in the training mode.
- There are no other sports yet.

<br clear="all">

## Live ride

<img src="images/ride.png" width="300" align="right" alt="The live screen of a bike ride: heart rate 147 in zone 2, and the speed in kilometers per hour">

**The question:** What are my heart rate, zone and speed now?

**What you see:** the heart rate and the speed in large figures, for a phone on the handlebar. Under them are the
distance, the averages, the skin temperature and the time in each zone. Stop needs two taps, so a bump does not end the
ride.

**Limits:**

- The app never keeps a GPS position. Thus there is no map of your route.
- When the heart rate increases fast, the live value can be behind for some time.
- The ride and the live data need more tests with a band.

<br clear="all">

## Loop

<img src="images/loop.png" width="300" align="right" alt="The Loop screen: the battery of the band, the reads of today, and the way of the data from the band to the bucket">

**The question:** Did the app read the band, and where does my data go?

**What you see:**

- The battery and the firmware version of the band.
- The reads of today. The app reads the band when it comes near, and every 2 hours. You do not have to start a read.
- The way of your data: from the band to the phone, and encrypted to your own bucket.
- What waits for upload, and the storage on the band.
- The history on this phone: the number of days with data from the band, and their size. After 30 days, the app packs a
  day and keeps it. It does not delete it.

The app shows a button only when it needs you, for example when Bluetooth is off.

Without a bucket, all data stays on the phone. The tab then shows the way from the band to the phone, the card *Backup*, and *Share
the app log*. The shared log holds no device ID, no Bluetooth address and no measured value.

The card *Backup* is for an app without a bucket. You choose a place one time, for example Google Drive, and you set a password. The
app then keeps one encrypted file at that place, and makes it again approximately one time each day. It reads the file back and
compares it. The card shows the time of the last good backup. On the same screen, you can bring in a backup file, for example from an
earlier phone. The app adds what is not there yet, and replaces nothing. See [release.md](release.md), "Set up the backup".

**Limits:**

- The app does not update the firmware of the band. Polar Flow does this.
- The older days are not on a screen yet. The trends use the scores, and the app also keeps these for all time.
- An app before this function deleted its days after 30 days. The history on the phone does not get these days back.
- With less than 1 GB of free space on the phone, the app shows a line. It continues to pack, because this gives space.
  When a day does not fit for the packing, it stays as it is. The app deletes nothing.
- Nobody can open a backup without its password. The app cannot reset it.
- Without a bucket, the app deletes old data from the band only when it is in a backup outside the phone. Without such a backup, the
  band can become full after some weeks.
- Without Polar Flow, the app deletes old files from the band after the upload. This part has no test with a real band
  yet. See [phone-app.md](phone-app.md), "Clean the band".
- Polar Flow on the same phone deletes data from the band after it reads it. Then this app does not get everything.

<br clear="all">

## About you

<img src="images/about-you.png" width="300" align="right" alt="The screen About you: sex, birth date, height, weight, and the estimated maximum heart rate">

**The question:** Which values of my body does the app use, and how do I change them?

**What you see:** your sex, birth date, height, weight, maximum heart rate, resting heart rate and VO2max. Open the
screen with the card *About you* on the Loop tab.

- A change applies from today. Your earlier scores stay the same. Only your very first values apply to all
  days, also when you correct them on the same day.
- For the last three values, you can choose "I don't know". The app then makes an estimate, and shows the word
  "estimated" here and with Load, Energy and your heart rate zones.
- The values stay after an update of the app. An encrypted copy of each change goes to your bucket.

**Limits:**

- An estimate can be far from your real value. It does not change on your birthday or with a later weight. When you
  correct your birth date or sex, the app calculates it again.
- The app estimates the maximum heart rate and the VO2max only for the ages 20 to 79.
- The band knows only male and female.
- When a training shows a heart rate above your maximum, the app uses that heart rate.

Method: [scores.md](scores.md#body-settings).

<br clear="all">

## On the laptop

The laptop part has no app screens, thus this section has no images. Its messages are in Dutch.

| Feature | The question that it answers |
|---|---|
| Database | What does my full history hold? All data is in one DuckDB file for SQL and Python. |
| Deviations and notes | Which periods were not normal for me, and what happened then? You explain them afterwards, or not at all. The notes of the phone are here too. |
| Scores | Do the phone and the laptop calculate the same? The laptop calculates each score again from the raw data. |
| Notebooks and local pages | What relations are in my data? You can explore them in your browser, without a server of another party. |

Reference: [laptop.md](laptop.md).
