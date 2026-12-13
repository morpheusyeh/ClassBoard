# 发布前先验证证书链和私钥能一起加载，避免服务重新加载到不配对的文件。
"""Validate and atomically publish the current Certbot chain and private key."""
import os
import ssl
import tempfile
from pathlib import Path


def publish(source, destination):
    # The combined file lets a reload see one matched certificate and key.
    contents = (source / "fullchain.pem").read_bytes().rstrip() + b"\n" + (source / "privkey.pem").read_bytes()
    if destination.exists() and destination.read_bytes() == contents:
        return
    fd, tmp = tempfile.mkstemp(prefix=".new-", dir=destination.parent)
    try:
        with os.fdopen(fd, "wb") as f:
            f.write(contents)
            f.flush()
            os.fsync(f.fileno())
        ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER).load_cert_chain(tmp)
        os.chown(tmp, -1, destination.parent.stat().st_gid)
        os.chmod(tmp, 0o640)
        os.replace(tmp, destination)
    finally:
        try:
            os.unlink(tmp)
        except FileNotFoundError:
            pass


if __name__ == "__main__":
    root = Path(__file__).resolve().parent
    publish(root / "state/acme-native/live/classboard", root / "tls/server.pem")
