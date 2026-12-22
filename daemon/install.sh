#!/bin/sh
# Installs the daemon for the current user and starts it at login. No root needed.
# Linux: a systemd user service. macOS: a launch agent.
set -eu
here=$(cd "$(dirname "$0")" && pwd)

if [ "$(uname)" = Darwin ]; then
    label=io.github.nfsp-ta.wrist-trackpad
    data="$HOME/Library/Application Support/wrist-trackpad"
    log="$HOME/Library/Logs/wrist-trackpad.log"
    plist="$HOME/Library/LaunchAgents/$label.plist"
    python3 -c 'import sys; sys.exit(sys.version_info < (3, 9))' ||
        { echo "Python 3.9 or later is needed." >&2; exit 1; }
    mkdir -p "$data" "$HOME/Library/LaunchAgents" "$HOME/Library/Logs"
    python3 -m venv "$data/venv"
    "$data/venv/bin/python" -m pip install --quiet --disable-pip-version-check --only-binary cryptography cryptography
    "$data/venv/bin/python" - "$plist" "$label" "$log" "$data/venv/bin/python" "$here/wrist_trackpad.py" <<'PY'
import plistlib, sys
path, label, log, python, script = sys.argv[1:]
with open(path, "wb") as f:
    plistlib.dump({
        "Label": label,
        "ProgramArguments": [python, "-u", script, "serve"],
        "RunAtLoad": True,
        "KeepAlive": {"SuccessfulExit": False},
        "ProcessType": "Interactive",
        "StandardOutPath": log,
        "StandardErrorPath": log,
    }, f)
PY
    launchctl bootout "gui/$(id -u)/$label" 2>/dev/null && sleep 1 || true
    launchctl bootstrap "gui/$(id -u)" "$plist"
    cat <<TEXT
Installed, and it will start when you log in. If macOS asks, allow Python to control the
computer (Privacy & Security > Accessibility) and to find devices on the local network.
Messages go to $log

To pair a watch:

  "$data/venv/bin/python" "$here/wrist_trackpad.py" pair
TEXT
    exit 0
fi

unit_dir="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user"
mkdir -p "$unit_dir"
cat > "$unit_dir/wrist-trackpad.service" <<UNIT
[Unit]
Description=Wrist Trackpad daemon

[Service]
ExecStart=/usr/bin/python3 "$here/wrist_trackpad.py" serve
Restart=on-failure
RestartSec=3
NoNewPrivileges=yes

[Install]
WantedBy=default.target
UNIT
systemctl --user daemon-reload
systemctl --user enable wrist-trackpad.service
systemctl --user restart wrist-trackpad.service
sleep 1
systemctl --user --no-pager status wrist-trackpad.service
