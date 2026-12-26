---
name: health-analysis
description: Use when analysing the user's Polar data in this project (sleep, HRV, heart rate, activity, training load, recovery, trends, correlations, self-experiments, "why did I sleep badly", "what affects my HRV"). Covers data freshness, asking about and recording context, date semantics, and statistical rules for single-person (n-of-1) data.
---

# Health analysis in neverhealth

Answer in the language that the user writes. Lead with the finding, then how sure it is. The user drives
the questions. Do not propose routine tracking or logging. If `private/STATUS.md` exists, read its known
gaps in the data first.

## 1. Before analysing

1. `uv run neverhealth status`: if the last sync is older than a day, run `uv run neverhealth sync`
   (idempotent; it also rebuilds the database).
2. `uv run neverhealth review --list`: periods that deviate from the personal baseline and have no note
   yet. If there are any, mention them once, briefly ("Ik zie twee opvallende periodes: ... Weet je nog wat
   er was?"), then continue with the question asked. Do not insist; no answer is fine.

## 2. Recording context the user mentions

Whenever the user says what happened (ill, drinks, party, travel, stress, late night, hard training,
medication, ...), record it, then confirm in one line:

```bash
uv run neverhealth note 2026-10-03 "concert #laat"
uv run neverhealth note 2026-10-05..2026-10-07 "verkouden #ziek"
uv run neverhealth note 2026-10-10 "?"          # looked at it, cause unknown
```

- Quote the text: an unquoted `#tag` is a shell comment.
- **Date = the date the data belongs to. Night metrics belong to the wake-up date**: "zaterdagavond
  gedronken" affects the night Sat→Sun, so the note goes on Sunday's date (add Saturday too if the day
  itself matters). Resolve weekday names to exact dates relative to today; ask only if truly ambiguous.
- Tag vocabulary: `#ziek #alcohol #laat #stress #training #reizen #eten`. A new lowercase tag is fine
  when none fits; reuse existing tags (`uv run neverhealth note` lists recent notes).
- `data/notes.txt` is plain text the user may also edit by hand.
- The user can also explain a period in the phone app. Those notes come with `neverhealth sync` and are in `daily.note` too.
  Do not ask about a period that has one.

## 3. Data access

- Start from the `daily` view (one row per date, all metrics, plus `note` and `tags`). Table overview:
  docs/laptop.md, section "The database". Schemas: `SCHEMAS` in `src/neverhealth/build.py`.
- Always open DuckDB read-only: `duckdb.connect("data/neverhealth.duckdb", read_only=True)`;
  DuckDB 2.x: `con.execute(sql).df()` / `.fetchall()`.
- Helpers: `neverhealth.analysis` (`load_daily`, `with_baseline`, `lagged_spearman`,
  `sleep_regularity`, `hr_by_hour`) and `neverhealth.flags` (baselines, deviating episodes; the views
  `day_baselines` and `day_flags`).
- The own scores Sleep, Readiness and Load are in the table `scores` (one row for each date, with the
  parts, the z values and the normal range). Method: `docs/scores.md`. Polar's `sleep_score` and
  `cardio_load` in `daily` are different values. Name the source when you report a score. The
  metric `sleep` in `day_baselines` and `day_flags` is the own Sleep score.
- Data from the band comes through the phone app. Polar's cloud values (`sleep_score`, `cardio_load`,
  SleepWise) exist only for dates with AccessLink data (column `source`). Use the own scores for trends.
- Find gaps in the data before you read a trend. Do not read a gap as a change of the body:
  - A date without a sleep or recharge record: the band was off, was reset, or had a low battery.
  - A date with only AccessLink data has no Load. Load needs the MET of the band (method version 4),
    and the AccessLink data has no MET.
- All timestamps are local wall-clock time. `bedtime_h`/`midpoint_h` = hours after noon of the day
  before the wake-up date (23:30 = 11.5).
- Throwaway scripts go in the session scratchpad. Reusable analysis code goes in `src/neverhealth/` or
  `analysis/`. Figures and reports contain health data: write them only under `data/reports/`
  (gitignored), e.g. plotly `fig.write_html("data/reports/<name>.html")`, and give the path.

## 4. Statistical rules (n-of-1 data)

- Say how much data there is. Under ~6 weeks: describe, do not infer. Baselines need ≥14 days;
  lagged causal discovery (tigramite) or ML needs ≥3–6 months.
- Report effect sizes with uncertainty (bootstrap or Bayesian intervals) and n, not only p-values.
- Consecutive days are autocorrelated: naive p-values are too optimistic. Use block bootstrap, HAC
  standard errors (statsmodels `cov_type="HAC"`) or models with autoregressive terms.
- Many comparisons at once (correlation scans): correct for them (Holm/FDR) or call the result
  hypothesis-generating.
- Lags: something on day t shows up in the night metrics of t+1.
- Handle confounders explicitly: training load, sleep duration, weekday/weekend, and illness
  (`list_contains(tags, 'ziek')`: exclude those days from "normal" baselines when studying other
  effects). Name the confounders that are not measured.
- Polar values are estimates: sleep stages from wrist sensors are approximate; nightly HRV is RMSSD
  over roughly the first 4 hours of sleep. Do not over-interpret small differences.
- No diagnoses. If a pattern looks medically relevant (e.g. resting night HR elevated for weeks),
  say so neutrally and suggest checking with a doctor.

## 5. Libraries

Installed: duckdb, pandas, scipy, statsmodels, plotly, marimo, fitdecode. Add others only when a
question needs them, with `uv add --group analysis <pkg>`:

| Need | Library | Note |
|---|---|---|
| Partial correlations, corrected tests, bootstrap CIs | `pingouin` | |
| Change points in a series | `ruptures` | |
| Hypnogram statistics, stage transitions | `yasa` (`yasa.Hypnogram`) | Polar stages: 0 wake, 1 REM, 2 lighter NREM ≈ N1, 3 light NREM ≈ N2, 4 deep ≈ N3, 5 unknown → `UNS`. Expand `sleep_hypnogram` intervals to 30 s epochs. `yasa.hrv_stage` needs raw ECG: not usable. |
| Before/after a self-experiment | `CausalPy` (`InterruptedTimeSeries`) | |
| Regression with uncertainty | `bambi` (PyMC) | |
| Lagged causal discovery | `tigramite` (PCMCI) | ≥3 months of data |
| Rest-activity rhythm (IS, IV, RA, L5/M10, SRI), cosinor | implement yourself | pyActigraphy pins pandas 1.3: do not install |

Python is pinned to 3.13 (`.python-version`): ruptures, hrv-analysis and dowhy do not support 3.14.
