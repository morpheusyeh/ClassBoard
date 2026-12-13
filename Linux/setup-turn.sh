#!/bin/bash
# 中继服务与学校信令端需要一致的共享密钥，用于签发和校验临时凭据。
set -euo pipefail

# One-click coturn (TURN/STUN) installer for ClassBoard WebRTC relay.
# Run as root on the ClassBoard Linux server:
#   sudo bash /opt/classboard-relay/setup-turn.sh [PORT]

root=/opt/classboard-relay
account=classboard-relay
turn_port="${1:-3478}"

[ "$(id -u)" = 0 ] || { echo "请使用 sudo bash 运行此脚本。" >&2; exit 1; }
[ -s "$root/state/public-ip" ] || { echo "未找到 $root/state/public-ip，请先完成 ClassBoard 服务端部署。" >&2; exit 1; }

public_ip="$(tr -d ' \r\n' < "$root/state/public-ip")"
if ! [[ "$turn_port" =~ ^[0-9]+$ ]] || [ "$turn_port" -lt 1 ] || [ "$turn_port" -gt 65535 ]; then
    echo "无效端口：$turn_port" >&2
    exit 1
fi

echo "正在为公网 IP ${public_ip} 配置 TURN 中继（端口 ${turn_port}）..."

if ! command -v turnserver >/dev/null 2>&1; then
    if command -v apt-get >/dev/null 2>&1; then
        export DEBIAN_FRONTEND=noninteractive
        apt-get update -qq
        apt-get install -y -qq coturn
    elif command -v dnf >/dev/null 2>&1; then
        dnf install -y -q coturn
    elif command -v yum >/dev/null 2>&1; then
        yum install -y -q epel-release || true
        yum install -y -q coturn
    else
        echo "无法自动安装 coturn，请手动安装 coturn 后重新运行此脚本。" >&2
        exit 1
    fi
fi

secret="$(python3 -c 'import secrets; print(secrets.token_hex(32))')"
if [ -s "$root/state/turn.conf" ]; then
    existing="$(awk -F= '$1=="secret"{print $2}' "$root/state/turn.conf" | head -n1 || true)"
    if [ "${#existing}" -ge 32 ]; then
        secret="$existing"
    fi
fi

cat > /etc/turnserver.conf <<EOF
# Managed by ClassBoard setup-turn.sh
listening-port=${turn_port}
listening-ip=0.0.0.0
external-ip=${public_ip}
realm=classboard.local
use-auth-secret
static-auth-secret=${secret}
fingerprint
min-port=49152
max-port=49352
no-multicast-peers
no-loopback-peers
denied-peer-ip=127.0.0.0-127.255.255.255
denied-peer-ip=::1
no-cli
no-tlsv1
no-tlsv1_1
stale-nonce=600
EOF
chmod 0640 /etc/turnserver.conf
if getent group turnserver >/dev/null 2>&1; then
    chgrp turnserver /etc/turnserver.conf
fi

if [ -f /etc/default/coturn ]; then
    sed -i 's/^#\?TURNSERVER_ENABLED=.*/TURNSERVER_ENABLED=1/' /etc/default/coturn
fi

cat > "$root/state/turn.conf" <<EOF
host=${public_ip}
port=${turn_port}
secret=${secret}
EOF
chown root:"$account" "$root/state/turn.conf"
chmod 0640 "$root/state/turn.conf"

systemctl enable coturn >/dev/null 2>&1 || true
systemctl restart coturn
systemctl is-active --quiet coturn

if command -v ufw >/dev/null 2>&1 && ufw status | grep -q "Status: active"; then
    ufw allow "${turn_port}/tcp" >/dev/null || true
    ufw allow "${turn_port}/udp" >/dev/null || true
    ufw allow 49152:49352/udp >/dev/null || true
fi

echo ""
echo "TURN 服务已启动并自动接入 ClassBoard！"
echo "  - 配置文件：$root/state/turn.conf（ClassBoard 服务端实时读取，无需重启）"
echo "  - 请确保云服务器安全组 / 防火墙已放行以下入站端口："
echo "      TCP ${turn_port}"
echo "      UDP ${turn_port}"
echo "      UDP 49152-49352"
