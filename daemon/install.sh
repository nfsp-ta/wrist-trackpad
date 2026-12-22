#!/bin/sh
# Installs the daemon as a systemd user service that starts at login. No root needed.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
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
