# neverhealth

**An Android app that shows your sleep, recovery, load and energy from a Polar Loop band, and keeps the data
under your own control.**

<p align="center">
  <a href="docs/features.md"><img src="docs/images/hero.png" width="100%" alt="Four screens of the app: Today with the scores of the day, Sleep with the sleep stages, Energy as a battery, and Trends of a month"></a>
</p>

The app reads the band through Bluetooth, without the Polar cloud. It compares you only with your own normal
range. It encrypts the data and sends it to your own storage. A command line tool on your laptop makes a local
database of your full history.

*All images show the real screens with the synthetic data of an invented person.*

> **Not a medical device.** neverhealth gives no medical advice and no diagnosis. The values are estimates
> from a wrist sensor. Do not use them for a medical decision. If you worry about your health, ask a doctor.

> **Not affiliated with, or endorsed by, Polar or WHOOP.** Their names describe the band and other products
> only.

This is a personal project for technical users. To start, you build the app yourself. Read ["Status and
limits"](#status-and-limits) first.

## What the app shows

| Part | The question that it answers |
|---|---|
| **Today** | How is my day, on one screen? |
| **Sleep** | How long and how well did I sleep, and which part cost points? |
| **Readiness** | Do the body signals of this night differ from my own normal? |
| **Load** | How much did this day ask of my body, with and without sport? |
| **Energy** | How full is my battery now, and what used it? |
| **Stress while still** | When was my heart rate high and my HRV low while I sat still? |
| **Trends** | What changes over a week, a month or 6 months? |
| **Unusual periods** | Which nights were not normal for me, and what happened then? |
| **Training** | What are my heart rate, zone and speed during a ride or a workout? |
| **Loop** | Did the app read the band, and where does my data go? |

<table>
  <tr>
    <td width="25%"><img src="docs/images/readiness.png" alt="The Readiness screen: the score, the heart rate through the night, and the four inputs against the normal range"></td>
    <td width="25%"><img src="docs/images/load.png" alt="The Load screen: the score, the load through the day, the heart rate zones, and the part of a training"></td>
    <td width="25%"><img src="docs/images/ride.png" alt="The live screen of a bike ride: heart rate, zone, speed and distance"></td>
    <td width="25%"><img src="docs/images/loop.png" alt="The Loop screen: the battery of the band, the reads of today, and the way of the data"></td>
  </tr>
  <tr>
    <td align="center"><b>Readiness</b><br>Each input against your normal</td>
    <td align="center"><b>Load</b><br>The whole day, not only sport</td>
    <td align="center"><b>Training</b><br>Heart rate and speed, live</td>
    <td align="center"><b>Loop</b><br>Reads without your help</td>
  </tr>
</table>

**[See each feature with its image and its limits →](docs/features.md)**

On the laptop, you get all data in a DuckDB database, the periods that deviate from your normal, your own
notes, and notebooks. See [docs/laptop.md](docs/laptop.md).

## What is different

- **No journal.** The app has no daily questions and no reminders. You wear the band, and the app reads it. On
  the laptop, you can explain a period that deviates, afterwards.
- **Your own normal.** The normal range comes from your last 28 days, not from a population average.
- **Open methods.** [docs/scores.md](docs/scores.md) has the calculation of each score. The app shows the inputs.
- **No vendor cloud and no subscription.** The data goes only to storage that you control.
- **Full history.** Your phone, your bucket and your laptop keep all data. You can always go back to Polar Flow.

## How the data flows

The bucket and the laptop are optional. Without them, the phone app keeps all data on the phone.

```
Polar Loop
    │  Bluetooth
    ▼
Phone app     reads the band, calculates and shows the scores
    │  encrypted on the phone
    ▼
Your bucket   Cloudflare R2, holds only encrypted data
    │  neverhealth sync, with the key that only you have
    ▼
Your laptop   raw files → DuckDB → notebooks, SQL or an AI agent
```

## Status and limits

In use by its author. The database and the scores have tests. The app has operated with one Polar Loop and
one Android phone.

- The phone app needs Android 13 or later. There is no app in a store, no service and no iPhone app.
- An APK on the [release page](https://github.com/Neverdecel/neverhealth/releases) operates without a laptop. All data then
  stays on the phone, and in an encrypted backup file at a place that you choose. It cannot update the app that you build yourself. See
  [docs/release.md](docs/release.md).
- Development and use are on Linux. The tool does not run on Windows. macOS is not tested.
- The messages of the command line are in Dutch. The phone app and the documentation are in English.
- You give your body values in the app. A Polar account is not necessary.
- The scores are not validated. Some constants are provisional. [docs/scores.md](docs/scores.md) names them.
- Without Polar Flow, the app deletes old files from the band after the upload. This part has no test with a real
  band yet. See [docs/phone-app.md](docs/phone-app.md), "Clean the band".
- Polar can change the firmware or the SDK of the band. Then the app can stop until someone changes it.

## Try it with synthetic data

You need [uv](https://docs.astral.sh/uv/) and git. You need no band, no account and no keys. This shows the
laptop part, not the phone app.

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

## Set up your own band

**Only a phone:** you need a Polar Loop and an Android phone. Follow [docs/release.md](docs/release.md).

**With your own encrypted storage and a laptop:** you need a Polar Loop, an Android phone, a Cloudflare account with R2, a Polar account for the first setup, and a
laptop with the Android build tools. Follow [docs/setup.md](docs/setup.md).

## Privacy

- **No service of this project.** The project has no server, no account, no analytics and no advertising. The
  author gets no data from you.
- **On the phone:** the app keeps the band data and all its score rows in its private storage. It packs days that
  are older than 30 days. It does not delete them.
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

## Documentation

| Document | Content |
|---|---|
| [docs/features.md](docs/features.md) | Each feature of the app, with an image and its limits |
| [docs/setup.md](docs/setup.md) | How to set up your own band, and how to update |
| [docs/release.md](docs/release.md) | How to install an APK of the release page, and how to make a release |
| [docs/laptop.md](docs/laptop.md) | The command line, the notes, the database and the project structure |
| [docs/scores.md](docs/scores.md) | The method of each score |
| [docs/phone-app.md](docs/phone-app.md) | The design of the phone app |
| [android/README.md](android/README.md) | How to build, install and test the phone app |

## Contribute

Read [CONTRIBUTING.md](CONTRIBUTING.md). Never put health data in an issue or a pull request. Report a
vulnerability as [SECURITY.md](SECURITY.md) tells.

## License

[MIT](LICENSE). The license does not cover third-party parts, for example the Polar BLE SDK in the phone app.
See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
