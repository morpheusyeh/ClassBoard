# 公网地址写入访问链接，本地监听地址用于绑定网卡。经过地址转换时两者可以不同。
"""Parse the public address separately from the local address used for bind()."""
import ipaddress
import re
import sys
from urllib.parse import urlsplit


def parse(args):
    if not 1 <= len(args) <= 3:
        raise ValueError("用法：公网IPv4 [HTTPS端口]，或 公网IPv4 监听IPv4 HTTPS端口。")
    public = args[0].strip()
    url = urlsplit(public if "://" in public else "//" + public)
    if (url.scheme not in ("", "https") or url.username is not None or url.password is not None
            or url.path not in ("", "/") or url.query or url.fragment or not url.hostname):
        raise ValueError("公网地址请填 IPv4，可带 https:// 和端口，请勿附带 /admin 等路径。")
    try:
        address = ipaddress.IPv4Address(url.hostname)
    except ValueError:
        raise ValueError("公网 IPv4 格式有误：“{}”。请填写服务器的数字 IPv4。".format(url.hostname))
    if not address.is_global or address.is_multicast or address.is_reserved:
        raise ValueError("“{}”不是可用于公网证书的 IPv4，请填云服务器控制台显示的公网 IPv4。".format(address))
    try:
        address_port = url.port
    except ValueError:
        raise ValueError("公网地址中冒号后的端口无效，请填写 1 至 65535 的数字。")
    bind, port = "0.0.0.0", None
    if len(args) == 2 and re.fullmatch(r"[0-9]+", args[1].strip()):
        port = args[1].strip()
    elif len(args) >= 2:
        bind = args[1].strip()
        if len(args) == 3:
            port = args[2].strip()
    try:
        ipaddress.IPv4Address(bind)
    except ValueError:
        raise ValueError("本机监听 IPv4 无效：“{}”。要监听所有网卡请填 0.0.0.0。".format(bind))
    if port is not None:
        if not re.fullmatch(r"[0-9]{1,5}", port):
            raise ValueError("HTTPS 端口无效：“{}”。请输入纯数字，例如 8443。".format(port))
        port = int(port)
        if address_port is not None and port != address_port:
            raise ValueError("公网地址中的端口 {} 与单独填写的端口 {} 不一致。".format(address_port, port))
    else:
        port = address_port if address_port is not None else 443
    if not 1 <= port <= 65535:
        raise ValueError("HTTPS 端口 {} 超出 1 至 65535 范围。".format(port))
    if port == 80:
        raise ValueError("TCP 80 用于证书验证，HTTPS 服务请选 443 或 8443 等其他端口。")
    return address, bind, port


if __name__ == "__main__":
    try:
        print(*parse(sys.argv[1:]))
    except ValueError as error:
        sys.exit(str(error))
