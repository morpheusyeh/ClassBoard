# 临时 HTTP 服务只用于域名控制验证，应用页面仍由正式 HTTPS 服务提供。
"""Serve only HTTP-01 tokens while the bundled ACME client is running."""
import os
from pathlib import Path
import re
import subprocess
import ssl
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer
from socketserver import ThreadingMixIn


class Challenges(BaseHTTPRequestHandler):
    def do_GET(self):
        match = re.fullmatch(r"/\.well-known/acme-challenge/([A-Za-z0-9_-]+)", self.path)
        if match is None:
            self.send_error(404)
            return
        path = self.server.webroot / ".well-known" / "acme-challenge" / match.group(1)
        try:
            content = path.read_bytes()
        except OSError:
            self.send_error(404)
            return
        self.send_response(200)
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Content-Length", str(len(content)))
        self.end_headers()
        self.wfile.write(content)

    def log_message(self, *args):
        pass


class Listener(ThreadingMixIn, HTTPServer):
    daemon_threads = True

    def get_request(self):
        connection, peer = super().get_request()
        connection.settimeout(5)
        return connection, peer


def main():
    root = Path(__file__).resolve().parent
    state = root / "state"
    ip = (state / "public-ip").read_text().strip()
    home = state / "acme-quick"
    web = home / "http"
    web.mkdir(mode=0o700, parents=True, exist_ok=True)
    staging = home / "publish"
    staging.mkdir(mode=0o700, exist_ok=True)
    cmd = ["sh", str(root / "vendor/acme/acme.sh"), "--home", str(home),
           "--server", "letsencrypt", "--no-color"]
    def run_acme(args):
        # This is a non-interactive system service with explicit private ACME home.
        with subprocess.Popen(cmd + args, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                              stderr=subprocess.STDOUT) as process:
            import sys
            for line in process.stdout:
                sys.stdout.buffer.write(line)
                sys.stdout.buffer.flush()
            return process.wait()

    chain = staging / "fullchain.pem"
    # A ready staged pair can be published again after an interrupted install.
    valid = chain.is_file() and (staging / "privkey.pem").is_file() and subprocess.call(
        ["openssl", "x509", "-in", str(chain), "-noout", "-checkend", "259200"],
        stdout=subprocess.DEVNULL) == 0
    if valid:
        try:
            ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER).load_cert_chain(str(chain), str(staging / "privkey.pem"))
        except (ssl.SSLError, OSError):
            valid = False
    if not valid:
        try:
            http = Listener(("0.0.0.0", 80), Challenges)
        except OSError as err:
            raise SystemExit("无法监听证书验证端口 TCP 80，请检查端口占用或权限：" + str(err))
        http.webroot = web
        threading.Thread(target=http.serve_forever, daemon=True).start()
        try:
            email = (home / "email").read_text().strip()
            rc = run_acme(["--issue", "-d", ip, "--webroot", str(web),
                                 "--accountemail", email, "--certificate-profile", "shortlived",
                                 "--keylength", "ec-256", "--days", "3"])
            if rc not in (0, 2):  # acme.sh uses 2 when renewal is not yet due.
                raise SystemExit(rc)
        finally:
            http.shutdown()
            http.server_close()
        rc = run_acme(["--install-cert", "-d", ip, "--ecc",
                              "--fullchain-file", str(chain), "--key-file", str(staging / "privkey.pem")])
        if rc:
            raise SystemExit(rc)
    from publish_cert import publish
    publish(staging, root / "tls/server.pem")


if __name__ == "__main__":
    os.umask(0o077)
    main()
