import marimo

__generated_with = "0.26.1"
app = marimo.App(width="medium", app_title="neverhealth: verkennen")


@app.cell
def _():
    import marimo as mo
    import pandas as pd
    import plotly.express as px
    import plotly.graph_objects as go

    from neverhealth import analysis

    return analysis, go, mo, pd, px


@app.cell
def _(analysis, mo):
    con = analysis.connect()
    daily = analysis.load_daily(con)
    mo.stop(daily.empty, mo.md("**Nog geen data.** Draai `uv run neverhealth sync` (of `neverhealth demo`)."))
    base = analysis.with_baseline(daily)
    built_at = con.execute("SELECT built_at FROM _meta").fetchone()[0]
    mo.md(
        f"""
        # neverhealth
        **{daily.index.min():%d %b %Y} – {daily.index.max():%d %b %Y}** · {len(daily)} dagen ·
        database gebouwd {built_at:%d-%m %H:%M}
        """
    )
    return base, con, daily


@app.cell
def _(daily, mo, pd):
    _cols = {
        "stappen": "steps", "slaap": "sleep_s", "nightly recharge": "night_hrv_rmssd_ms",
        "hartslag overdag": "day_hr_mean", "cardio load": "cardio_load", "huidtemperatuur": "skin_temp_deviation_c",
    }
    _coverage = pd.DataFrame(
        {label: [int(daily[col].notna().sum())] for label, col in _cols.items() if col in daily}, index=["dagen met data"]
    )
    mo.vstack([mo.md("## Dekking"), mo.ui.table(_coverage, selection=None)])
    return


@app.cell
def _(analysis, mo):
    metric = mo.ui.dropdown(
        options={m: m for m in analysis.BASELINE_METRICS}, value="night_hrv_rmssd_ms", label="Metriek"
    )
    mo.vstack([mo.md("## Trend t.o.v. persoonlijke baseline (vorige 28 dagen, ±1 SD)"), metric])
    return (metric,)


@app.cell
def _(base, go, metric):
    _m = metric.value
    _fig = go.Figure()
    _fig.add_trace(go.Scatter(x=base.index, y=base[f"{_m}_base"] + base[f"{_m}_sd"], line_width=0, showlegend=False, hoverinfo="skip"))
    _fig.add_trace(go.Scatter(
        x=base.index, y=base[f"{_m}_base"] - base[f"{_m}_sd"], fill="tonexty", line_width=0,
        fillcolor="rgba(99,110,250,0.15)", name="baseline ±1 SD",
    ))
    _fig.add_trace(go.Scatter(x=base.index, y=base[f"{_m}_base"], line=dict(dash="dot"), name="baseline"))
    _fig.add_trace(go.Scatter(x=base.index, y=base[_m], mode="lines+markers", name=_m))
    _fig.update_layout(height=380, margin=dict(t=20, b=20), hovermode="x unified")
    _fig
    return


@app.cell
def _(analysis, base, mo, pd):
    _recent = base.tail(14)
    _z = pd.DataFrame({m: _recent[f"{m}_z"].round(1) for m in analysis.BASELINE_METRICS if f"{m}_z" in _recent})
    _z.index = _z.index.strftime("%a %d-%m")
    mo.vstack([
        mo.md("## Laatste 14 dagen in z-scores\nAfwijking van je eigen baseline; |z| > 1.5 is opvallend."),
        mo.ui.table(_z.reset_index(names="dag"), selection=None, page_size=14),
    ])
    return


@app.cell
def _(daily, mo, px):
    _cols = [
        "steps", "active_calories", "exercise_training_load", "cardio_load", "sleep_h", "sleep_score",
        "sleep_efficiency", "bedtime_h", "night_hrv_rmssd_ms", "night_hr_avg", "night_breathing_rate",
        "ans_charge", "day_hr_mean", "skin_temp_deviation_c",
    ]
    _cols = [c for c in _cols if c in daily and daily[c].notna().sum() >= 8]
    _corr = daily[_cols].corr(method="spearman")
    _fig = px.imshow(_corr, zmin=-1, zmax=1, color_continuous_scale="RdBu", text_auto=".2f", aspect="auto")
    _fig.update_layout(height=560, margin=dict(t=20))
    mo.vstack([mo.md("## Samenhang (Spearman, zelfde dag)"), _fig])
    return


@app.cell
def _(mo):
    _drivers = ["exercise_training_load", "cardio_load", "steps", "bedtime_h", "active_calories", "sleep_h"]
    _outcomes = ["night_hrv_rmssd_ms", "night_hr_avg", "sleep_score", "ans_charge", "sleep_h"]
    driver = mo.ui.dropdown(options=_drivers, value="exercise_training_load", label="Oorzaak (dag t)")
    outcome = mo.ui.dropdown(options=_outcomes, value="night_hrv_rmssd_ms", label="Effect (dag t+lag)")
    mo.vstack([
        mo.md(
            "## Vertraagde effecten\n"
            "Hoe hangt iets van vandaag samen met je herstel van de volgende nachten? "
            "Let op: `night_*` en `sleep_*` van datum *t* gaan over de nacht die eindigt op *t*, dus lag 1 = de nacht erna."
        ),
        mo.hstack([driver, outcome], justify="start"),
    ])
    return driver, outcome


@app.cell
def _(analysis, daily, driver, mo, outcome, px):
    _res = analysis.lagged_spearman(daily, driver.value, outcome.value, lags=range(0, 4))
    _fig = px.bar(_res.reset_index(), x="lag", y="rho", hover_data=["p", "n"], range_y=[-1, 1])
    _fig.update_layout(height=300, margin=dict(t=20))
    mo.hstack([_fig, mo.ui.table(_res.round(3).reset_index(), selection=None)], widths=[2, 1])
    return


@app.cell
def _(analysis, daily, mo, px):
    _reg = analysis.sleep_regularity(daily)
    _s = daily.dropna(subset=["bedtime_h"]).reset_index()
    _s["bedtijd"] = (_s["bedtime_h"] + 12) % 24
    _s["opstaan"] = _s["waketime_h"]
    _fig = px.scatter(_s, x="date", y=["bedtijd", "opstaan"], symbol="weekend")
    _fig.update_layout(height=340, yaxis_title="uur", margin=dict(t=20))
    mo.vstack([
        mo.md(
            f"""
            ## Slaapritme
            SD bedtijd **{_reg['bedtime_sd_h'] * 60:.0f} min** · SD slaapmidden **{_reg['midpoint_sd_h'] * 60:.0f} min** ·
            social jetlag (weekend − doordeweeks) **{_reg['social_jetlag_h'] * 60:+.0f} min**
            """
        ),
        _fig,
    ])
    return


@app.cell
def _(analysis, con, mo, px):
    _hm = analysis.hr_by_hour(con, days=60)
    mo.stop(_hm.empty)
    _fig = px.imshow(_hm, aspect="auto", color_continuous_scale="Viridis", labels=dict(x="datum", y="uur", color="bpm"))
    _fig.update_layout(height=420, margin=dict(t=20))
    mo.vstack([mo.md("## Hartslag over de dag (continu, gemiddeld per uur)"), _fig])
    return


@app.cell
def _(analysis, con, mo, px):
    _stages = analysis.query(
        con,
        """
        SELECT date, stage_name, sum(duration_s) / 3600 AS uren
        FROM sleep_hypnogram WHERE stage_name <> 'unknown'
        GROUP BY ALL ORDER BY date
        """,
    )
    mo.stop(_stages.empty)
    _order = ["deep_nrem", "light_nrem", "lighter_nrem", "rem", "wake"]
    _fig = px.bar(_stages, x="date", y="uren", color="stage_name", category_orders={"stage_name": _order})
    _fig.update_layout(height=360, margin=dict(t=20))
    mo.vstack([mo.md("## Slaapfases per nacht (uit hypnogram)"), _fig])
    return


if __name__ == "__main__":
    app.run()
