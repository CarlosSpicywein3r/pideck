#!/usr/bin/env bash
# Installs the PiDeck agent on Raspberry Pi OS (Trixie / Bookworm).
# Usage:  sudo ./install.sh            (runs the agent as the user who called sudo)
set -euo pipefail

if [[ $EUID -ne 0 ]]; then echo "Run with sudo: sudo ./install.sh"; exit 1; fi
RUN_USER="${SUDO_USER:-pi}"
HERE="$(cd "$(dirname "$0")" && pwd)"

echo "==> Installing packages (from Debian, no pip needed)"
apt-get update
apt-get install -y python3-fastapi python3-uvicorn python3-websockets python3-yaml \
                   python3-psutil python3-gpiozero python3-lgpio

echo "==> Copying agent to /opt/pideck-agent"
install -d /opt/pideck-agent
install -m 755 "$HERE/pideck_agent.py" /opt/pideck-agent/pideck_agent.py
install -m 644 "$HERE/arduino_build.py" /opt/pideck-agent/arduino_build.py

install -d -m 755 /etc/pideck
if [[ ! -f /etc/pideck/config.yaml ]]; then
  TOKEN="$(python3 -c 'import secrets; print(secrets.token_urlsafe(24))')"
  sed "s/^token: .*/token: ${TOKEN}/" "$HERE/config.example.yaml" > /etc/pideck/config.yaml
  echo "==> Created /etc/pideck/config.yaml with a new token"
else
  echo "==> Keeping existing /etc/pideck/config.yaml"
fi
# Root owns it so the dashboard can't be used to change which commands run.
chown root:"$RUN_USER" /etc/pideck/config.yaml
chmod 640 /etc/pideck/config.yaml
usermod -aG gpio "$RUN_USER" || true

echo "==> Installing systemd service (runs as $RUN_USER)"
cat > /etc/systemd/system/pideck-agent.service <<EOF
[Unit]
Description=PiDeck agent
After=network-online.target
Wants=network-online.target

[Service]
User=${RUN_USER}
Environment=PATH=/usr/local/bin:/usr/bin:/bin
ExecStart=/usr/bin/python3 /opt/pideck-agent/pideck_agent.py
Restart=on-failure
RestartSec=3

[Install]
WantedBy=multi-user.target
EOF
systemctl daemon-reload
systemctl enable --now pideck-agent
sleep 2
systemctl --no-pager --lines=5 status pideck-agent || true

IP="$(hostname -I | awk '{print $1}')"
echo
echo "PiDeck agent is running."
echo "  Host:  ${IP}   Port: $(grep '^port:' /etc/pideck/config.yaml | awk '{print $2}')"
echo "  Token: $(grep '^token:' /etc/pideck/config.yaml | awk '{print $2}')"
echo "Enter these in the app's Settings screen."
echo
echo "For the Arduino build server, also run:  sudo ./install-arduino.sh  (needs ~8 GB free)"
