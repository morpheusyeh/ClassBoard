#!/bin/sh
# 续期和后台维护共用文件锁，避免两个进程同时更新证书材料。
set -eu
cd /opt/classboard-relay
exec 9>state/native-admin.lock
flock 9
if [ -s state/acme-quick/email ]; then
    python3 -EBs quick-cert.py
else
    ./venv/bin/certbot renew --non-interactive --quiet --cert-name classboard \
      --config-dir "$PWD/state/acme-native" --work-dir "$PWD/state/acme-work" --logs-dir "$PWD/state/acme-logs"
    ./venv/bin/python -IB publish_cert.py
fi
if systemctl is-active --quiet classboard-relay.service; then
    systemctl reload classboard-relay.service
fi
if systemctl is-active --quiet nginx; then
    systemctl reload nginx
fi
