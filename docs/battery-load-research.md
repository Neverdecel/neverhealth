# Research: an Energy battery that drains, and a Load for the whole day

This document holds the research and the proposals for method version 4. The method is in
[scores.md](scores.md).

The two aims:

1. Energy shows a battery with bars. When only one bar remains, the user must consider going to bed.
2. Load shows if the day was hard or not. A hard day can come from housework or stress, not only from
   a training.

The decisions:

1. Battery: "Drain only". The battery is the reservoir minus the physical load. It has no body clock
   and no inertia.
2. Bars: 5 bars. "Low" is 1 bar or none.
3. Load: "Whole-day movement", as in the proposal of part 2.
4. Stress: the cause of a raised heart rate is not important. Each heart rate above the raised limit
   of the user counts as an effort on the body, also without movement. Thus step 2 of the proposal
   applies to each slot, not only to the slots of a training.

**Example values.** The days in the tables of this document are examples. They are not measured data
of a person. The equations of the methods give the results.

## Part 1: the battery

### The problem

Energy (method version 3) is the effectiveness E of SAFTE on a battery scale. E has the body clock
in it. The body clock gives a dip in the early afternoon and a rise in the evening. Thus the battery
goes up from approximately 14:00 to 19:00, also when the user does not rest.

Thus, at bedtime, the battery can be almost as high as in the afternoon. An example with invented
nights from 22:30 to 06:30 shows this effect:

| Example day | 14:00 | 19:00 | At bedtime (22:30) |
|---|---|---|---|
| Without physical load | 75% | 87% | 63% |
| Hard training in the morning (L = 1.5) | 25% | 37% | 13% |

With 5 bars of 20%, the battery shows 4 bars at bedtime on a usual day. One bar comes only after a
very hard day. Thus the current curve cannot give "one bar left: go to bed".

### Test: a body clock that follows the sleep of the user

SAFTE uses a body clock for sleep from 23:00 to 07:00. A user can have different sleep times. A shift of
the body clock to these times moves the curve, but the rise in the evening stays. Thus the shift does
not solve the problem. The rise is part of the model: alertness goes up in the evening.

### Proposal: a battery from the reservoir

SAFTE has two parts. The reservoir is the sleep pressure: time awake empties it, sleep fills it. The
body clock changes the alertness during the day. A battery is the reservoir, not the body clock.

1. Battery = (R% − D × L − 70) / 30 × 100, limited to 0 to 100. R% is the reservoir in percent.
   D × L is the physical load.
2. The body clock C and the waking up I are not in the battery.
3. The fill factor q (method version 3) and the physical load stay. A night with body signals below
   normal fills the battery more slowly. A hard effort empties it more quickly.
4. The battery goes down during each awake minute. It goes up only during sleep.

Without the body clock, the anchors of version 3 change their meaning. 100% is a full reservoir. 0%
is the reservoir after approximately 29 hours awake, without physical load. No study gives this use
of the anchors.

The same two example days:

| Example day | 14:00, now | 14:00, reservoir | At bedtime, now | At bedtime, reservoir |
|---|---|---|---|---|
| Without physical load | 75% | 73% | 63% | 44% |
| Hard training in the morning (L = 1.5) | 25% | 23% | 13% | 0% |

Without load, the battery goes down 3.5% each hour awake. A day of 15 hours uses approximately half
of a full battery.

### The bars

1. The battery has 5 bars. Each bar is 20%.
2. The words follow the bars:

   | Bars | Battery | Word |
   |---|---|---|
   | 4 or 5 | more than 60% | Plenty |
   | 2 or 3 | 21% to 60% | Fair |
   | 0 or 1 | 20% or less | Low (amber): consider going to bed |

3. The limits 20% and 60% are the rounded limits of version 3 (23% and 67%).

## Part 2: a Load for the whole day

### The problem

Load (method version 1) is the TRIMP of Banister. It counts only heart rate samples with a heart
rate reserve of 0.30 or more. For an example person with a resting heart rate of 60 bpm and a maximum
of 190 bpm, this is 99 bpm. Housework, walking and carrying seldom go above this heart rate. Thus a day
with much walking and many minutes with 3 MET or more, but without a training, has a low Load.

### Data of the band

| Data | Kind | Resolution |
|---|---|---|
| MET (energy use as a multiple of rest) | `ble_activity_samples` | each 30 s |
| Steps | `ble_activity_samples` | each minute |
| Heart rate | `ble_hr247`, `ble_training` | approximately each 5 minutes, each second in a training |
| Beat-to-beat intervals, with a flag for movement | `ble_ppi247` | most of the day |

### Sources

- **Physical activity level (PAL).** PAL is the energy use of 24 hours divided by the basal
  metabolic rate. FAO/WHO/UNU (2004) give these lifestyle classes: 1.40 to 1.69 sedentary or light,
  1.70 to 1.99 active or moderately active, 2.00 to 2.39 vigorous. A PAL of 2.40 or more is
  difficult to keep for a long period. PAL 1.70 is the limit for health.
- **Heart rate reserve and oxygen reserve.** Swain and Leutholtz (1997) found that the percent heart
  rate reserve is equal to the percent oxygen uptake reserve during cycling. A wrist band measures
  little movement during cycling. The heart rate then shows the effort better than the MET of the
  band.
- **Stress from the heart rate.** A heart rate above the level that the movement explains is
  "additional" or "non-metabolic" heart rate. Brouwer et al. (2018) found no evidence yet that the
  current methods separate it correctly. Verkuil et al. (2016) found periods of non-metabolic HRV
  reduction in daily life. Their link with stress was present only in some persons. Firstbeat
  (2014) describes a commercial method that classifies stress, recovery and physical activity from
  24-hour HRV.

### Proposal: Load from movement and training

1. For each 30-second slot of the date, use the MET of the band.
2. During a training, also calculate the MET from the heart rate:
   MET_hr = 1 + x × (VO2max / 3.5 − 1), with x = (HR − rest) / (max − rest). Use the larger of
   the two values.
3. A = the sum of (MET − 1) × the duration, in hours, for each slot with MET above 1. A is the
   activity above rest in MET-hours.
4. Load = 100 × A / 33.6, limited to 0 to 100. A = 33.6 is PAL 2.4 (1 + 33.6 / 24). Load 50 is PAL
   1.7, Load 71 is PAL 2.0.
5. The words come from the PAL classes:

   | Load | PAL | Word |
   |---|---|---|
   | less than 50 | less than 1.70 | Light day (Light so far) |
   | 50 to 70 | 1.70 to 1.99 | Active day (Active so far) |
   | 71 or more | 2.00 or more | Hard day |

6. The arc on the dial still shows the normal range of the user (28 days).
7. The physical load of the battery uses the same effort: x from the MET when the MET gives a higher
   x than the heart rate. A chore of 4 MET for one hour then takes approximately 4% of the battery.
8. The raised heart rate at rest (Energy) shows on the Load screen as stress. It does not count in
   the Load (see the sources). The decision was different: see decision 4 at the start.

| Example day | Activity above rest (A) | Load, proposal |
|---|---|---|
| 15 hours awake at MET 1.3 | 4.5 MET-h | 13 |
| The same, with 3 hours of housework at MET 3.5 | 11.1 MET-h | 33 |
| The same, with also 2 hours of training at MET 10 | 28.5 MET-h | 85 |

The proposal gives a higher Load than method version 1 on a day with much movement and no training.

### Limits

- The MET of the band is an estimate of the firmware of Polar. The method is not published.
- PAL classes describe a lifestyle over many days, not one day.
- The VO2max is an estimate of Polar.
- A day can be light by energy use and still have a low battery. The cause is then the night before,
  not the activity of the day. Load shows what the user did. The battery shows what remains.
- No source gives a method for stress from the data of a wrist band with a known accuracy. Thus
  stress does not count in the proposal. In the method, a raised heart rate counts, whatever its cause
  (see decision 4 at the start). The formula of Swain and Leutholtz is for exercise. For a heart rate rise
  from stress, it can give more effort than the body uses.

## Sources

- FAO/WHO/UNU (2004). Human energy requirements. Report of a Joint FAO/WHO/UNU Expert Consultation,
  Rome, 17 to 24 October 2001. FAO Food and Nutrition Technical Report Series 1, chapter 5.
  <https://www.fao.org/4/y5686e/y5686e07.htm>
- Swain DP, Leutholtz BC (1997). Heart rate reserve is equivalent to %VO2 reserve, not to %VO2max.
  Medicine and Science in Sports and Exercise 29(3): 410 to 414.
- Brouwer AM, van Dam E, van Erp JBF, Spangler DP, Brooks JR (2018). Improving real-life estimates
  of emotion based on heart rate: a perspective on taking metabolic heart rate into account.
  Frontiers in Human Neuroscience 12: 284. <https://doi.org/10.3389/fnhum.2018.00284>
- Verkuil B, Brosschot JF, Tollenaar MS, Lane RD, Thayer JF (2016). Prolonged non-metabolic heart
  rate variability reduction as a physiological marker of psychological stress in daily life.
  Annals of Behavioral Medicine 50(5): 704 to 714. <https://doi.org/10.1007/s12160-016-9795-7>
- Firstbeat Technologies (2014). Stress and recovery analysis method based on 24-hour heart rate
  variability. White paper.
- Hursh SR et al. (2004). Fatigue models for applied research in warfighting. Aviation, Space, and
  Environmental Medicine 75(3, Suppl.): A44 to A53. See [scores.md](scores.md), "Energy".
