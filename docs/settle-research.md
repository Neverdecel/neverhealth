# Research: settle time, early spread and daytime stress

This document holds the research for method versions 5 and 6. The methods are in [scores.md](scores.md).

The decisions:

1. Sleep gets a fifth part: the settle time of the night heart rate (Part 1).
2. Energy: the minutes asleep before the heart rate settles fill the reservoir at half speed (Part 1).
3. Early Readiness uses only the published spread, not the own spread (Part 2).
4. Daytime stress from the beat-to-beat data: show the stress minutes as information first (Part 3).

Two rejected options:

- "The heart rate overrules sleep and wake". After alcohol or a hard training, a person can sleep
  with a high heart rate. This rule would call that time awake.
- "Keep Energy physical only".

## The problem

A person can lie still and awake for a part of the night. A band on the wrist then records sleep. Thus
a restless night can get a high Sleep and a normal Readiness.

**Example values.** The nights in this document are invented examples. They are not measured data of a
person. The equations of the methods give the results. Nights A, B and C are the nights of
[recharge-research.md](recharge-research.md). Night D has a restless first part and a calm second part.

| Example night | Asleep | Awake | Night RHR | HRV | Sleep |
|---|---|---|---|---|---|
| B | 7:30 | 30 min | 50 bpm | 62 ms | 94 |
| C | 7:20 | 40 min | 76 bpm | 26 ms | 91 |
| D | 7:20 | 40 min | 64 bpm | 40 ms | 91 |

Sleep is the score of method version 4, with a Restoration of 100 and without Regularity.

For the band, the three nights look almost the same. A band on the wrist cannot see the difference
between a person who lies still and awake and a person in light sleep. The heart rate shows the
difference. In night D, the heart rate stays high after the start of sleep at 22:30:

| Time | 22:30 to 00:25 | 00:30 to 01:25 | 01:30 to 06:30 |
|---|---|---|---|
| HR (bpm) | 74 | 70 | 60 |

The band can mark a part of the restless time as deep sleep or as REM. Deep sleep has the lowest heart
rate of the night. Thus a high heart rate during that time shows that the stage can be wrong. The tables
are a description. They are not evidence.

## Part 1: the settle time

### Sources

- **Trinder et al. 2001.** The HF and LF parts of the HRV change abruptly at sleep onset and then
  stay constant in each sleep stage. The heart rate also changes with the time of night, from the
  body clock.
- **Hall et al. 2004.** 59 healthy adults, a speech task just before sleep. The stress decreased
  the parasympathetic activity in NREM and REM sleep. A higher sympathetic balance in NREM sleep
  went with worse sleep maintenance and less delta activity.
- **Pietilä et al. 2018.** 4098 Finnish employees, beat-to-beat data in daily life. Alcohol
  decreased the recovery state in the first 3 hours of sleep: by 9.3, 24.0 and 39.2 percentage units
  for a low, moderate and high intake.
- **Firstbeat 2015 (recovery white paper).** For the sleep time, the Recovery Index uses "a 4-hour
  window starting 30 minutes after going to bed".
- **Oura (glossary, vendor text).** The Recovery Index is the time asleep after the heart rate
  reaches its lowest point of the night. Six hours or more after this point is "optimal". The formula
  is not public.

No source gives a published formula for a settle time. Firstbeat and Oura do not publish their
formulas. Thus the method below is our own. It uses the window of Firstbeat for the scale.

### Method

1. Use the 24/7 heart rate samples from the start to the end of the night.
2. The settled level H is the median of the samples in the second half of the night.
3. For each sample from 30 minutes after the start, calculate the median of the samples in the 30
   minutes up to and including that sample.
4. The settle point is the first sample with a median of H + 3 bpm or less.
5. The settle time T is the time from the start of the night to the settle point.

The part of Sleep: Settle = 100 × (1 − (T − 30) / 240), limited to 0 to 100. Thus 30 minutes or
less gives 100, and 4 hours 30 minutes or more gives 0. The weight is 0.20, the same as Continuity.

In Energy, the minutes asleep before the settle point fill the reservoir at q × 0.5.

### Simulation with the example nights

| Example night | First hour HR | Level H | Settle time T | Settle part |
|---|---|---|---|---|
| A | 60 bpm | 56 bpm | 30 min | 100 |
| B | 54 bpm | 49 bpm | 45 min | 94 |
| C | 90 bpm | 68 bpm | 285 min | 0 |
| D | 74 bpm | 60 bpm | 195 min | 31 |

The settle point of night D is 01:45: 195 minutes after 22:30.

Sleep with the settle part (weight 0.20, without Regularity until 14 nights):

| Example night | Sleep now | Sleep, weight 0.20 | Sleep, weight 0.35 |
|---|---|---|---|
| B | 94 | 94 | 94 |
| C | 91 | 74 | 65 |
| D | 91 | 80 | 74 |

Energy after night D, at the wake-up and at 17:30 (with the published spread of Part 2). The example
has two nights from 22:30 to 06:30, one period of sleep each, and no physical load. The second night
is night D:

| Minutes asleep before the settle point | At the wake-up | At 17:30 |
|---|---|---|
| Method version 4 | 96% | 57% |
| Fill at q (only Part 2) | 92% | 54% |
| Fill at q × 0.5 (decided) | 87% | 49% |
| No fill | 82% | 43% |
| Awake | 75% | 37% |

### Limits

- The margin of 3 bpm and the factor 0.5 have no source. They are provisional.
- The heart rate also goes down during the night because of the body clock (Trinder et al. 2001).
  Thus a slow and regular decrease can give a settle time of more than 30 minutes on a calm night.
- The band gives one 24/7 sample each 5 minutes at rest. Thus the 30-minute median uses
  approximately 6 samples.
- The settle time and Readiness use the same night. A night with a high heart rate lowers both. Thus
  the two changes of the fill overlap a little.

## Part 2: early Readiness with the published spread

### The problem

Method version 3 uses the larger of the own spread (1.4826 × MAD) and the published spread. Night D
has 3 earlier nights: 57, 50 and 76 bpm. Night C (76 bpm) is unusual. It makes the own spread of RHR
10.4 bpm, against a published spread of 4.3 bpm. Thus night D (64 bpm, HRV 40 ms) gives a Readiness
of 36, which is "Normal".

### Method

With 3 to 13 earlier nights, the spread is the larger of the floor of the input and the published
variation × the normal value (Bellenger et al. 2022). The own spread is not used. From 14 nights,
the method of [scores.md](scores.md) applies without a change.

### Simulation with the example nights

| Night | Spread RHR | Spread HRV (ln) | z RHR | z HRV | Readiness | q |
|---|---|---|---|---|---|---|
| D, method version 4 | 10.4 bpm | 0.32 | +0.67 | −0.70 | 36 | 0.88 |
| D, method version 5 | 4.3 bpm | 0.21 | +1.62 | −1.06 | 25 | 0.79 |

### Limits

- With 3 to 13 nights, the spread does not follow the user. A user with a large natural variation
  gets z values that are too large until 14 nights.
- At 14 nights the spread can change in one step, from the published value to the own value.

## Part 3: daytime stress from the beat-to-beat data

### Sources

- **Firstbeat 2014 (stress and recovery white paper).** Stress is a state with "individual HR
  elevated" and "HRV decreased from the individual's basic resting level". Physical activity is
  separate: an oxygen consumption above 30% of VO2max is physical activity, 20% to 30% is daily
  physical activity. "Body resources accumulate during recovery periods and decrease during stress
  reactions." The white paper gives no thresholds and no formula for the resources. The detection
  uses neural networks (patent US 7,330,752).
- **Castaldo et al. 2019.** HRV features of 1 to 5 minutes are valid replacements for the 5-minute
  features in the detection of mental stress.

### The data

The band records the beat-to-beat intervals (PPI) all day. The phone keeps 30 days of them. The method
uses 5-minute periods that are awake, in class SEDENTARY and outside a training.

- The median heart rate and the median RMSSD of a full day hide short periods of stress. Thus the method
  counts the minutes with stress.
- The band sets the `moving` flag for most beats of the day, also at rest. Thus a method that uses only
  beats without this flag has too few beats.

### Decision

Show the stress minutes as information first. An effect on the battery needs approximately 3 weeks of
data, when the daytime normal of a user is stable.

### The reference: the calm level

A reference from the normal day shows little when the normal day already has much stress. Firstbeat
uses the resting level of the person. We compared three references, with the rule "heart rate more than
the reference + 5 bpm, and RMSSD less than 80% of the reference":

| Reference | Property |
|---|---|
| Normal day: median of the still periods | Shows little difference between days, when a normal day already has much stress |
| Calm level: calmest quarter of the still periods | Shows the clearest difference between days |
| Settled sleep: the night after the settle point | Shows a difference on fewer days than the calm level |

A stricter rule (10 bpm and 70%) shows a smaller difference between days. This comparison used a small
number of days of one person. It is not a validation.

For the night, the RMSSD of the band and of this method agree (a difference of 3 ms or less in the test).

### Decisions

1. Reference: the calm level of the user. The calm heart rate is the 25th percentile and the calm
   RMSSD is the 75th percentile of the still periods of 28 days.
2. Rule: a heart rate more than the calm level + 5 bpm, and an RMSSD less than 80% of the calm
   level. Provisional. A meta-analysis of laboratory studies found a lower HRV during mental stress
   than at rest (Castaldo et al. 2015). No published threshold for daily life exists.
3. Periods: only still periods (awake, class SEDENTARY, outside a training). The band cannot
   separate a heart rate from movement and a heart rate from stress. Firstbeat and Garmin also
   measure stress only at rest. The rush during movement is already in Load.
4. Screen: the minutes and the part of the still time on the Energy screen, and marks on the curve.
   Not on Today.

The method is in [scores.md](scores.md), "Stress while still" (method version 6).

## Sources

- Trinder J, et al. Autonomic activity during human sleep as a function of
  time and sleep stage. J Sleep Res 2001, 10:253–264.
  [PubMed](https://pubmed.ncbi.nlm.nih.gov/11903855/)
- Hall M, Vasko R, Buysse D, et al. Acute stress affects heart rate variability during sleep.
  Psychosom Med 2004, 66(1):56–62. doi:10.1097/01.psy.0000106884.58744.09
- Pietilä J, Helander E, Korhonen I, et al. Acute effect of alcohol intake on cardiovascular autonomic
  regulation during the first hours of sleep in a large real-world sample of Finnish employees. JMIR
  Ment Health 2018, 5(1):e23. doi:10.2196/mental.9519
- Firstbeat Technologies. Recovery analysis for athletic training based on heart rate variability,
  2015. [PDF](https://www.firstbeat.com/wp-content/uploads/2015/10/Recovery-white-paper_15.6.20153.pdf)
- Firstbeat Technologies. Stress and recovery analysis method based on 24-hour heart rate
  variability, 2014. [PDF](https://www.firstbeat.com/wp-content/uploads/2015/10/Stress-and-recovery_white-paper_20145.pdf)
- Oura. Glossary: Recovery Index. [Help page](https://support.ouraring.com/hc/lv/articles/5949130374547-Glossary)
- Castaldo R, et al. Ultra-short term HRV features as surrogates of short
  term HRV: a case study on mental stress detection in real life. BMC Med Inform Decis Mak 2019.
  [Article](https://link.springer.com/article/10.1186/s12911-019-0742-y)
- Castaldo R, Melillo P, Bracale U, et al. Acute mental stress assessment via short term HRV
  analysis in healthy adults: a systematic review with meta-analysis. Biomed Signal Process Control
  2015, 18:370–377. [PDF](https://core.ac.uk/download/42608485.pdf)
- Bellenger CR, Miller DJ, Halson SL, et al. Evaluating the typical day-to-day variability of
  WHOOP-derived heart rate variability in Olympic water polo athletes. Sensors 2022.
  [PMC9505647](https://pmc.ncbi.nlm.nih.gov/articles/PMC9505647/)
