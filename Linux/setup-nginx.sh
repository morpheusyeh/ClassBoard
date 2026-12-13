#!/bin/bash
# 外部 HTTPS 端口与本机后端端口分开配置，避免代理回到自身。
set -euo pipefail

# One-click Nginx HTTP/2 reverse proxy + BBR kernel tuning for ClassBoard on a non-standard HTTPS port.
# Run as root on the ClassBoard Linux server:
#   sudo bash /opt/classboard-relay/setup-nginx.sh [EXTERNAL_PORT] [INTERNAL_PORT]
#
# By default, keeps the existing non-standard HTTPS port for Nginx and moves
# classboard-relay to loopback 127.0.0.1:18443.

root=/opt/classboard-relay
account=classboard-relay
conf=/etc/nginx/conf.d/classboard.conf
sysctl_conf=/etc/sysctl.d/99-classboard-bbr.conf

die() { echo "$1" >&2; exit 1; }
[ "$(id -u)" = 0 ] || die "请使用 sudo bash 运行此脚本。"
[ -x "$root/classboard" ] || die "未找到 $root/classboard，请先完成 ClassBoard 服务端部署。"
[ -s "$root/tls/server.pem" ] || die "未找到证书文件 $root/tls/server.pem，请先完成 ClassBoard 服务端部署。"
cd "$root"

read -r cur_bind cur_port public_ip < <(runuser -u "$account" -- "$root/classboard" show-network)
[ -n "$public_ip" ] || die "无法读取当前网络配置。"

existing_ext=""
if [ -f "$conf" ]; then
    existing_ext="$(awk '/listen[[:space:]]+[0-9]+[[:space:]]+ssl/{print $2; exit}' "$conf" || true)"
fi

if [ "${1:-}" != "" ]; then
    external_port="$1"
elif [ "$cur_bind" = "127.0.0.1" ] && [ -n "$existing_ext" ]; then
    external_port="$existing_ext"
else
    external_port="$cur_port"
fi

if [ "${2:-}" != "" ]; then
    internal_port="$2"
elif [ "$cur_bind" = "127.0.0.1" ] && [ "$cur_port" != "$external_port" ]; then
    internal_port="$cur_port"
elif [ "$external_port" = "18443" ]; then
    internal_port="18444"
else
    internal_port="18443"
fi

valid_port() {
    [[ "$1" =~ ^[0-9]+$ ]] && [ "$1" -ge 1 ] && [ "$1" -le 65535 ] && [ "$1" -ne 80 ]
}
valid_port "$external_port" || die "无效的对外 HTTPS 端口：$external_port（不能为 80）"
valid_port "$internal_port" || die "无效的本机后端端口：$internal_port（不能为 80）"
[ "$external_port" != "$internal_port" ] || die "对外端口与后端端口不能相同（均为 $external_port）。"

echo "正在配置 Nginx HTTP/2 反向代理 + BBR 网络优化："
echo "  公网地址：https://${public_ip}:${external_port}"
echo "  Nginx 对外监听：0.0.0.0:${external_port} (TLS 1.2/1.3 + HTTP/2)"
echo "  ClassBoard 后端：127.0.0.1:${internal_port} (HTTP/1.1 Keep-Alive 池)"

# 1. Install Nginx if needed
if ! command -v nginx >/dev/null 2>&1; then
    echo "正在安装 nginx ..."
    if command -v apt-get >/dev/null 2>&1; then
        export DEBIAN_FRONTEND=noninteractive
        apt-get update -qq
        apt-get install -y -qq nginx
    elif command -v dnf >/dev/null 2>&1; then
        dnf install -y -q nginx
    elif command -v yum >/dev/null 2>&1; then
        yum install -y -q epel-release || true
        yum install -y -q nginx
    else
        die "无法自动安装 nginx，请手动安装 nginx 后重新运行此脚本。"
    fi
fi

# Keep TCP 80 free for Let's Encrypt HTTP-01 certificate renewal (quick-cert.py)
if [ -L /etc/nginx/sites-enabled/default ] && grep -q '/var/www/html' /etc/nginx/sites-enabled/default 2>/dev/null; then
    rm -f /etc/nginx/sites-enabled/default
    echo "已移除 Nginx 默认 80 端口站点，保留 TCP 80 供证书自动续期使用。"
fi
if [ -f /etc/nginx/conf.d/default.conf ] && grep -q '/usr/share/nginx/html' /etc/nginx/conf.d/default.conf 2>/dev/null; then
    mv -f /etc/nginx/conf.d/default.conf /etc/nginx/conf.d/default.conf.disabled
    echo "已停用 Nginx 默认 80 端口配置，保留 TCP 80 供证书自动续期使用。"
fi

# 2. Apply BBR & TCP kernel tuning for mobile / ISP networks
cat > "$sysctl_conf" <<'EOF'
# Managed by ClassBoard setup-nginx.sh
net.core.default_qdisc = fq
net.ipv4.tcp_congestion_control = bbr
net.ipv4.tcp_slow_start_after_idle = 0
net.ipv4.tcp_mtu_probing = 1
net.core.rmem_max = 16777216
net.core.wmem_max = 16777216
net.ipv4.tcp_rmem = 4096 87380 16777216
net.ipv4.tcp_wmem = 4096 65536 16777216
EOF
if ! sysctl -p "$sysctl_conf" >/dev/null 2>&1; then
    echo "提示：部分内核参数未能应用（可能在受限容器内），将继续完成 Nginx 配置。" >&2
fi

# 3. Detect Nginx version for http2 directive syntax (1.25.1+ prefers `http2 on;`)
nginx_ver="$(nginx -v 2>&1 | sed -n 's/.*nginx\/\([0-9.]*\).*/\1/p')"
use_http2_on=0
if [ -n "$nginx_ver" ]; then
    if python3 - "$nginx_ver" <<'PY'
import sys
v = tuple(int(x) for x in sys.argv[1].split('.')[:3])
sys.exit(0 if v >= (1, 25, 1) else 1)
PY
    then
        use_http2_on=1
    fi
fi

if [ "$use_http2_on" = 1 ]; then
    listen_block="    listen ${external_port} ssl;
    http2 on;"
else
    listen_block="    listen ${external_port} ssl http2;"
fi

# Backup previous config for rollback
conf_backup=""
if [ -f "$conf" ]; then
    conf_backup="$(mktemp)"
    cp -a "$conf" "$conf_backup"
fi

rollback() {
    echo "Nginx 启动或验证失败，正在自动回滚至原监听配置 (${cur_bind}:${cur_port}) ..." >&2
    if [ -n "$conf_backup" ] && [ -f "$conf_backup" ]; then
        mv -f "$conf_backup" "$conf"
    else
        rm -f "$conf"
    fi
    runuser -u "$account" -- "$root/classboard" set-network "$cur_bind" "$cur_port" || true
    systemctl restart classboard-relay.service || true
    if systemctl is-active --quiet nginx; then
        systemctl reload nginx || true
    fi
    die "已回滚，原服务保持运行。请运行 nginx -t 和 journalctl -u nginx -n 30 排查原因。"
}

cat > "$conf" <<EOF
# Managed by ClassBoard setup-nginx.sh
upstream classboard_backend {
    server 127.0.0.1:${internal_port};
    keepalive 64;
    keepalive_timeout 9s;
    keepalive_requests 1500;
}

server {
${listen_block}
    server_name _;

    ssl_certificate     ${root}/tls/server.pem;
    ssl_certificate_key ${root}/tls/server.pem;
    ssl_protocols       TLSv1.2 TLSv1.3;
    ssl_prefer_server_ciphers off;
    ssl_session_cache   shared:CLASSBOARD_TLS:10m;
    ssl_session_timeout 1d;
    ssl_session_tickets off;

    keepalive_timeout   65s;
    keepalive_requests  10000;
    tcp_nodelay         on;
    tcp_nopush          on;

    # Support up to 64 MB audio uploads + overhead
    client_max_body_size 68m;
    client_body_timeout  180s;

    # Compress HTML/JS/CSS/JSON without re-compressing JPEG/WAV/CBAD
    gzip on;
    gzip_min_length 512;
    gzip_comp_level 5;
    gzip_types text/plain text/css application/javascript application/json application/manifest+json;

    location ~ ^/b/[a-z0-9-]+/api/photo-ws\$ {
        proxy_pass https://classboard_backend;
        proxy_http_version 1.1;
        proxy_set_header Upgrade \$http_upgrade;
        proxy_set_header Connection "upgrade";
        proxy_set_header Host \$http_host;
        proxy_ssl_server_name on;
        proxy_ssl_name ${public_ip};
        proxy_ssl_verify off;
        proxy_read_timeout 35s;
        proxy_buffering off;
    }

    location / {
        proxy_pass https://classboard_backend;
        proxy_http_version 1.1;
        proxy_set_header Connection "";
        proxy_set_header Host \$http_host;
        proxy_set_header X-Real-IP \$remote_addr;

        # Loopback TLS to classboard-relay
        proxy_ssl_server_name on;
        proxy_ssl_name ${public_ip};
        proxy_ssl_verify off;

        # Buffer request bodies so Content-Length is always preserved; stream responses with zero delay
        proxy_request_buffering on;
        proxy_buffering off;

        proxy_connect_timeout 10s;
        proxy_send_timeout    180s;
        proxy_read_timeout    180s;
    }
}
EOF

# Validate Nginx syntax before touching running services
if ! nginx -t >/dev/null 2>&1; then
    nginx -t || true
    if [ -n "$conf_backup" ] && [ -f "$conf_backup" ]; then
        mv -f "$conf_backup" "$conf"
    else
        rm -f "$conf"
    fi
    die "Nginx 配置语法检查失败，未修改现有服务。"
fi

# 4. Switch classboard-relay to loopback internal port
if [ "$cur_bind" != "127.0.0.1" ] || [ "$cur_port" != "$internal_port" ]; then
    runuser -u "$account" -- "$root/classboard" set-network 127.0.0.1 "$internal_port" || rollback
    systemctl restart classboard-relay.service || rollback
fi

# Wait for backend on 127.0.0.1:internal_port
if ! python3 - "$public_ip" "$internal_port" <<'PY'
import http.client, socket, ssl, sys, time
ctx = ssl.create_default_context()
for _ in range(20):
    try:
        with socket.create_connection(("127.0.0.1", int(sys.argv[2])), timeout=2) as tcp:
            with ctx.wrap_socket(tcp, server_hostname=sys.argv[1]) as tls:
                tls.sendall(f"GET /health HTTP/1.1\r\nHost: {sys.argv[1]}\r\nConnection: close\r\n\r\n".encode())
                res = http.client.HTTPResponse(tls); res.begin()
                if res.status == 200 and res.read(32) == b"ClassBoard":
                    sys.exit(0)
    except (OSError, http.client.HTTPException):
        pass
    time.sleep(0.3)
sys.exit(1)
PY
then
    rollback
fi

# 5. Start or reload Nginx
systemctl enable nginx >/dev/null 2>&1 || true
if systemctl is-active --quiet nginx; then
    systemctl reload nginx || systemctl restart nginx || rollback
else
    systemctl start nginx || rollback
fi

# 6. Verify public non-standard HTTPS port via Nginx (and check HTTP/2 ALPN)
proto="$(python3 - "$public_ip" "$external_port" <<'PY'
import http.client, socket, ssl, sys, time
ctx = ssl.create_default_context()
ctx.set_alpn_protocols(["h2", "http/1.1"])
for _ in range(15):
    try:
        with socket.create_connection(("127.0.0.1", int(sys.argv[2])), timeout=3) as tcp:
            with ctx.wrap_socket(tcp, server_hostname=sys.argv[1]) as tls:
                alpn = tls.selected_alpn_protocol() or "http/1.1"
                # Re-verify health over HTTP/1.1 if h2 was negotiated
                if alpn == "h2":
                    ctx1 = ssl.create_default_context()
                    with socket.create_connection(("127.0.0.1", int(sys.argv[2])), timeout=3) as tcp1:
                        with ctx1.wrap_socket(tcp1, server_hostname=sys.argv[1]) as tls1:
                            tls1.sendall(f"GET /health HTTP/1.1\r\nHost: {sys.argv[1]}:{sys.argv[2]}\r\nConnection: close\r\n\r\n".encode())
                            res = http.client.HTTPResponse(tls1); res.begin()
                            if res.status == 200 and res.read(32) == b"ClassBoard":
                                print(alpn); sys.exit(0)
                else:
                    tls.sendall(f"GET /health HTTP/1.1\r\nHost: {sys.argv[1]}:{sys.argv[2]}\r\nConnection: close\r\n\r\n".encode())
                    res = http.client.HTTPResponse(tls); res.begin()
                    if res.status == 200 and res.read(32) == b"ClassBoard":
                        print(alpn); sys.exit(0)
    except (OSError, http.client.HTTPException):
        pass
    time.sleep(0.3)
sys.exit(1)
PY
)" || rollback

[ -n "$conf_backup" ] && rm -f "$conf_backup"

cc="$(sysctl -n net.ipv4.tcp_congestion_control 2>/dev/null || echo unknown)"
qdisc="$(sysctl -n net.core.default_qdisc 2>/dev/null || echo unknown)"
slow_start="$(sysctl -n net.ipv4.tcp_slow_start_after_idle 2>/dev/null || echo unknown)"

echo ""
echo "Nginx HTTP/2 反向代理与 BBR 网络优化已就绪！"
echo "  - 对外地址：https://${public_ip}:${external_port}/admin（原端口保持不变，各白板和教师端无需改配置）"
echo "  - 协商协议：${proto}"
echo "  - 后端地址：127.0.0.1:${internal_port}"
echo "  - TCP 拥塞控制：${cc}（队列调度：${qdisc}，tcp_slow_start_after_idle=${slow_start}）"
echo "  - 证书自动续期时 renew.sh 将自动 reload nginx"
