#!/bin/bash
# Graphite local-socket adapter. Does not stop/restart wdtt, edit its DB or replace its binary.
set -euo pipefail
umask 077
[ "$(id -u)" = 0 ] || { echo 'Root required'; exit 1; }
[ -S /run/wdtt/admin.sock ] || { echo 'Compatible WDTT admin socket not found'; exit 1; }
command -v python3 >/dev/null
command -v openssl >/dev/null
[ -f "${1:-}" ] || { echo 'Gateway source missing'; exit 1; }
broker_source="$(dirname "$1")/graphite_vk.py"
[ -f "$broker_source" ] || { echo 'VK broker source missing'; exit 1; }
python3 -m py_compile "$1" "$broker_source"
if ss -H -ltn 'sport = :56002' | grep -q .; then
 systemctl is-active --quiet graphite-control.service || { echo 'TCP 56002 is occupied by another service'; exit 1; }
fi
install -d -m 700 /etc/graphite-control
install -d -m 755 /usr/local/lib/graphite-control
if [ ! -f /etc/graphite-control/admin.token ]; then openssl rand -hex 32 > /etc/graphite-control/admin.token; fi
if [ ! -f /etc/graphite-control/admin.crt ] || [ ! -f /etc/graphite-control/admin.key ]; then
 openssl req -x509 -newkey rsa:3072 -nodes -days 3650 -subj '/CN=Graphite local control' -keyout /etc/graphite-control/admin.key -out /etc/graphite-control/admin.crt >/dev/null 2>&1
fi
chmod 600 /etc/graphite-control/admin.*
python3 -m py_compile "$1"
# Keep one previous control-plane binary; the VPN itself is not changed.
[ ! -f /usr/local/lib/graphite-control/server.py ] || cp -a /usr/local/lib/graphite-control/server.py /usr/local/lib/graphite-control/server.py.previous
install -m 600 "$broker_source" /usr/local/lib/graphite-control/graphite_vk.py
install -m 600 "$1" /usr/local/lib/graphite-control/server.py
cat > /etc/systemd/system/graphite-control.service <<'UNIT'
[Unit]
Description=Graphite HTTPS administration and private subscriptions
After=network-online.target wdtt.service
Wants=network-online.target
[Service]
Type=simple
User=root
UMask=0077
ExecStart=/usr/bin/python3 /usr/local/lib/graphite-control/server.py
Restart=on-failure
RestartSec=3
NoNewPrivileges=true
PrivateTmp=true
ProtectSystem=strict
ProtectHome=true
ReadWritePaths=/etc/graphite-control
RestrictAddressFamilies=AF_INET AF_INET6 AF_UNIX
MemoryMax=128M
TasksMax=48
[Install]
WantedBy=multi-user.target
UNIT
if command -v iptables >/dev/null; then
 iptables -C INPUT -p tcp --dport 56002 -m comment --comment GRAPHITE_CONTROL -j ACCEPT 2>/dev/null || iptables -I INPUT -p tcp --dport 56002 -m comment --comment GRAPHITE_CONTROL -j ACCEPT
fi
if command -v ufw >/dev/null && ufw status | grep -q 'Status: active'; then ufw allow 56002/tcp >/dev/null; fi
if command -v firewall-cmd >/dev/null && firewall-cmd --state >/dev/null 2>&1; then firewall-cmd --permanent --add-port=56002/tcp >/dev/null; firewall-cmd --add-port=56002/tcp >/dev/null; fi
systemctl daemon-reload
systemctl enable graphite-control.service >/dev/null
systemctl restart graphite-control.service
for i in $(seq 1 20); do
 if systemctl is-active --quiet graphite-control.service && ss -H -ltn 'sport = :56002' | grep -q .; then echo GRAPHITE_CONTROL_OK; exit 0; fi
 sleep 1
done
echo 'Graphite control plane not ready; WDTT was not modified'
exit 1
