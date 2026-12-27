# Energy score: research

This document keeps the research and the reasons for Energy, method version 2. Later method versions
changed the score. The current method is in [scores.md](scores.md), "Energy".

The aim is a score that works like a daily energy battery. The score goes up during sleep and goes
down during the day. This document collects the published methods, compares them with the data of the
band, and proposes a method.

## Summary

- We found no published and validated method for an energy battery of this type. Garmin Body
  Battery uses the Firstbeat method, and Firstbeat does not publish the calculation.
- **Sleep and time awake:** SAFTE (Hursh et al. 2004) and the Three-Process Model of alertness
  (Åkerstedt et al. 2004) give all equations and parameters. They use only the times of sleep, and
  the band gives these times.
- **Physical activity:** a published relation exists between the heart rate reserve and the time
  until physical fatigue (Wu and Wang 2002). It gives a drain for each minute of activity. The
  conversion of this drain to points of the score is not published.
- **Stress:** stress changes the heart rate, the HRV and the next night. We found no published rate
  at which stress lowers alertness or energy. The theory of a limited mental energy failed a large
  replication (Hagger et al. 2016).
- Daytime HRV is weak with this band. On the test day, fewer than 1 in 10 waking minutes had still
  beats with a small error estimate.
- A validated model changes little during a normal day. After a normal night, SAFTE stays between
  87 and 96. A battery that falls from 100 to 20 by the evening has no support in these studies.

## The data of the band during the day

Finding from the raw data of a short test with one band:

| Data | During the day | During the night |
|---|---|---|
| Heart rate (`ble_hr247`) | One value each 5 minutes at rest. One value each second during activity. | One value each 5 minutes |
| Beat-to-beat intervals (`ble_ppi247`) | Blocks of approximately 1 minute, in most minutes of the hour | The same |
| Movement flag of each beat | Most of the waking beats have `MOVING_DETECTED` | Mostly `NO_MOVING_DETECTED` |
| Error estimate of each beat | Mostly less than 20 ms | The same |
| Activity class and MET | One value each 30 seconds | Class `SLEEP` |
| Sleep (`ble_sleep`) | Not applicable | Start, end, and a stage each 30 seconds |

A usable minute for HRV has 40 or more beats that are still, with skin contact and an error
estimate of 20 ms or less. On the test day, fewer than 1 in 10 waking minutes were usable. During the
night, fewer than half of the minutes were usable with a limit of 10 ms. This is one day only.

## Published methods

### Firstbeat stress and recovery analysis (2014)

The white paper gives the concept and some rules. The core of the method is not public.

- Physical activity: the estimated oxygen use is more than 30% of the maximum. From 20% to 30% is
  "daily physical activity".
- Recovery: the heart rate is low for the person, and the HRV is high and uniform.
- Stress: the heart rate is high for the person, the HRV is lower than the resting level of the
  person, and the breathing rate is low relative to the heart rate.
- A segment with more than 75% artifacts is "unrecognized".
- "Body resources" go up during recovery and go down during stress (figure 7 of the paper).
- Not public: the segmentation (a neural network) and the decision tree (a patent). The paper gives
  no constants for the change of the resources.
- Validation: correlations of r = 0.40 to 0.50 with cortisol after the wake-up, and r = −0.66 and
  −0.54 between work effort and daytime HRV. These are group studies.
- In the Firstbeat database, a typical day was 51% stress and 26% recovery. The method does not
  separate positive stress from negative stress.

### SAFTE (Hursh et al. 2004)

SAFTE models cognitive effectiveness as a reservoir. Time awake empties the reservoir. Sleep fills
it. All parameters are in the paper.

| Part | Equation | Default values |
|---|---|---|
| Wake | The reservoir R goes down by K each minute | Capacity Rc = 2880 units, K = 0.5 units/min (approximately 1% each hour) |
| Sleep | R goes up by SI each minute, SI = SP + f × (Rc − R) | f = 0.0026564 /min, maximum SI = 4.4 units/min |
| Sleep by time of day | SP = −a_s × c | a_s = 0.55 units |
| Fragmentation | No recovery in the first 5 minutes after each wake-up | 5 min |
| Circadian rhythm | c = cos(2π(T − p)/24) + β × cos(4π(T − p − p′)/24) | p = 18:00, p′ = 3 h, β = 0.5 |
| Sleep inertia | I = −I_max × e^(−i × t_a / SI), for 0 to 120 minutes after the wake-up | I_max = 5%, i = 0.04 |
| Output | E = 100 × R/Rc + c × (a1 + a2 × (Rc − R)/Rc) + I | a1 = 7%, a2 = 5% |

- Validation: R² = 0.89 for 72 hours without sleep, 0.98 for 54 hours without sleep, and 0.94 for 7
  days of short sleep. These are fits to the mean of groups.
- Limitations: the slope of the wake part differs between data sets (0.5% to 1.8% each hour). The
  model recovers too fast after a week of short sleep. A later version adds a slower recovery
  (equation 10 of the paper).

### Three-Process Model of alertness (Åkerstedt et al. 2004)

This model predicts subjective alertness on a scale from 1 to 21.

- S (homeostatic): S = (Sa − L) × e^(−0.0353 t) + L. Sa = 14 at the wake-up, L = 2.4, and t is the
  time awake in hours.
- S′ (sleep): S′ = U − (U − Sr) × e^(−0.381 t), with U = 14.3 and t in hours asleep.
- C (circadian): C = M × cos((t − p) × π/12), with M = 2.5 and p the acrophase in hours.
- W (sleep inertia): exponential, with WInit = 5.7 and WDecay = 0.65692.
- Validation: EEG alpha power and subjective alertness, with r² > 0.70.
- The text of the paper that we read does not give the default acrophase.

### Heart rate reserve and oxygen use

- The percentage of the heart rate reserve is approximately equal to the percentage of the oxygen
  reserve (Swain and Leutholtz 1997, cycling, healthy young adults).
- During long exercise at a constant load, the two are not equal (Wynne et al. 2023).
- Thus the Firstbeat limit of 30% of the oxygen use can be approximated as 30% of the heart rate
  reserve. The method of Load uses the heart rate reserve already (docs/scores.md).

### HRV and stress

- A review of 37 studies found that stress lowers the parasympathetic activity. The most frequent
  finding was a lower high-frequency power (Kim et al. 2018).
- At rest, RMSSD over 60 seconds agrees with RMSSD over 5 minutes (ICC 0.98 in athletes, Esco and
  Flatt 2014).
- Wrist PPG gives good intervals at rest. Movement makes them less accurate. The accelerometer of
  the wrist does not find all movement artifacts.

### Physical activity and fatigue (second search)

**Maximum acceptable work time (Wu and Wang 2002).** Twelve young adults cycled at 20% to 50% of
their maximum work rate, with 10 minutes of rest each hour. The end of the work time was the first
sign of fatigue: a heart rate 10 beats/min above the steady heart rate of the first hours.

| Model | Equation (MAWT in hours, x as a fraction) | R² | Standard error |
|---|---|---|---|
| Heart rate reserve | MAWT = 26.12 × e^(−4.81 × x) | 0.87 | 1.07 h |
| Oxygen use | MAWT = 95.33 × e^(−7.28 × x) | 0.83 | 1.09 h |

- x = (HR − HRrest) / (HRmax − HRrest). In the study, HRrest was 74 to 79 beats/min, measured at
  rest. A resting heart rate from the night is lower and makes x larger.
- The measured range was x = 0.24 to 0.66. At 60% and 70% of the maximum work rate, the heart rate
  had no steady state, and the paper gives no MAWT.
- Values: x = 0.25 gives 7.9 h, x = 0.40 gives 3.8 h, x = 0.50 gives 2.4 h.
- Occupational studies add the time at each intensity, divided by its MAWT. A total of 1.0 is one
  full acceptable workload.

**EPOC (Firstbeat EPOC white paper).** The oxygen debt after exercise does not grow below 30% to 40%
of VO2max. Above 50% of VO2max it grows all the time, and faster at a higher intensity. The paper
gives the form EPOC(t) = f(EPOC(t − 1), intensity(t), Δt), but not the function.

**The feeling of energy after exercise (Loy et al. 2013).** A meta-analysis of 16 studies (678
participants) found that one bout of exercise increases the feeling of energy (Δ = 0.47). The
feeling of fatigue did not change on average (Δ = 0.03). Thus a physical drain is a load on the
body, not a prediction of how the user feels just after a training.

**Training over days (Banister).** The impulse-response model gives a fatigue term that decreases
over days. The time constants differ much between studies and persons. This effect belongs to the
next days, and Readiness shows it.

### Stress and energy (second search)

- **No limited mental energy.** A replication in 23 laboratories (N = 2,141) found no effect of a
  first task of self-control on a second task: d = 0.04, 95% CI −0.07 to 0.15 (Hagger et al.
  2016). A "mental battery" that each effort empties has no support.
- **Stress changes the night.** A speech task just before sleep lowered the parasympathetic activity
  during NREM and REM sleep (Hall et al. 2004, 59 participants). Sleep and Readiness show this
  effect the next morning, and the sleep part of SAFTE uses the night.
- **Additional heart rate.** The part of the heart rate that the movement does not explain is a
  published marker of mental activation in daily life (Myrtek, van de Ven et al. 2024). The physical
  workload explains most of the heart rate (within-person r = 0.70 to 0.81). The band gives the
  heart rate each 5 minutes at rest and an activity class each 30 seconds. Thus this marker is
  possible with the band. No study gives its effect on energy.

## Simulation of SAFTE

We ran the default SAFTE model for 8 days with three sleep times, and read the effectiveness on the
last day:

| Sleep | 06:00 | 08:00 | 12:00 | 15:00 | 18:00 | 21:00 | 23:00 |
|---|---|---|---|---|---|---|---|
| 23:00 to 07:00 | 92 | 96 | 95 | 93 | 96 | 95 | 87 |
| 22:00 to 06:00 | 87 | 94 | 93 | 91 | 94 | 93 | 88 |
| 01:00 to 06:00 | 79 | 86 | 85 | 84 | 87 | 86 | 78 |

The paper gives a minimum of 86% for a normal sleep schedule. Our simulation agrees. Short sleep
lowers the whole day by approximately 8 to 10 points.

## Proposal (after the second search)

Energy = SAFTE effectiveness − D × L, limited to 0 to 100.

1. **SAFTE.** Calculate it with the default parameters from the sleep of the band. Use the wake
   phases of the night for the fragmentation rule.
2. **L, the physical load since the wake-up.** Add Δt / MAWT(x) for each period with x ≥ 0.24 (Wu
   and Wang 2002, model with the heart rate reserve). Above x = 0.66, the model is outside its
   measured range. Use the same heart rate data as Load. L starts at 0 at each wake-up, because the
   night shows the recovery.
3. **D, the points for one full acceptable workload.** This is the only constant without a source.
   A first value: D = 10, the effect of 5-hour nights in SAFTE. Mark D as provisional. After
   approximately 6 weeks, test it with the data of the user (see "Decisions and open items").
4. **Stress.** Do not subtract it. Show the minutes of additional heart rate as a separate fact. If
   the data of the user later shows that these minutes predict a lower HRV in the next night, add
   them with the same method as step 3.

The screen shows the inputs: sleep, time awake, time of day, sleep debt, and the physical load L.

What the score does not do:

- It does not measure the energy of the body directly. It estimates alertness and physical load from
  sleep, time awake and heart rate.
- It does not predict the feeling just after a training. A training can increase the feeling of
  energy and still add physical load.
- It does not ask the user for input.

## Decisions and open items

Decisions:

- The name is "Energy".
- The scale is the published percentage, not a stretched scale.
- The method is SAFTE with the physical load (the proposal above). It runs on the phone and on the
  laptop.
- x uses a daytime resting heart rate of the user: the median heart rate while awake and SEDENTARY,
  over 28 days. Wu and Wang also measured the resting heart rate during the day. Load keeps the value
  of Polar.
- Stress is information only: the minutes with a raised heart rate at rest. It has no effect on
  Energy.

Decision (method version 7): a wake period of 60 seconds or less does not
start the delay of 5 minutes again. SAFTE intends the delay for brief arousals, but the band records
many more wake periods than polysomnography. A newer Polar prototype did better: it found no
significant difference in the total time awake, and it found 65% of the wake epochs (PMC11014025).
The reasons, the limits and the tests that can show
that the rule is wrong are in [scores.md](scores.md), "Short wake periods".

Open item: **the value of D.** D = 10 is provisional. After approximately 6 weeks of data, do this
test: does a higher L predict a lower HRV in the next night? The test uses only data of the band,
with the n-of-1 rules of `.claude/skills/health-analysis/SKILL.md`.
`uv run neverhealth test-constants` does this test ([scores.md](scores.md), "Test the provisional constants"). It shows if the
effect exists, not which value of D is correct.

Example (invented values): a daytime resting heart rate of 70, a maximum of 190 and a training of 45
minutes at 142 bpm. Then x = 0.60 and MAWT = 1.46 h. Thus L = 0.51, approximately 5 points. Wu and
Wang measured x from 0.24 to 0.66. Values above 0.66 are outside the data of the study.

## Sources

- Hursh SR, Balkin TJ, Van Dongen HPA. Sleep and performance prediction modeling. Chapter 72 in
  Principles and Practice of Sleep Medicine. The SAFTE chapter: the source of the delay after a
  brief arousal.
  [PDF](https://saftefast.com/_files/ugd/c8faa9_aad2705e47be417c8ff18d5b8254d410.pdf)
- Hermans LWA, et al. Sleep-Wake Survival Dynamics in People with Insomnia. Nat Sci Sleep.
  [PMC7966352](https://pmc.ncbi.nlm.nih.gov/articles/PMC7966352/)
- Paquet J, Kawinska A, Carrier J. Wake Detection Capacity of Actigraphy During Sleep. Sleep 2007.
  [PMC2266273](https://pmc.ncbi.nlm.nih.gov/articles/PMC2266273/)
- Chinoy ED, et al. Performance of Four Commercial Wearable Sleep-Tracking Devices Tested Under
  Unrestricted Conditions at Home in Healthy Young Adults. Nat Sci Sleep 2022.
  [PMC8957400](https://pmc.ncbi.nlm.nih.gov/articles/PMC8957400/)
- Parent AA, et al. Performance Evaluation of a New Sport Watch in Sleep Tracking: A Comparison
  against Overnight Polysomnography in Young Adults. Sensors 2024.
  [PMC11014025](https://pmc.ncbi.nlm.nih.gov/articles/PMC11014025/)

- Hursh SR, Redmond DP, Johnson ML, et al. Fatigue models for applied research in warfighting.
  Aviat Space Environ Med 2004, 75(3 Suppl):A44–A53. PMID 15018265.
- Åkerstedt T, Folkard S, Portin C. Predictions from the three-process model of alertness. Aviat
  Space Environ Med 2004, 75(3 Suppl):A75–A83.
  [PDF](https://cdn.craft.cloud/ca2895c5-8327-4824-8f06-e3438db1d6b7/assets/1.-Three-Process-Model-of-Alertness-Akerstedt-Folkard-Portin-2004.pdf)
- Firstbeat Technologies. Stress and recovery analysis method based on 24-hour heart rate
  variability. White paper, 2014.
  [PDF](https://www.firstbeat.com/wp-content/uploads/2015/10/Stress-and-recovery_white-paper_20145.pdf)
- Borbély AA, Daan S, Wirz-Justice A, Deboer T. The two-process model of sleep regulation: a
  reappraisal. J Sleep Res 2016. [PubMed](https://pubmed.ncbi.nlm.nih.gov/26762182/)
- Swain DP, Leutholtz BC. Heart rate reserve is equivalent to %VO2 reserve, not to %VO2max. Med Sci
  Sports Exerc 1997. Discussed in [JSSM 2006](https://www.jssm.org/jssm-05-662.xml-Fulltext).
- Wynne JL, Swain DP, et al. Heart rate reserve and VO2 reserve are not interchangeable during
  prolonged exercise. 2023. See also [PeerJ 2022](https://peerj.com/articles/13190.pdf).
- Kim HG, Cheon EJ, Bai DS, Lee YH, Koo BH. Stress and heart rate variability: a meta-analysis and
  review of the literature. Psychiatry Investig 2018, 15(3):235–245.
  [PubMed](https://pubmed.ncbi.nlm.nih.gov/29486547/)
- Esco MR, Flatt AA. Ultra-short-term heart rate variability indexes at rest and post-exercise in
  athletes. J Sports Sci Med 2014, 13(3):535–541. [PDF](https://jssm.org/13-3-535.p_d_f)
- Validation of consumer PPG devices for pulse rate variability in daily life. JMIR Biomed Eng
  2020. [Article](https://biomedeng.jmir.org/2020/1/e17355/)
- Wu HC, Wang MJJ. Relationship between maximum acceptable work time and physical workload.
  Ergonomics 2002, 45(4):280–289. [Author copy](https://ir.lib.cyut.edu.tw/bitstream/310901800/9483/2/A3.pdf)
- Firstbeat Technologies. EPOC based training effect assessment. White paper.
  [PDF](https://www.firstbeat.com/wp-content/uploads/2015/10/white_paper_epoc.pdf)
- Loy BD, O'Connor PJ, Dishman RK. The effect of a single bout of exercise on energy and fatigue
  states: a systematic review and meta-analysis. Fatigue 2013, 1(4):223–242.
  [Article](https://informahealthcare.com/doi/abs/10.1080/21641846.2013.843266)
- Hagger MS, Chatzisarantis NLD, et al. A multilab preregistered replication of the ego-depletion
  effect. Perspect Psychol Sci 2016, 11:546–573.
  [Record](https://research-portal.uu.nl/en/publications/a-multilab-preregistered-replication-of-the-ego-depletion-effect/)
- Hall M, Vasko R, Buysse D, et al. Acute stress affects heart rate variability during sleep.
  Psychosom Med 2004, 66(1):56–62.
- van de Ven P, et al. Accelerometer-based heart rate adjustment for ambulatory stress research.
  Psychophysiology 2024. [PMC](https://www.ncbi.nlm.nih.gov/pmc/articles/PMC11775876/)
