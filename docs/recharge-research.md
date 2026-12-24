# Research: early Readiness and an Energy that charges from the body

This document holds the research for method version 3. The methods are in [scores.md](scores.md). Later
method versions changed some rules.

The two changes of method version 3:

- Readiness gives an early score from 3 earlier nights, not only from 14 nights (Part 1).
- Energy charges from the body signals of the night, not only from the sleep time (Part 2). It uses the
  fill factor q and a battery scale.

## The problem

After a night with body signals far from the normal of the user, a score must show the difference. With
the methods before version 3, a user with only some nights of data saw a good Sleep, no Readiness and a
high Energy.

**Example values.** The nights in this document are invented examples. They are not measured data of a
person. The equations of the methods give the results.

| Example night | Asleep | HRV | Night RHR | The day before |
|---|---|---|---|---|
| A | 7:40 | 50 ms | 57 bpm | Usual |
| B | 7:30 | 62 ms | 50 bpm | Usual |
| C | 7:20 | 26 ms | 76 bpm | Hard training |

The body signals of night C are far from the two nights before. Three scores do not show it:

- Readiness needs 14 nights. Thus it has no value.
- Sleep uses only the time asleep, the time awake, the stages and the timing.
- Energy fills the SAFTE reservoir from the sleep time only. After 8 hours of sleep, it is 94 at 16:30:
  reservoir 89.4, body clock +4.3. The physical load starts at 0 at each wake-up.

## Part 1: early Readiness

### Sources

- **Plews et al. 2014.** Triathletes during training and overreaching. An average of 3 to 4 random
  days in a week gave the same result as an average of 7 days. Conclusion: "use a minimum of 3
  (randomly selected) valid data points per week".
- **Bellenger et al. 2022.** WHOOP 3.0, nocturnal HRV of Olympic water polo players, 16 weeks. The
  mean day-to-day variation (7-day CV) was 5.4% for lnRMSSD (weekly range 4.2 to 7.2%) and 7.6% for
  the heart rate (weekly range 5.0 to 9.5%). Other studies give 3 to 13% for lnRMSSD and
  approximately 10 to 11% for the heart rate.

For an example HRV of 50 ms, 5.4% of lnRMSSD is approximately 0.21 in ln units: approximately 24% of
RMSSD. 7.6% of an example night RHR of 57 is 4.3 bpm. The present floors of the spread are much
lower: 0.05 for HRV and 1.5 bpm for RHR. With few nights, the own spread is not reliable, thus a low
floor gives z values that are too large.

### Proposal

Until there are 14 nights with HRV:

1. Calculate an early Readiness when there are 3 or more earlier nights with HRV in the 28 days
   (Plews et al. 2014).
2. Use only HRV and RHR. The sources give no day-to-day variation for the skin temperature and the
   breathing rate.
3. The normal value is the median of the earlier nights.
4. The spread is the larger of the own spread (1.4826 × MAD) and the spread from the source:
   - HRV: 0.054 × the normal value of lnRMSSD.
   - RHR: 0.076 × the normal value of RHR.
5. Calculate z, the points and R as in [scores.md](scores.md), "Readiness". Divide by the weights
   that you used (0.75).
6. The dial shows the score with the word "Early".

From 14 nights, the method of [scores.md](scores.md) applies without a change.

### Simulation with the example nights

| Case | Normal HRV | Normal RHR | z HRV | z RHR | Readiness |
|---|---|---|---|---|---|
| Night C against nights A and B | 56 ms | 53.5 bpm | −3.0 | +3.0 | 0 |
| A next night of HRV 54, RHR 56, against nights A, B and C | 50 ms | 57 bpm | +0.2 | −0.1 | 54 |

With step 1 (3 earlier nights), the first early score is on the night after night C. Night C has only
2 earlier nights.

### Limits

- The sources measured athletes, with a different device. The variation of the user can be larger.
- With 3 to 13 nights, one unusual night changes the median. The median is less sensitive to it than
  the mean.
- At 14 nights the spread can change in one step, from the source value to the own value.

## Part 2: Energy that charges from the body

### Sources

- **SAFTE (Hursh et al., chapter "Sleep and Performance Prediction Modeling").** The diagram of the
  model shows sleep "quality" (fragmentation) as an input to the reservoir fill. neverhealth uses only
  the fragmentation rule: no recovery in the first 5 minutes of each part of sleep. Since method
  version 7, a wake period of 60 seconds or less does not start a new part (see
  [scores.md](scores.md), "Short wake periods").
- **SAFTE-FAST, "Sleep Quality in the Context of Operational Fatigue Modeling" (Devine, Hursh).** The
  developers put sleep quality on the rate of repletion of the reservoir. They also write that there
  are no "concrete numbers" for this effect yet.
- **Firstbeat, "Recovery analysis for athletic training based on heart rate variability" (2015).**
  The recovery index uses the heart rate, HRV and the breathing rate in a window of 4 hours from 30
  minutes after the start of sleep. It compares the night with the history of the person. After a hard
  training or a race, the night heart rate goes up, HRV goes down and the index goes down.
- **Pietilä et al. 2018.** 4,098 employees, nights with and without alcohol of the same person. Alcohol
  increased the sympathetic activity and decreased the recovery in the first 3 hours of sleep. The
  effect increased with the dose and was also present with a low dose.

The band measures HRV over approximately the first 4 hours of sleep. Readiness compares HRV and RHR
with the history of the user. Thus Readiness is near to the recovery index of Firstbeat.

### Proposal: a fill factor from Readiness

During the sleep of a night, multiply the sleep intensity SI of SAFTE by a factor q:

q = 1 + k × min(0, R), limited to 0 to 1.

- R is the Readiness value of the night (the early R before 14 nights).
- A night at or above the normal (R ≥ 0) does not change SAFTE.
- k has no source. It is provisional, as D. With k = 1/6, a night with R = −3 fills the reservoir at
  half speed.

### Simulation with the example nights

Two example nights from 22:30 to 06:30, without physical load. The fill of the second night is
multiplied by q. The table shows the day after it:

| q | Reservoir at the wake-up | Energy at 16:30 |
|---|---|---|
| 1.0 (now) | 100 | 94 |
| 0.67 | 96 | 90 |
| 0.5 | 94 | 88 |
| 0.0 (no fill) | 83 | 78 |

Also a night without any fill gives 78 at 16:30. The fill factor cannot make Energy show a drained
user after a night of sufficient sleep.

### The scale

SAFTE-FAST gives these values for the effectiveness (white paper "Combined Capacity Metric", 2024):

| Effectiveness | Hours awake | Blood alcohol equivalent |
|---|---|---|
| 90 | 16:00 | |
| 80 | 18:00 | |
| 77 | 18:30 | 0.05 |
| 70 | 21:00 | 0.08 |
| 60 | 40:50 | |

A rested person goes from approximately 95 in the morning to approximately 80 in the evening. Thus a
day uses only 15 points of the scale. A user reads 85 as "85% full". On this scale, 85 is nearer to
"16 hours awake".

SAFTE-FAST has a second published value for one number: the Combined Capacity. It is the mean of the
effectiveness, the sleep reservoir and 100 − the workload. SAFTE-FAST scales the workload to 0 to
100.

### Options for the scale

1. **Keep the published scale** (method version 2). The values have a published meaning. A bad
   night changes Energy by 5 to 15 points.
2. **A battery scale with published anchors.** Battery = (effectiveness − 70) / 30 × 100, limited to 0
   to 100. 100% is a fully rested person. 0% is the effectiveness after 21 hours awake (blood alcohol
   0.08). A rested day goes from approximately 83% to approximately 33%. In the example at 16:30: 79%
   now, 60% with q = 0.5. The anchors have a source. The use of them as "empty" and "full" does not
   have a source.
3. **Combined Capacity of SAFTE-FAST.** The mean of three values. It adds the workload, but the
   workload does not continue to the next day. On the day after a hard training it changes little.

## Sources

- Plews DJ, Laursen PB, Le Meur Y, et al. Monitoring training with heart rate-variability: how much
  compliance is needed for valid assessment? Int J Sports Physiol Perform 2014.
  doi:10.1123/ijspp.2013-0455
- Bellenger CR, Miller DJ, Halson SL, et al. Evaluating the typical day-to-day variability of
  WHOOP-derived heart rate variability in Olympic water polo athletes. Sensors 2022.
  [PMC9505647](https://pmc.ncbi.nlm.nih.gov/articles/PMC9505647/)
- Hursh SR, Balkin TJ, Van Dongen HPA. Sleep and performance prediction modeling. Chapter 72 in
  Principles and Practice of Sleep Medicine.
  [PDF](https://saftefast.com/_files/ugd/c8faa9_aad2705e47be417c8ff18d5b8254d410.pdf)
- Devine J, Hursh SR. Sleep quality in the context of operational fatigue modeling. SAFTE-FAST
  presentation. [PDF](https://www.saftefast.com/_files/ugd/c8faa9_9f231dd65caf45ebb0a94b8cbd1db64e.pdf)
- SAFTE-FAST. Combined Capacity Metric, white paper, December 2024.
  [PDF](https://saftefast.com/_files/ugd/c8faa9_23ad5de26c9c41a2a3e4687f92f8749e.pdf)
- Firstbeat Technologies. Recovery analysis for athletic training based on heart rate variability,
  2015. [PDF](https://www.firstbeat.com/wp-content/uploads/2015/10/Recovery-white-paper_15.6.20153.pdf)
- Pietilä J, Helander E, Korhonen I, et al. Acute effect of alcohol intake on cardiovascular autonomic
  regulation during the first hours of sleep in a large real-world sample of Finnish employees. JMIR
  Ment Health 2018. doi:10.2196/mental.9519
