"""Command line: neverhealth auth | keygen | phone-setup | phone-pair | sync | build | scores | status | review | note | body | demo"""

from __future__ import annotations

import argparse
import fcntl
import json
import os
import sys
import time
from contextlib import contextmanager
from datetime import date, datetime, timezone
from pathlib import Path
from typing import Any, Iterator

from .config import PROJECT_ROOT, Settings, load_settings
from .store import RawStore


# How long `note` and `review` wait for a sync or build that runs (the timer runs one every 4 hours).
LOCK_WAIT_S = 120


@contextmanager
def _lock(data_dir: Path, wait_s: float = 0, required: bool = True) -> Iterator[bool]:
    """Hold the lock of the data directory. Wait at most [wait_s] seconds when a sync or build holds it. When it stays
    busy: stop with a message ([required]), or run the block without the lock and give False."""
    data_dir.mkdir(parents=True, exist_ok=True)
    with open(data_dir / ".lock", "w") as fh:
        locked = False
        deadline = time.monotonic() + wait_s
        while not locked:
            try:
                fcntl.flock(fh, fcntl.LOCK_EX | fcntl.LOCK_NB)
                locked = True
            except BlockingIOError:
                if time.monotonic() >= deadline:
                    break
                time.sleep(1)
        if not locked and required:
            raise SystemExit("Er draait al een sync/build op deze data-map.")
        yield locked


def _build(settings: Settings, *, quiet: bool = False) -> None:
    from .build import build_database

    counts = build_database(RawStore(settings.raw_dir), settings.db_path, settings.notes_path)
    if quiet:
        return
    nonempty = {k: v for k, v in counts.items() if v}
    print(f"Database gebouwd: {settings.db_path}")
    for name, n in sorted(nonempty.items()):
        print(f"  {name:<30} {n:>9,} rijen")
    if not nonempty:
        print("  (nog geen data)")


def _open_episodes(settings: Settings, recent_days: int) -> list | None:
    """Unannotated deviating periods, or None when there is no (current) database."""
    import duckdb

    from . import flags, notes

    if not settings.db_path.exists():
        return None
    try:
        con = duckdb.connect(str(settings.db_path), read_only=True)
        try:
            found = flags.load_flags(con)
        finally:
            con.close()
    except duckdb.Error:
        return None  # built by an older version: the next build adds day_flags
    eps = flags.episodes(found, notes.load_all(settings.notes_path, RawStore(settings.raw_dir)))
    return flags.open_episodes(eps, recent_days=recent_days)


def _hint_open(settings: Settings) -> None:
    eps = _open_episodes(settings, recent_days=21)
    if eps:
        print(f"\n{len(eps)} opvallende periode(s) zonder notitie → uv run neverhealth review")


def cmd_auth(settings: Settings, args: argparse.Namespace) -> None:
    from .auth import run_auth_flow

    run_auth_flow(settings, open_browser=not args.no_browser)
    print("Klaar. Draai nu: uv run neverhealth sync --polar (Polar geeft alleen data van na deze koppeling)")


def _remote(settings: Settings):
    from .remote import DirRemote, S3Remote

    if settings.remote_dir:
        return DirRemote(settings.remote_dir)
    missing = [n for n, v in [("NEVERHEALTH_S3_ACCESS_KEY_ID", settings.s3_access_key_id),
                              ("NEVERHEALTH_S3_SECRET_ACCESS_KEY", settings.s3_secret_access_key)] if not v]
    if missing:
        raise SystemExit(f"Opslag half ingesteld: {', '.join(missing)} ontbreekt in .env")
    return S3Remote(settings.s3_endpoint, settings.s3_bucket, settings.s3_access_key_id, settings.s3_secret_access_key)


def _sync_polar(settings: Settings, args: argparse.Namespace) -> list[str]:
    """AccessLink part of `sync`. Returns error names."""
    from .auth import load_token, register_user, save_token
    from .client import AccessLink, AuthError
    from .sync import sync_all

    token = load_token(settings.token_path)
    if not token.registered:
        # `auth` saves the token before registering; finish an interrupted registration.
        register_user(token, token.member_id or f"neverhealth-{token.user_id}")
        token.registered = True
        save_token(settings.token_path, token)
    print(f"Sync van Polar AccessLink (laatste {args.days} dagen) naar {settings.raw_dir}")
    with AccessLink(token.access_token, token.user_id) as client:
        try:
            report = sync_all(client, RawStore(settings.raw_dir), days=args.days, only=args.only)
        except AuthError as exc:
            raise SystemExit(f"{exc}\nDe toegang is ingetrokken of verlopen: draai opnieuw `uv run neverhealth auth`.")
    _log(settings, report.as_dict())
    rate = report.rate_limit.get("usage")
    print(f"{report.requests} requests" + (f", rate limit gebruik {rate}" if rate else ""))
    return list(report.errors)


def _sync_remote(settings: Settings) -> None:
    from .remote import Crypto, RemoteError
    from .remote import sync as remote_sync

    remote = _remote(settings)
    where = settings.remote_dir or f"{settings.s3_bucket} ({settings.s3_endpoint})"
    print(f"Versleutelde sync met {where}")
    started = datetime.now(timezone.utc).isoformat(timespec="seconds")
    try:
        result = remote_sync(settings.data_dir, remote, Crypto.from_key_file(settings.storage_key_path), progress=print)
    except RemoteError as exc:
        raise SystemExit(str(exc)) from None
    print(f"  {result.summary()}")
    for name, error in sorted(result.failed.items()):
        print(f"  Onleesbaar, overgeslagen: {name} ({error})", file=sys.stderr)
    for name, error in sorted(result.refused.items()):
        print(f"  Geweigerd door de opslag, overgeslagen: {name} ({error}). De volgende sync probeert het opnieuw.",
              file=sys.stderr)
    for name, why in sorted(result.damaged.items()):
        print(f"  Beschadigd bestand, niet geüpload: {name} ({why})", file=sys.stderr)
    for name in result.locked:
        print(f"  Vergrendeld in de opslag: {name}. De opslag houdt de oude versie; de nieuwe versie staat alleen op "
              "deze laptop.", file=sys.stderr)
    for name in result.rejected:
        print(f"  Ongeldige naam, overgeslagen (schrijft niets op deze laptop): {name!r}", file=sys.stderr)
    _log(settings, {"source": "remote", "started_at": started,
                    "finished_at": datetime.now(timezone.utc).isoformat(timespec="seconds"),
                    "uploaded": len(result.uploaded), "downloaded": len(result.downloaded),
                    "merged": result.merged, "conflicts": result.conflicts, "damaged": result.damaged,
                    "locked": result.locked, "requests": 0, "errors": {**result.failed, **result.refused}})
    _phone_freshness(settings)


def _phone_freshness(settings: Settings) -> None:
    """A silent stop of the phone must show: one line after each sync, a warning when the data is old."""
    from .phone import STALE_HOURS, freshness

    found = freshness(RawStore(settings.raw_dir))
    if found is None:
        return
    line, stale = found
    print(f"  {line}")
    if stale:
        print(f"  Let op: de telefoon las de Loop meer dan {STALE_HOURS} uur niet. Open de app, of kijk met "
              "`uv run neverhealth phone-log`. De Loop bewaart de gegevens tot de volgende uitlezing.", file=sys.stderr)


def _log(settings: Settings, entry: dict) -> None:
    settings.sync_log.parent.mkdir(parents=True, exist_ok=True)
    with settings.sync_log.open("a") as fh:
        fh.write(json.dumps(entry) + "\n")


def cmd_sync(settings: Settings, args: argparse.Namespace) -> None:
    from .auth import load_token

    # AccessLink is off by default: the band data comes through the phone app and the own storage. Older
    # AccessLink data stays in data/raw and in the database.
    polar = args.polar
    if polar and load_token(settings.token_path) is None:
        raise SystemExit("Geen Polar-token: draai eerst `uv run neverhealth auth`.")
    remote = not args.no_remote and settings.remote_configured
    if not polar and not remote:
        raise SystemExit("Niets om te syncen: geen eigen opslag in .env (Polar AccessLink staat uit, zie --polar).")
    errors: list[str] = []
    with _lock(settings.data_dir):
        if polar:
            errors = _sync_polar(settings, args)
        if remote:
            _sync_remote(settings)
        if not args.no_build:
            _build(settings)
    if errors:
        print(f"Let op: {len(errors)} fout(en), zie hierboven en {settings.sync_log}", file=sys.stderr)
    _hint_open(settings)


def cmd_keygen(settings: Settings, args: argparse.Namespace) -> None:
    from .remote import Crypto, RemoteError, keygen

    path = settings.storage_key_path
    if path.exists():
        print(f"Sleutel bestaat al: {path}")
        public = Crypto.from_key_file(path).public_b64
    else:
        try:
            public = keygen(path)
        except RemoteError as exc:
            raise SystemExit(str(exc)) from None
        print(f"Nieuwe sleutel: {path}")
        print("Bewaar een kopie buiten deze laptop (wachtwoordmanager): zonder deze sleutel is de")
        print("opslag voor niemand leesbaar, ook niet voor jou. Kopieer hem naar elke machine die analyseert.")
    print(f"Publieke sleutel (voor de telefoon-app): {public}")


def cmd_phone_setup(settings: Settings, args: argparse.Namespace) -> None:
    from .phone import PhoneSetupError, build_apk, build_config, install
    from .remote import RemoteError

    try:
        config = build_config(settings, args.device_id)
        print(f"App bouwen voor Loop {config['deviceId']} → bucket {config['bucket']} ...")
        apk = build_apk(config)
        how = install(apk, args.phone)
    except (PhoneSetupError, RemoteError) as exc:
        raise SystemExit(str(exc)) from None
    if how:
        print(f"Geïnstalleerd via {how} en gestart.")
        return
    print(f"Klaar: {apk}")
    print("Geen telefoon gevonden via USB of wifi. Zet op de telefoon Draadloze foutopsporing aan en draai dit")
    print("commando opnieuw (de eerste keer: uv run neverhealth phone-pair <code>). Of stuur de APK naar jezelf;")
    print("hij bevat het telefoon-token, dus alleen naar jezelf en het bericht daarna verwijderen.")


def cmd_phone_pair(settings: Settings, args: argparse.Namespace) -> None:
    from .phone import PhoneSetupError, pair

    try:
        address = pair(args.code, args.address)
    except PhoneSetupError as exc:
        raise SystemExit(str(exc)) from None
    print(f"Gekoppeld met de telefoon ({address}).")
    print("Vanaf nu installeert uv run neverhealth phone-setup de app via wifi, zolang Draadloze foutopsporing")
    print("aanstaat en laptop en telefoon op hetzelfde wifi zitten.")


def cmd_phone_backup(settings: Settings, args: argparse.Namespace) -> None:
    import getpass
    from pathlib import Path

    import duckdb

    from . import __version__, backup

    target = Path(args.file).expanduser()
    if target.exists():
        raise SystemExit(f"{target} bestaat al. Kies een nieuwe naam: dit commando overschrijft niets.")
    if not target.parent.is_dir():
        raise SystemExit(f"De map {target.parent} bestaat niet.")
    if settings.remote_configured and not args.no_sync:
        _sync_remote(settings)
    password = getpass.getpass(f"Nieuw wachtwoord voor dit bestand (minstens {backup.MIN_PASSWORD} tekens): ")
    if len(password) < backup.MIN_PASSWORD:
        raise SystemExit("Het wachtwoord is te kort.")
    if getpass.getpass("Nog een keer: ") != password:
        raise SystemExit("De twee wachtwoorden zijn niet gelijk.")
    with _lock(settings.data_dir, wait_s=LOCK_WAIT_S):
        _build(settings, quiet=True)  # the score rows of all days, with the present method
        con = duckdb.connect(str(settings.db_path), read_only=True)
        try:
            made = backup.write(target, password, RawStore(settings.raw_dir), settings.notes_path, con, __version__,
                                progress=lambda kind: print(f"  {kind}"))
        except (backup.BackupError, OSError) as exc:
            raise SystemExit(f"Back-up mislukt: {exc}") from None
        finally:
            con.close()
    span = f", {made.first} t/m {made.last}" if made.first else ""
    print(f"✓ {target}: {made.records} records{span}, {made.scores} dagen met scores, {made.notes} notities "
          f"({target.stat().st_size / 1e6:.1f} MB)")
    if made.skipped:
        print(f"  {made.skipped} onleesbare bestanden overgeslagen; ze blijven staan in {settings.raw_dir}.")
    print("Zet dit bestand op de telefoon of in Google Drive. In de app: Loop → Backup → Choose a file.")


def cmd_phone_log(settings: Settings, args: argparse.Namespace) -> None:
    from .phone import LOG_KINDS, latest_state, log_lines

    if settings.remote_configured and not args.no_sync:
        _sync_remote(settings)
        print()
    store = RawStore(settings.raw_dir)
    state = latest_state(store)
    if state is None and not any(store.keys(kind) for kind in LOG_KINDS.values()):
        raise SystemExit("Nog niets van de telefoon: de app stuurt status en logs mee bij elke sync.")
    if state is not None and not args.log_only:
        print(f"Status van de telefoon ({_local_time(state.get('taken_at'))}):")
        print(json.dumps(state, indent=2, ensure_ascii=False))
        print()
    stream = "sdk" if args.sdk else "app"
    day, lines = log_lines(store, stream, args.date)
    if day is None:
        print(f"Nog geen {stream}-log van de telefoon.")
        return
    shown = lines[-args.lines:] if args.lines else lines
    print(f"{'Bluetooth-log (Polar SDK)' if args.sdk else 'App-log'} van {day}: {len(shown)} van {len(lines)} regels")
    for line in shown:
        print(f"  {line}")


def _local_time(iso: str | None) -> str:
    if not iso:
        return "onbekend"
    try:
        return datetime.fromisoformat(iso.replace("Z", "+00:00")).astimezone().strftime("%d-%m %H:%M")
    except ValueError:
        return iso


def cmd_build(settings: Settings, args: argparse.Namespace) -> None:
    with _lock(settings.data_dir):
        _build(settings)


def _show(v: object) -> str:
    if isinstance(v, float):
        return f"{v:.2f}".rstrip("0").rstrip(".")
    if isinstance(v, datetime):
        return v.strftime("%Y-%m-%d %H:%M:%S")
    return str(v)


def cmd_compare(settings: Settings, args: argparse.Namespace) -> None:
    from .build import compare_sources

    rows = compare_sources(RawStore(settings.raw_dir))
    if not rows:
        print("Nog geen dagen of trainingen met data uit beide bronnen (AccessLink en band).")
        return
    print("Band (app) tegen AccessLink, op dagen en trainingen met beide bronnen.")
    print("= gelijk (op 0,1 na), ≠ verschilt. Dagtotalen van vandaag verschillen door het tijdstip van ophalen.\n")
    print(f"  {'':<28} {'AccessLink':>20}  {'band':>20}")
    shown = [r for r in rows if args.all or not r["same"]]
    last = None
    for r in shown:
        head = (r["table"], r["key"])
        if head != last:
            print(f"{r['table']} {_show(r['key'])}")
            last = head
        mark = "=" if r["same"] else "≠"
        print(f"  {mark} {r['field']:<26} {_show(r['accesslink']):>20}  {_show(r['ble']):>20}")
    same = sum(r["same"] for r in rows)
    print(f"\n{same} van {len(rows)} velden gelijk." + ("" if args.all else " Alles tonen: --all"))


def cmd_scores(settings: Settings, args: argparse.Namespace) -> None:
    import duckdb

    from .scores import COMPARED, EARLY_MIN_NIGHTS, differences, phone_rows

    if not settings.db_path.exists():
        raise SystemExit("Nog geen database. Draai eerst: uv run neverhealth build")
    con = duckdb.connect(str(settings.db_path), read_only=True)
    cols = ["date", "sleep", "readiness", "readiness_nights", "load", "trimp", "sleep_low", "sleep_high",
            "readiness_low", "readiness_high", "load_low", "load_high", "energy", "energy_low", "physical_load",
            "readiness_early", "active_met_h"]
    rows = con.execute(f"SELECT {', '.join(cols)} FROM scores ORDER BY date DESC LIMIT ?", [args.days]).fetchall()
    phone = phone_rows(RawStore(settings.raw_dir))
    if not rows:
        print("Nog geen scores: de database heeft geen nachten of hartslag.")
        return
    print("Eigen scores (methode: docs/scores.md). Tussen haakjes: je normale bereik.\n")
    print(f"  {'datum':<12}{'Sleep':>16}{'Readiness':>20}{'Load':>16}   MET-u   {'Energy':>12}   telefoon")

    def cell(v: int | None, lo: float | None, hi: float | None) -> str:
        if v is None:
            return "–"
        return f"{v} ({lo:.0f}–{hi:.0f})" if lo is not None else str(v)

    names = dict(zip(COMPARED, ("Sleep", "Readiness", "Load", "Energy")))
    for row in reversed(rows):
        d, sl, rd, rn, ld, tr, sl_lo, sl_hi, rd_lo, rd_hi, ld_lo, ld_hi, en, en_lo, pl, early, met_h = row
        if rd is not None or rn is None:
            ready = cell(rd, rd_lo, rd_hi) + (" vroeg" if early else "")
        else:
            ready = f"opbouw {min(rn, EARLY_MIN_NIGHTS)}/{EARLY_MIN_NIGHTS}" if rn < EARLY_MIN_NIGHTS else "–"
        trimp = f"{met_h:6.1f}" if met_h is not None else "      "
        # Energy at the wake-up, and the lowest value of the day.
        energy = f"{'–' if en is None else f'{en}%'} / {'–' if en_lo is None else f'{en_lo}%'}"
        tel = ""
        if d in phone:
            diff = differences(dict(zip(cols, row)), phone[d])
            tel = "=" if not diff else ", ".join(f"{names[k]} {'–' if p is None else p}" for k, _, p in diff)
        print(f"  {d.isoformat():<12}{cell(sl, sl_lo, sl_hi):>16}{ready:>20}{cell(ld, ld_lo, ld_hi):>16}   {trimp}"
              f"   {energy:>12}   {tel}")
    print("\nReadiness 'vroeg': minder dan 14 nachten, alleen HRV en RHR (methode: docs/scores.md, Early Readiness).")
    print("Load: MET-u = activiteit boven rust in MET-uren, met verhoogde hartslag (methode: docs/scores.md, Load).")
    print("Energy (batterij): bij het wakker worden / laagste waarde van de dag (methode: docs/scores.md, Energy).")
    if phone:
        print("\nTelefoon: = gelijk, anders de waarde van de telefoon. De telefoon heeft alleen banddata. De laptop heeft ook\n"
              "AccessLink-data, als je die ophaalde: tot 28 dagen daarna kan de verhoogde hartslag (Load, Energy) verschillen.")


def cmd_test_constants(settings: Settings, args: argparse.Namespace) -> None:
    import duckdb

    from . import body, constants

    if not settings.db_path.exists():
        raise SystemExit("Nog geen database. Draai eerst: uv run neverhealth sync")
    con = duckdb.connect(str(settings.db_path), read_only=True)
    print(constants.report(con, body.load(RawStore(settings.raw_dir))))


def cmd_status(settings: Settings, args: argparse.Namespace) -> None:
    from .auth import load_token

    print(f"Data-map: {settings.data_dir}")
    token = load_token(settings.token_path)
    if token is None:
        print("Polar:    AccessLink staat uit (geen token)")
    else:
        print("Polar:    token aanwezig; AccessLink alleen met sync --polar")
    store = RawStore(settings.raw_dir)
    kinds = store.kinds()
    if kinds:
        print("Ruwe data:")
        for kind in kinds:
            keys = store.keys(kind)
            span = f"{keys[0][:10]} .. {keys[-1][:10]}" if keys else ""
            print(f"  {kind:<30} {len(keys):>5}  {span}")
    else:
        print("Ruwe data: nog niets")
    if settings.remote_configured:
        where = settings.remote_dir or f"{settings.s3_bucket} ({settings.s3_endpoint})"
        key = "sleutel aanwezig" if settings.storage_key_path.exists() else "GEEN sleutel: `uv run neverhealth keygen`"
        print(f"Opslag:   {where}, {key}")
    if settings.sync_log.exists():
        entries = [json.loads(line) for line in settings.sync_log.read_text().strip().splitlines() if line]
        polar = [e for e in entries if e.get("source") != "remote"]
        remote = [e for e in entries if e.get("source") == "remote"]
        if polar:
            last = polar[-1]
            print(f"Laatste Polar-sync: {last['finished_at']} ({last['requests']} requests, {len(last['errors'])} fouten)")
            for name, err in last["errors"].items():
                print(f"  ! {name}: {err}")
        if remote:
            last = remote[-1]
            print(f"Laatste opslag-sync: {last['finished_at']} ({last['uploaded']} geüpload, {last['downloaded']} gedownload)")
    from .phone import latest_state

    phone = latest_state(RawStore(settings.raw_dir))
    if phone is not None:
        result = phone.get("status", {}).get("last_result") or "nog niet gesynct"
        print(f"Telefoon: status van {_local_time(phone.get('taken_at'))}, laatste sync {result}"
              " (details: `uv run neverhealth phone-log`)")
    _hint_open(settings)


BUILD_LATER = "Er draait nog een sync of build: de database neemt de notitie mee bij de volgende sync."


def cmd_review(settings: Settings, args: argparse.Namespace) -> None:
    from .review import run_review

    eps = _open_episodes(settings, recent_days=args.days)
    if eps is None:
        raise SystemExit("Nog geen (actuele) database: draai eerst `uv run neverhealth sync` of `build`.")
    if args.list:
        from .review import fmt_episode

        if not eps:
            print(f"Geen opvallende periodes zonder notitie in de laatste {args.days} dagen.")
        for ep in eps:
            span = ep.start.isoformat() if ep.days == 1 else f"{ep.start}..{ep.end}"
            print(f"{span}  {fmt_episode(ep)}")
            for line in ep.describe():
                print(f"    {line}")
        return
    if run_review(eps, settings.notes_path):
        print(f"Opgeslagen in {settings.notes_path} (met de hand te bewerken).")
        with _lock(settings.data_dir, wait_s=LOCK_WAIT_S, required=False) as locked:
            if locked:
                _build(settings, quiet=True)
        if not locked:
            print(BUILD_LATER, file=sys.stderr)


def cmd_note(settings: Settings, args: argparse.Namespace) -> None:
    from . import notes

    if not args.when:
        recent = notes.load_all(settings.notes_path, RawStore(settings.raw_dir))[-15:]
        print("\n".join(n.line() for n in recent) if recent else "Nog geen notities.")
        return
    if not args.text:
        raise SystemExit('Geef ook een tekst, bv.: neverhealth note gisteren "concert #laat"')
    try:
        start, end = notes.parse_span(args.when)
    except ValueError as exc:
        raise SystemExit(f"Onbekende datum '{args.when}': gebruik vandaag, gisteren, 2026-10-03 of 2026-10-03..2026-10-05 ({exc})")
    # Under the lock: a running sync can merge notes.txt, and a note written during it could get lost.
    with _lock(settings.data_dir, wait_s=LOCK_WAIT_S, required=False) as locked:
        note = notes.add(settings.notes_path, start, end, " ".join(args.text))
        print(f"✓ {note.line()}")
        if locked and settings.db_path.exists():
            _build(settings, quiet=True)
    if not locked:
        print(BUILD_LATER, file=sys.stderr)


# The order and the Dutch names of the body fields.
BODY_NAMES = {"sex": "Geslacht", "birthDate": "Geboortedatum", "heightCm": "Lengte (cm)", "weightKg": "Gewicht (kg)",
              "maxHr": "Maximale hartslag", "restingHr": "Rusthartslag", "vo2Max": "VO2max"}


def _polar_body(store: RawStore, day: date) -> dict[str, Any]:
    """The values of Polar for [day]. The scores use the same rule for the heart rates and the sex."""
    from . import body
    from .build import _f

    infos = [p for _, p in store.iter_data("physical_info") if p]
    if not infos:
        return {}
    base = body.base_on(body.polar(store), day)
    last = infos[-1]
    for key in ("maxHr", "restingHr", "vo2Max"):
        if base[key] is not None and base[key] == int(base[key]):
            base[key] = int(base[key])
    return {**base, "birthDate": last.get("birthday"), "heightCm": _f(last.get("height")), "weightKg": _f(last.get("weight"))}


def cmd_body(settings: Settings, args: argparse.Namespace) -> None:
    from . import body

    store = RawStore(settings.raw_dir)
    stored = body.load(store)
    today = date.today()
    base = _polar_body(store, today)
    try:
        fields = body.parse(sex=args.sex, birth_date=args.birth_date, height=args.height, weight=args.weight,
                            max_hr=args.max_hr, today=today, resting_hr=body.on(base, stored, today).get("restingHr"))
    except body.BodyError as exc:
        raise SystemExit(str(exc)) from None
    if not fields:
        now = body.on(base, stored, today)
        guessed = body.estimated_on(stored, today)
        for key, name in BODY_NAMES.items():
            value = now.get(key)
            text = "onbekend" if value is None else {"MALE": "man", "FEMALE": "vrouw"}.get(value, value)
            print(f"{name}: {text}" + (" (geschat door de app)" if key in guessed else ""))
        return
    with _lock(settings.data_dir, wait_s=LOCK_WAIT_S, required=False) as locked:
        body.save(store, fields, today)
        if locked and settings.db_path.exists():
            _build(settings, quiet=True)
    print(f"✓ Opgeslagen, geldt vanaf {today}: " + ", ".join(
        f"{BODY_NAMES[k].lower()} {({'MALE': 'man', 'FEMALE': 'vrouw'}).get(v, v)}" for k, v in fields.items()))
    scored = bool(set(fields) & set(body.SCORE_FIELDS))
    if scored:
        print("Dagen vóór die datum houden hun scores. De laptop gebruikt de nieuwe waarde vanaf die datum.")
    if "maxHr" in fields:
        print("Een hogere gemeten hartslag uit een training blijft het maximum.")
    if set(fields) - set(body.SCORE_FIELDS):
        print("Lengte, gewicht en geboortedatum hebben geen effect op de scores. De Loop krijgt ze alleen bij zijn")
        print("instelling (na een fabrieksreset).")
    print("Telefoon: draai uv run neverhealth phone-setup. Tot dan gebruikt de app de oude waarden.")
    if scored:
        print(f"Tot die tijd kunnen de scores op de telefoon vanaf {today} verschillen van de laptop.")
        print(f"Doe dat binnen {body.PHONE_REDO_DAYS} dagen: de app rekent de dagen vanaf {today} dan opnieuw uit. Later "
              "houden de oudste dagen op de telefoon de oude waarde.")
    now = body.on(base, body.load(store, quiet=True), today)
    if scored and (now.get("restingHr") is None or now.get("maxHr") is None):
        print("Let op: de rusthartslag en de maximale hartslag zijn nog niet allebei bekend. Geslacht en maximale hartslag")
        print("hebben dan geen effect op de scores. Vul ze aan in de app: tabblad Loop, About you.")
    if not locked:
        print(BUILD_LATER, file=sys.stderr)


def cmd_demo(settings: Settings, args: argparse.Namespace) -> None:
    from .demo import generate

    if not args.data_dir and "NEVERHEALTH_DATA_DIR" not in os.environ:
        settings = settings.with_data_dir("data-demo")
    if settings.raw_dir.exists() and not (settings.data_dir / "DEMO").exists():
        raise SystemExit(f"{settings.data_dir} bevat al echte data; kies een andere --data-dir.")
    with _lock(settings.data_dir):
        (settings.data_dir / "DEMO").write_text("Synthetic data generated by `neverhealth demo`.\n")
        generate(RawStore(settings.raw_dir), days=args.days)
        print(f"Synthetische data voor {args.days} dagen geschreven naar {settings.raw_dir}")
        _build(settings)
    rel = settings.data_dir.relative_to(PROJECT_ROOT) if settings.data_dir.is_relative_to(PROJECT_ROOT) else settings.data_dir
    print(f"\nVerkennen: NEVERHEALTH_DATA_DIR={rel} uv run marimo edit analysis/explore.py")


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(prog="neverhealth", description="Gezondheidsdata van je Polar Loop: eigen versleutelde opslag -> lokale DuckDB, scores en trends")
    parser.add_argument("--data-dir", help="data-map (standaard: data/, of NEVERHEALTH_DATA_DIR)")
    sub = parser.add_subparsers(dest="command", required=True)

    p = sub.add_parser("auth", help="koppel je Polar-account (OAuth) en registreer bij de client")
    p.add_argument("--no-browser", action="store_true", help="open de browser niet automatisch")
    p.set_defaults(func=cmd_auth)

    p = sub.add_parser("keygen", help="maak de sleutel voor versleutelde opslag (of toon de publieke sleutel)")
    p.set_defaults(func=cmd_keygen)

    p = sub.add_parser("phone-setup", help="bouw de telefoon-app met je instellingen erin en installeer via USB of wifi")
    p.add_argument("--device-id", help="device-id van de Loop (standaard: uit de laatste nacht of training)")
    p.add_argument("--phone", metavar="IP:POORT", help="adres van de telefoon als die niet vanzelf gevonden wordt "
                   "(Draadloze foutopsporing → IP-adres en poort)")
    p.set_defaults(func=cmd_phone_setup)

    p = sub.add_parser("phone-pair", help="koppel de laptop één keer met de telefoon, voor installeren via wifi")
    p.add_argument("code", help="de koppelingscode van zes cijfers op de telefoon")
    p.add_argument("address", nargs="?", metavar="IP:POORT", help="adres uit het koppelscherm (standaard: zelf zoeken)")
    p.set_defaults(func=cmd_phone_pair)

    p = sub.add_parser("sync", help="haal nieuwe data op uit de eigen opslag en bouw de database")
    p.add_argument("--polar", action="store_true",
                   help="ook Polar AccessLink (alleen met een Polar-account)")
    p.add_argument("--days", type=int, default=28, help="met --polar: hoeveel dagen terug (max 28, API-limiet)")
    p.add_argument("--only", nargs="+", metavar="RESOURCE", help="met --polar: alleen deze resources (bv. sleep exercises)")
    p.add_argument("--no-build", action="store_true", help="database niet opnieuw bouwen")
    p.add_argument("--no-polar", action="store_true", help=argparse.SUPPRESS)  # old option: AccessLink is now off by default
    p.add_argument("--no-remote", action="store_true", help="eigen opslag overslaan")
    p.set_defaults(func=cmd_sync)

    p = sub.add_parser("phone-backup", help="maak van je geschiedenis een versleuteld bestand dat de telefoon-app kan inlezen")
    p.add_argument("file", metavar="BESTAND", help="het nieuwe bestand, bv. ~/neverhealth-laptop.nhb")
    p.add_argument("--no-sync", action="store_true", help="niet eerst ophalen uit de opslag")
    p.set_defaults(func=cmd_phone_backup)

    p = sub.add_parser("phone-log", help="status en logs van de telefoon-app (haalt eerst nieuwe op)")
    p.add_argument("--sdk", action="store_true", help="het Bluetooth-log van de Polar SDK in plaats van het app-log")
    p.add_argument("--date", help="dag van het log (JJJJ-MM-DD), standaard de nieuwste")
    p.add_argument("--lines", type=int, default=80, help="laatste N regels (0 = alles), standaard 80")
    p.add_argument("--log-only", action="store_true", help="alleen het log, niet de status")
    p.add_argument("--no-sync", action="store_true", help="niet eerst ophalen uit de opslag")
    p.set_defaults(func=cmd_phone_log)

    p = sub.add_parser("build", help="bouw de DuckDB-database opnieuw uit de ruwe data")
    p.set_defaults(func=cmd_build)

    p = sub.add_parser("compare", help="vergelijk de banddata van de app met AccessLink")
    p.add_argument("--all", action="store_true", help="toon ook de gelijke velden")
    p.set_defaults(func=cmd_compare)

    p = sub.add_parser("scores", help="toon de eigen scores Sleep, Readiness en Load per dag")
    p.add_argument("--days", type=int, default=14, help="aantal dagen (standaard 14)")
    p.set_defaults(func=cmd_scores)

    p = sub.add_parser("test-constants", help="test de voorlopige constanten van de scores op je eigen data")
    p.set_defaults(func=cmd_test_constants)

    p = sub.add_parser("status", help="toon token, opgeslagen data en laatste sync")
    p.set_defaults(func=cmd_status)

    p = sub.add_parser("review", help="verklaar opvallende dagen met een paar toetsen")
    p.add_argument("--days", type=int, default=21, help="alleen periodes uit de laatste N dagen (standaard 21)")
    p.add_argument("--list", action="store_true", help="alleen tonen, niets vragen (voor scripts en Claude Code)")
    p.set_defaults(func=cmd_review)

    p = sub.add_parser("note", help="notitie toevoegen (of zonder argumenten: laatste notities tonen)")
    p.add_argument("when", nargs="?", help="vandaag, gisteren, 2026-10-03 of 2026-10-03..2026-10-05")
    p.add_argument("text", nargs="*", help="tekst, optioneel met #tags")
    p.set_defaults(func=cmd_note)

    p = sub.add_parser("body", help="toon of zet lengte, gewicht, geboortedatum, geslacht en maximale hartslag")
    p.add_argument("--max-hr", help="maximale hartslag (slagen per minuut)")
    p.add_argument("--sex", help="man of vrouw")
    p.add_argument("--birth-date", metavar="JJJJ-MM-DD", help="geboortedatum")
    p.add_argument("--height", metavar="CM", help="lengte in cm")
    p.add_argument("--weight", metavar="KG", help="gewicht in kg")
    p.set_defaults(func=cmd_body)

    p = sub.add_parser("demo", help="genereer synthetische data in data-demo/ om alles te testen")
    p.add_argument("--days", type=int, default=90)
    p.set_defaults(func=cmd_demo)

    args = parser.parse_args(argv)
    settings = load_settings()
    if args.data_dir:
        settings = settings.with_data_dir(args.data_dir)
    from .body import BodyError

    try:
        args.func(settings, args)
    except BodyError as exc:
        raise SystemExit(str(exc)) from None


if __name__ == "__main__":
    main()
