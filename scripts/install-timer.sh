#!/usr/bin/env bash
# Install a systemd *user* timer that runs `neverhealth sync` every 4 hours: it gets the encrypted phone
# data from the own bucket (R2) into data/raw/ and builds the database. It catches up after the laptop
# was off. Undo with: scripts/install-timer.sh --remove
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
UNIT_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user"
BIN="$ROOT/.venv/bin/neverhealth"

if [[ "${1:-}" == "--remove" ]]; then
    systemctl --user disable --now neverhealth-sync.timer 2>/dev/null || true
    rm -f "$UNIT_DIR/neverhealth-sync.service" "$UNIT_DIR/neverhealth-sync.timer"
    systemctl --user daemon-reload
    echo "Timer verwijderd."
    exit 0
fi

[[ -x "$BIN" ]] || { echo "Niet gevonden: $BIN — draai eerst 'uv sync' in $ROOT" >&2; exit 1; }
[[ -f "$ROOT/.secrets/storage.key" ]] || { echo "Geen opslagsleutel in .secrets/storage.key — zie docs/setup.md, 'Encrypted storage in R2'" >&2; exit 1; }

mkdir -p "$UNIT_DIR"
cat > "$UNIT_DIR/neverhealth-sync.service" <<EOF
[Unit]
Description=neverhealth: get the phone data from the own storage and build the database
Wants=network-online.target
After=network-online.target

[Service]
Type=oneshot
WorkingDirectory=$ROOT
ExecStart=$BIN sync
Nice=10
IOSchedulingClass=idle
EOF

cat > "$UNIT_DIR/neverhealth-sync.timer" <<EOF
[Unit]
Description=neverhealth: sync every 4 hours

[Timer]
OnCalendar=*-*-* 00/4:17:00
RandomizedDelaySec=10min
Persistent=true

[Install]
WantedBy=timers.target
EOF

systemctl --user daemon-reload
systemctl --user enable --now neverhealth-sync.timer
systemctl --user list-timers neverhealth-sync.timer --no-pager
echo
echo "Logs: journalctl --user -u neverhealth-sync.service -e"
