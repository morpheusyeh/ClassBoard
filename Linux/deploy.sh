#!/bin/bash
# 首次安装与已有学校升级共用入口。部署代码时保留数据库、网络配置和证书目录。
set -euo pipefail
umask 022

root=/opt/classboard-relay
account=classboard-relay
source_dir="$(cd "$(dirname "$0")" && pwd -P)"
die() { echo "$1" >&2; exit 1; }
[ "$(id -u)" = 0 ] || die '请用 sudo bash 运行安装程序。'
if [ "$#" -eq 0 ]; then
    read -rp '服务器的公网 IPv4（可带端口）：' entered
    read -ra fields <<< "$entered"
    set -- "${fields[@]}"
fi
for tool in python3 systemctl flock getent groupadd useradd install runuser; do
    command -v "$tool" >/dev/null || die "缺少所需命令：$tool"
done
python3 -c 'import sys; sys.exit(0 if sys.version_info >= (3,6) else 1)' || die '安装检查需要系统 Python 3.6 或以上。'
network=$(python3 -IB "$source_dir/install_address.py" "$@") || exit 1
read -r ip bind_ip port <<< "$network"
echo "公网地址 $ip，监听 $bind_ip，HTTPS 端口 $port。"
[ -d /run/systemd/system ] || die '本安装脚本需要正在运行的 systemd。'
if [ -e "$root" ] && [ ! -f "$root/.classboard-install" ]; then
    die '安装目录已被其他文件占用，请先核对 /opt/classboard-relay。'
fi
if [ -s "$root/state/public-ip" ] && [ "$(cat "$root/state/public-ip")" != "$ip" ]; then
    die '现有安装使用另一个公网 IP，请先核对输入。'
fi
native_running=0
if systemctl is-active --quiet classboard-relay.service; then
    [ -f "$root/.classboard-native" ] || die '已有同名系统服务，请先核对。'
    native_running=1
fi
if ! getent group "$account" >/dev/null; then groupadd --system "$account"; fi
if ! id "$account" >/dev/null 2>&1; then
    useradd --system --no-create-home --home-dir "$root" --shell /usr/sbin/nologin --gid "$account" "$account"
else
    [ "$(id -u "$account")" != 0 ] && [ "$(id -gn "$account")" = "$account" ] && \
      [ "$(getent passwd "$account" | cut -d: -f6)" = "$root" ] || die '同名账户不属于此服务。'
fi
install -d -m 0755 "$root"
touch "$root/.classboard-install" "$root/.classboard-native"
install -d -m 0710 -g "$account" "$root/state"
install -d -m 0750 -g "$account" "$root/state/boards" "$root/tls"
install -d -m 0700 "$root/exports" "$root/state/acme-native" "$root/state/acme-work" "$root/state/acme-logs"
exec 9>"$root/state/native-admin.lock"
flock 9
printf '%s\n' "$ip" > "$root/state/public-ip"
# Retain existing keys and give the service group read access to them.
find "$root/state/boards" -maxdepth 1 -type f -name '*.key' -exec chgrp "$account" {} + -exec chmod 0640 {} +
cd "$root"
install -d -o "$account" -g "$account" -m 0700 "$root/state/db"
arch=$(uname -m)
prebuilt="$source_dir/bin/classboard-$arch"
use_prebuilt=0
if [ -f "$prebuilt" ]; then
    chmod 0755 "$prebuilt" 2>/dev/null || true
    rc=0; "$prebuilt" >/dev/null 2>&1 || rc=$?
    if [ "$rc" -ne 126 ] && [ "$rc" -ne 127 ]; then
        use_prebuilt=1
    else
        echo "预编译程序 $prebuilt 与当前系统运行库不兼容，尝试从源码编译。" >&2
    fi
fi
if [ "$use_prebuilt" = 1 ]; then
    executable="$prebuilt"
elif [ "$source_dir" = "$root" ] && [ -x "$root/classboard" ]; then
    executable="$root/classboard"
else
    for tool in make cc; do command -v "$tool" >/dev/null || die "未提供兼容的 $arch 预编译版；源码构建需要 $tool。"; done
    build_dir=$(mktemp -d)
    trap 'rm -rf "$build_dir"' EXIT
    cp "$source_dir"/native/{Makefile,board.h,release.h,main.c,storage.c,relay.c,routes.c,calls.c} "$build_dir/"
    make -C "$build_dir" classboard
    executable="$build_dir/classboard"
fi
if [ "$source_dir" != "$root" ]; then
    install -d -m 0755 "$root/native"
    install -m 0644 "$source_dir"/native/{Makefile,board.h,release.h,main.c,storage.c,relay.c,routes.c,calls.c} "$root/native/"
    install -d -m 0755 "$root/vendor/acme"
    install -m 0644 "$source_dir"/vendor/acme/{acme.sh,LICENSE.md} "$root/vendor/acme/"
    for file in install_address.py quick-cert.py admin.html phone.html teacher.html call.html downloads.html pcm.js android.webmanifest android-worker.js android-192.png android-512.png requirements.txt publish_cert.py renew.sh deploy.sh setup-turn.sh setup-nginx.sh \
                classboard-relay.service classboard-renew.service classboard-renew.timer \
                classboard-auto-update classboard-auto-update.service classboard-auto-update.timer \
                classboard-bark classboard-bark.service classboard-bark.timer; do
        install -m 0644 "$source_dir/$file" "$root/$file"
    done
fi
# Install by rename so an already running process keeps its own executable.
install -m 0755 "$executable" "$root/classboard.new"
mv -f "$root/classboard.new" "$root/classboard"
# Preflight before persisting the first network configuration or requesting a certificate.
effective_bind=$bind_ip
effective_port=$port
if saved_network=$(runuser -u "$account" -- ./classboard show-network 2>/dev/null); then
    read -r effective_bind effective_port saved_public <<< "$saved_network"
fi
python3 - "$effective_bind" "$effective_port" "$native_running" <<'CHECK'
import socket,sys
if sys.argv[3]=="0":
    with socket.socket() as s:
        s.setsockopt(socket.SOL_SOCKET,socket.SO_REUSEADDR,1)
        try:
            s.bind((sys.argv[1],int(sys.argv[2]))); s.listen(1)
        except OSError as error:
            import errno
            if error.errno == errno.EADDRINUSE:
                sys.exit("HTTPS 端口 {} 已被其他程序占用。可使用 ss -ltnp 检查。".format(sys.argv[2]))
            if error.errno == errno.EADDRNOTAVAIL:
                sys.exit("监听地址 {} 不在本机网卡上；云主机一般可填 0.0.0.0。".format(sys.argv[1]))
            raise
CHECK
# Existing Certbot installations retain their account, certificate and renewal state.
if [ -x venv/bin/certbot ] && [ -s state/acme-native/live/classboard/fullchain.pem ] && [ ! -f state/acme-quick/email ]; then
    ./venv/bin/python -IB publish_cert.py
else
    for tool in openssl curl; do command -v "$tool" >/dev/null || die "证书申请需要 $tool。"; done
    install -d -m 0700 state/acme-quick
    if [ ! -s state/acme-quick/email ]; then
        echo '本次使用 Let’s Encrypt 签发 IP 证书。服务协议 https://letsencrypt.org/repository/'
        read -rp '同意协议并申请时，请填写证书通知邮箱（回车取消）：' email
        [ -n "$email" ] || die '已取消证书申请。'
        (umask 077; printf '%s\n' "$email" > state/acme-quick/email)
    fi
    python3 -EBs quick-cert.py
fi
runuser -u "$account" -- ./classboard init "$ip" "$bind_ip" "$port"
# Keep the device keys generated by earlier versions. Phones use named accounts.
shopt -s nullglob
for key in state/boards/*.key; do
    slug=${key##*/}; runuser -u "$account" -- ./classboard import-room "${slug%.key}" "$key"
done
read -r effective_bind effective_port public_ip < <(runuser -u "$account" -- ./classboard show-network)


for unit in classboard-relay.service classboard-renew.service classboard-renew.timer; do
    install -m 0644 "$unit" "/etc/systemd/system/$unit"
done
install -D -m 0755 "$source_dir/classboard-update" /usr/local/sbin/classboard-update
install -m 0755 /usr/local/sbin/classboard-update "$root/classboard-update"
install -D -m 0755 "$source_dir/classboard-auto-update" /usr/local/sbin/classboard-auto-update
install -D -m 0755 "$source_dir/classboard-bark" /usr/local/sbin/classboard-bark
for unit in classboard-auto-update.service classboard-auto-update.timer classboard-bark.service classboard-bark.timer; do
    install -m 0644 "$source_dir/$unit" "/etc/systemd/system/$unit"
done
systemctl daemon-reload
systemctl enable --now classboard-relay.service
if [ "$native_running" = 1 ]; then
    systemctl restart classboard-relay.service
fi
systemctl enable --now classboard-renew.timer

# Verify the local listener against the public IP SAN without requiring hairpin NAT.
python3 - "$ip" "$effective_bind" "$effective_port" <<'PY'
import http.client,socket,ssl,sys,time
ctx=ssl.create_default_context()
for _ in range(20):
    try:
        with socket.create_connection(("127.0.0.1" if sys.argv[2]=="0.0.0.0" else sys.argv[2],int(sys.argv[3])),timeout=3) as tcp:
            with ctx.wrap_socket(tcp,server_hostname=sys.argv[1]) as tls:
                tls.sendall(f"GET /health HTTP/1.1\r\nHost: {sys.argv[1]}\r\nConnection: close\r\n\r\n".encode())
                res=http.client.HTTPResponse(tls);res.begin()
                if res.status==200 and res.read(32)==b"ClassBoard":
                    print("HTTPS 服务与证书已通过本机检查。");break
    except (OSError,http.client.HTTPException): pass
    time.sleep(.5)
else:
    sys.exit("服务或证书检查失败。请运行 sudo journalctl -u classboard-relay.service -n 40 查看原因。")
PY
echo "浏览器管理后台 https://$public_ip:$effective_port/admin"

/usr/local/sbin/classboard-auto-update --baseline
systemctl enable --now classboard-auto-update.timer
if [ -f /etc/systemd/system/classboard-push.timer ]; then
    systemctl disable --now classboard-push.timer
    systemctl stop classboard-push.service
fi
systemctl enable --now classboard-bark.timer
