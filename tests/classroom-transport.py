# 测试仅使用临时数据库和本地 TLS 服务。模拟白板延迟确认，可重现讲话与拖图交错到达的情况。
"""Integration checks for classroom messaging, speech, photo movement and transfers.

Build Linux/native/classboard first, then run this script with Python 3.
The simulated device uses the normal HTTPS registration, poll and ack endpoints.
"""
import base64
import hashlib
import http.client
import os
import re
import sqlite3
import socket
import ssl
import struct
import subprocess
import tempfile
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from urllib.parse import urlencode


def frame(writer, opcode, payload):
    mask = os.urandom(4)
    data = bytes(value ^ mask[index % 4] for index, value in enumerate(payload))
    writer.sendall(bytes((128 | opcode, 128 | len(payload))) + mask + data)


def receive(reader):
    header = reader.read(2)
    assert len(header) == 2 and header[1] < 126
    return header[0] & 15, reader.read(header[1])


def test(root, directory):
    exe = root / "Linux/native/classboard"
    (directory / "state/db").mkdir(parents=True)
    (directory / "tls").mkdir()
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        port = listener.getsockname()[1]
    address = f"127.0.0.1:{port}"
    init = subprocess.check_output([exe, "init", "127.0.0.1", "127.0.0.1", str(port)], cwd=directory)
    password = re.search(rb"[0-9a-f]{32}", init).group().decode()
    subprocess.run(["openssl", "req", "-new", "-x509", "-newkey", "rsa:2048", "-nodes",
                    "-days", "1", "-subj", "/CN=127.0.0.1", "-addext", "subjectAltName=IP:127.0.0.1",
                    "-keyout", "key", "-out", "cert"], cwd=directory, check=True,
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    (directory / "tls/server.pem").write_bytes((directory / "key").read_bytes() + (directory / "cert").read_bytes())
    context = ssl.create_default_context(cafile=str(directory / "cert"))

    def post(path, body=b"", **headers):
        connection = http.client.HTTPSConnection("127.0.0.1", port, context=context, timeout=10)
        try:
            connection.request("POST", path, body, headers)
            reply = connection.getresponse()
            return reply.status, reply.read(), reply.getheader("Set-Cookie")
        finally:
            connection.close()

    admin = {"X-ClassBoard-Admin": "1", "Content-Type": "application/x-www-form-urlencoded"}

    def form(path, **fields):
        return post(path, urlencode(fields).encode(), **admin)

    def board(action, body=b""):
        return post("/b/c1/board/" + action, body, **device)[:2]

    def upgrade(token, browser=False):
        raw = socket.create_connection(("127.0.0.1", port), timeout=5)
        secure = context.wrap_socket(raw, server_hostname="127.0.0.1")
        reader = secure.makefile("rb")
        key = base64.b64encode(os.urandom(16)).decode()
        authorization = (f"Origin: https://{address}\r\nSec-WebSocket-Protocol: cb-photo-v1, {token}"
                         if browser else f"X-Board-Key: {token}")
        secure.sendall((f"GET /b/c1/api/photo-ws HTTP/1.1\r\nHost: {address}\r\n"
                        f"Connection: keep-alive, Upgrade\r\nUpgrade: websocket\r\n"
                        f"Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: {key}\r\n"
                        f"{authorization}\r\n\r\n").encode())
        status = int(reader.readline().split()[1])
        headers = {}
        for line in iter(reader.readline, b"\r\n"):
            name, value = line.strip().split(b":", 1)
            headers[name.lower()] = value.strip()
        if status == 101:
            digest = hashlib.sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()
            assert headers[b"sec-websocket-accept"] == base64.b64encode(digest)
            assert headers.get(b"sec-websocket-protocol") == (b"cb-photo-v1" if browser else None)
            assert receive(reader) == (1, b"photo1")
        return status, secure, reader

    database = directory / "state/db/classboard.db"
    # Exercise upgrades from pre-receipt schemas as well as fresh initialization.
    with sqlite3.connect(database) as db:
        db.execute("DROP TRIGGER IF EXISTS bump_reads")
        db.execute("DROP TABLE IF EXISTS reply_reads")
        db.execute("DROP INDEX IF EXISTS chat_sent_time")
        db.execute("ALTER TABLE teacher_replies DROP COLUMN mode")
        db.execute("ALTER TABLE teacher_replies DROP COLUMN read_at")
    with subprocess.Popen([exe, "serve"], cwd=directory, stdout=subprocess.DEVNULL,
                          stderr=subprocess.DEVNULL) as server:
        try:
            for _ in range(50):
                try:
                    status, _, cookie = form("/admin/login", user="admin", password=password)
                    break
                except OSError:
                    time.sleep(0.1)
            else:
                raise AssertionError("test server did not start")
            assert status == 200
            # 服务实际监听期间也能生成一致快照，但禁止直接恢复。
            subprocess.run([exe, "backup-db", "online"], cwd=directory, check=True, stdout=subprocess.DEVNULL)
            assert subprocess.run([exe, "restore-db", "online", "rescue"], cwd=directory,
                                  stderr=subprocess.DEVNULL).returncode == 1
            # 健康摘要仅供已登录管理员查询。检查字段可解析且磁盘及队列采样成功。
            assert form("/admin/runtime")[0] == 401
            admin["Cookie"] = cookie.split(";", 1)[0]
            code, metrics, _ = form("/admin/runtime")
            assert code == 200 and len(metrics.split()) == 10 and min(map(int, metrics.split())) >= 0
            for room in ("c1", "other"):
                assert form("/admin/create-room", id=room, label=room)[0] == 200
            for name, room in (("teacher", "c1"), ("otherteacher", "other")):
                assert form("/admin/create-user", user=name, password="teacher-fixture",
                            rooms=room, enabled="1")[0] == 200

            def login(name):
                status, value, _ = post("/account/login", urlencode({"user": name, "password": "teacher-fixture"}).encode(),
                                        **{"X-Board-Client": "1", "Content-Type": "application/x-www-form-urlencoded"})
                assert status == 200
                return value.decode()

            token, unrelated = login("teacher"), login("otherteacher")
            board_key = re.search(rb"BoardKey=([0-9a-f]{64})", form("/admin/ini", id="c1")[1]).group(1).decode()
            device = {"X-Device-Key": board_key, "X-Board-Features": "plan1"}
            status, lease = board("connect", b"0" * 32 + b"|12345678")
            assert status == 200
            device["X-Device-Session"] = lease.decode()
            assert board("poll", b"photo|42")[0] == 204
            account = {"X-Board-Client": "1", "X-Board-Key": token}
            # 即时开关独立于跨午夜时段，全关后恢复旧客户端的三段响应。
            quiet_path = "/b/c1/api/quiet"
            for command, expected in [(b"1320|360|480", b"1320|360|480"),
                                      (b"now", b"1320|360|480|1"),
                                      (b"60|120|0", b"60|120|0|1"),
                                      (b"now|0", b"60|120|0"),
                                      (b"now", b"60|120|0|1"),
                                      (b"0|0|0", b"0|0|0")]:
                assert post(quiet_path, command, **account)[0] == 200
                assert post(quiet_path, **account)[1] == expected
            assert post("/b/c1/api/plan", b"lan1", **dict(account, **{"X-Board-Key": unrelated}))[0] == 403
            # Multi-room notification checks return only visible IDs, never bodies.
            assert form("/admin/create-user", user="both", password="teacher-fixture",
                        rooms="c1,other", enabled="1")[0] == 200
            both = {**account, "X-Board-Key": login("both")}
            heads = "/account/inbox-heads"
            assert post(heads)[0] == 403
            assert post(heads, b"unexpected", **account)[0] == 400
            assert post(heads, **both)[:2] == (200, b"c1\t0\nother\t0\n")
            # Keep classroom history independent from the teacher's view.
            def api(action, body=b""):
                return post("/b/c1/api/" + action, body, **account)[:2]

            assert board("event", b"a" * 32 + b"\nfirst")[0] == 200
            source = api("inbox")[1].split(b"\t")[0]
            assert api("reply", source + b"\n" + b"b" * 32 + b"\nreply")[0] == 200
            sent = api("replyhistory")[1].split(b"\t")[0]
            cursor = source + b":" + sent
            assert api("chatclear", b"-1:0")[0] == 400
            assert post("/b/c1/api/chatclear", cursor, **{**account, "X-Board-Key": unrelated})[0] == 403
            assert board("event", b"c" * 32 + b"\nlater")[0] == 200
            assert api("chatclear", cursor) == (200, b"cleared")
            assert api("chatclear", b"0:0") == (200, b"cleared")
            assert api("replyhistory") == (200, b"")
            assert b"first" not in api("inbox")[1] and b"later" in api("inbox")[1]
            assert b"first" in board("conversation")[1] and b"reply" in board("conversation")[1]
            assert board("chatclear", cursor) == (200, b"cleared")
            assert b"first" not in board("conversation")[1] and b"later" in board("conversation")[1]
            assert board("replies") == (200, b"")

            latest = api("inbox")[1].split(b"\t")[0]
            assert post(heads, **account)[1] == b"c1\t" + latest + b"\n"
            assert api("inboxdelete", latest)[0] == 200
            assert post(heads, **account)[1] == b"c1\t0\n"
            assert post(heads, **both)[1] == b"c1\t" + latest + b"\nother\t0\n"
            assert post(heads, **{**account, "X-Board-Key": unrelated})[1] == b"other\t0\n"
            assert board("event", b"d" * 32 + b"\nnew")[0] == 200
            assert post(heads, **account)[1] == b"c1\t" + api("inbox")[1].split(b"\t")[0] + b"\n"

            assert api("filebegin", b"536870913\nlarge.mp4")[0] == 400
            code, transfer = api("filebegin", b"536870912\nlarge.mp4")
            assert code == 200 and api("filecancel", transfer)[0] == 200
            with ThreadPoolExecutor() as pool:
                offer = pool.submit(post, "/b/c1/api/plan", b"lan1", **account)
                code, job = board("poll", b"photo|42")
                header, data = job.split(b"\n", 1)
                assert code == 200 and data == b"lan1" and header.split(b"|")[1] == b"plan"
                signed_offer = b"L1|" + b"1" * 32 + b"|" + b"2" * 64 + b"|192.168.1.20"
                assert board("ack", header.split(b"|")[0] + b"|200|" + signed_offer)[0] == 200
                assert offer.result()[:2] == (200, signed_offer)

            def reply_to_upload(path, packet, result, code=200, kind=b"plan"):
                with ThreadPoolExecutor() as pool:
                    pending = pool.submit(post, "/b/c1/api/" + path, packet, **account)
                    status, job = board("poll", b"photo|42")
                    header, data = job.split(b"\n", 1)
                    assert status == 200 and header.split(b"|")[1] == kind
                    assert data == (b"upload1" if path == "uploadfeatures" else packet)
                    ack = header.split(b"|")[0] + f"|{code}|".encode() + result
                    assert board("ack", ack)[0] == 200
                    assert pending.result()[:2] == (code, result)

            # 模拟白板暂时不轮询，旧输入必须先过期，恢复后只取新的预览请求。
            start = time.monotonic()
            assert api("scene", b"M-test")[:2] == (503, b"expired")
            assert time.monotonic() - start < 5
            # 模拟白板拒绝一次点击，再成功确认。坐标含零字节，回执必须与预览请求分开。
            click = b"ML" + struct.pack("<HH", 32768, 32768)
            reply_to_upload("scene", click, b"input-blocked", code=503, kind=b"scene")
            with ThreadPoolExecutor() as pool:
                sent = pool.submit(post, "/b/c1/api/scene", click, **account)
                status, job = board("poll", b"photo|42")
                header, body = job.split(b"\n", 1)
                assert status == 200 and body == click and header.split(b"|")[1] == b"scene"
                assert board("ack", header.split(b"|")[0] + b"|200|photo|42")[0] == 200
                code, state = sent.result()[:2]
                assert code == 200 and state.startswith(b"photo|") and state[6:].isdigit()
            # 两种清晰度的局部帧必须按二进制转发，坐标中的零字节不能截断响应。
            for level in (b"4", b"5"):
                reply_to_upload("plan", b"hdframe"+level+b"|01234567",
                                b"F3|1234abcd|D1"+struct.pack("<4H",0,64,1920,1080)+b"\xff\xd8\x00\xff\xd9")
            reply_to_upload("uploadfeatures", b"", b"B1|upload1")
            reply_to_upload("plan", b"receipts2|20", b"H2|0\n20|test\n")
            reply_to_upload("plan", b"clearlogs|21", b"B1|1")
            session_id = os.urandom(16)
            begin = b"UBP" + session_id + struct.pack("<II", 6, 0)
            chunk = b"UDP" + session_id + struct.pack("<II", 6, 0) + b"abc"
            final = b"UDP" + session_id + struct.pack("<II", 6, 3) + b"def"
            assert post("/b/c1/api/scene", chunk, **dict(account, **{"X-Board-Key": unrelated}))[0] == 403
            reply_to_upload("scene", begin, b"U1|0", kind=b"scene")
            reply_to_upload("scene", chunk, b"U1|3", kind=b"scene")
            reply_to_upload("scene", chunk, b"U1|3", kind=b"scene")
            reply_to_upload("scene", final, b"U2|6", kind=b"scene")
            reply_to_upload("scene", final, b"U2|6", kind=b"scene")
            reply_to_upload("scene", final, b"upload-expired", code=409, kind=b"scene")

            # Simulate an in-flight job by delaying its acknowledgment. The other
            # stream must stay queued in either order, without relaxing stale revisions.
            move = struct.pack("<Bhh", ord("P"), 12, -34)
            voice = b"C" + b"1" * 16 + bytes(640)
            for first, second in [(move, voice), (voice, move), (b"+", b"E" + b"1" * 16)]:
                with ThreadPoolExecutor() as pool:
                    pending = []
                    for packet in (first, second):
                        rev = api("status")[1].split(b"|")[1].decode()
                        future = pool.submit(post, "/b/c1/api/scene", packet,
                                             **{**account, "X-Board-Revision": rev})
                        code, job = board("poll", b"photo|42")
                        assert code == 200 and job.split(b"\n", 1)[1] == packet
                        pending.append((future, job.split(b"|")[0]))
                    for future, job_id in pending:
                        assert board("ack", job_id + b"|200|photo|42")[0] == 200
                        assert future.result()[0] == 200

            for credential, browser in ((unrelated, False), (unrelated, True), (token, False), (token, True)):
                status, secure, reader = upgrade(credential, browser)
                with secure, reader:
                    if credential == unrelated:
                        assert status == 403
                        continue
                    assert status == 101
                    frame(secure, 9, b"ping")
                    assert receive(reader) == (10, b"ping")
                    revision = int(post("/b/c1/api/status", **account)[1].split(b"|")[1])
                    movement = struct.pack("<Bhh", ord("P"), 121, -212)
                    frame(secure, 2, struct.pack(">I", revision) + movement)
                    code, job = board("poll", b"photo|42")
                    header, data = job.split(b"\n", 1)
                    assert code == 200 and data == movement
                    assert header.split(b"|")[1:3] == [b"scene", b"42"]
                    assert board("ack", header.split(b"|")[0] + b"|200|photo|42")[0] == 200
                    opcode, reply = receive(reader)
                    assert opcode == 1 and reply.startswith(b"200|photo|")
                    frame(secure, 2, struct.pack(">I", revision) + movement)
                    assert receive(reader) == (1, b"409|changed")
                    frame(secure, 2, struct.pack(">I", revision) + b"M" + movement[1:])
                    assert receive(reader)[0] == 8
                    assert board("poll", b"photo|42")[0] == 204
            # Cross all legacy retention limits, including many events in one second.
            for i in range(211):
                event = ("%032x" % (i + 1)).encode()
                assert board("event", event + b"\nmsg")[0] == 200
            source = api("inbox")[1].split(b"\t")[0]
            for i in range(211):
                nonce = ("%032x" % (i + 1)).encode()
                assert api("reply", source + b"\n" + nonce + b"\nanswer")[0] == 200
            for i in range(14):
                image = ("%032x" % (i + 500)).encode() + b"\nphoto\n\x89PNG\r\n\x1a\n"
                assert board("eventimage", image)[0] == 200

            def pages(action, body):
                headers = dict(account)
                rows = []
                while True:
                    status, raw, _ = post("/b/c1/api/" + action, body, **headers)
                    assert status == 200
                    if not raw:
                        break
                    block = [line.split(b"\t") for line in raw.splitlines()]
                    assert not rows or int(block[0][0]) < int(rows[-1][0])
                    rows.extend(block)
                    headers["X-Board-Revision"] = rows[-1][0].decode()
                return rows

            incoming = pages("inbox", b"images")
            replies = pages("replyhistory", b"read")
            assert len(incoming) == 226 and sum(row[-1] == b"image" for row in incoming) == 14
            assert len(replies) == 211 and all(row[4] == b"0" for row in replies)
            query, seen = b"P", set()
            while True:
                status, feed = board("conversation", query)
                assert status == 200
                head, *lines = feed.splitlines()
                assert head == incoming[0][0] + b":" + replies[0][0]
                if not lines:
                    break
                for line in lines:
                    side, seq, stamp, _, _ = line.split(b"\t")
                    assert (side, seq) not in seen
                    seen.add((side, seq))
                side, seq, stamp, _, _ = lines[0].split(b"\t")
                query = b"P" + b":".join([stamp, side, seq])
            assert len(seen) == len(incoming) + len(replies) + 1, len(seen)
            stamp = api("replyhistory", b"stamp")[1]
            assert board("replyread", replies[-1][0])[0] == 200
            changed = api("replyhistory", b"stamp")[1]
            assert changed != stamp
            assert board("replyread", replies[-1][0])[0] == 200
            assert api("replyhistory", b"stamp")[1] == changed
            assert board("chatclear", head)[0] == 200
            assert api("chatclear", head)[0] == 200
            assert board("conversation")[1] == api("inbox")[1] == b""
            assert post("/b/c1/api/inbox", **both)[1]
            assert post("/b/c1/api/chatclear", head, **both)[0] == 200
            with sqlite3.connect(database) as db:
                for table in ("inbox", "teacher_replies", "inbox_images"):
                    assert db.execute(f"SELECT count(*) FROM {table}").fetchone() == (0,)
            assert board("event", b"f" * 32 + b"\nfresh")[0] == 200
            assert b"fresh" in api("inbox")[1]
            # 可选耐久测试仅访问本脚本启动的回环 TLS 实例，不消耗学校带宽。
            duration = int(os.environ.get('CLASSBOARD_SOAK', '0'))
            if duration > 0:
                # 100 个授权班级、每班 1000 条历史。轮询时同时检查摘要和对应班级最新记录。
                with sqlite3.connect(database) as fixture:
                    for number in range(100):
                        room = f"load{number}"
                        fixture.execute("INSERT INTO rooms VALUES(?,?,?)", (room, room, "a"*64))
                        for uid in ("teacher","both"):
                            fixture.execute("INSERT INTO grants(uid,room) VALUES(?,?)", (uid,room))
                        fixture.executemany("INSERT INTO inbox(room,event,body,created) VALUES(?,?,?,?)",
                                            ((room, f"{n:032x}", f"{room}-{n}", n) for n in range(1000)))
                started = time.monotonic()
                def watch(headers):
                    count = 0
                    while time.monotonic() - started < duration:
                        status, summary, _ = post(heads, **headers)
                        assert status == 200 and len(summary.splitlines()) == (101 if headers == account else 102)
                        room = f"load{count%100}"
                        code, rows, _ = post(f'/b/{room}/api/inbox', **headers)
                        assert code == 200 and len(rows.splitlines()) == 30 and f"{room}-999".encode() in rows
                        count += 1
                        time.sleep(0.2)
                    return count

                with ThreadPoolExecutor(max_workers=8) as pool:
                    polls = [pool.submit(watch, h) for h in [account, both]*4]
                    size = 512 * 1024 * 1024
                    code, transfer = api('filebegin', str(size).encode()+b'\nrelay.bin')
                    assert code == 200
                    sent, received = hashlib.sha256(), hashlib.sha256()
                    for offset in range(0, size, 1048576):
                        block = offset.to_bytes(4, 'big') * 262144
                        sent.update(block)
                        headers = {**account, 'X-Board-Revision': str(offset)}
                        assert post('/b/c1/api/filechunk', transfer+block, **headers)[0] == 200
                    assert api('filefinish', transfer)[0] == 200
                    assert board('fileoffer')[1].startswith(transfer)
                    for offset in range(0, size, 1048576):
                        headers = {**device, 'X-Board-Revision': str(offset)}
                        code, block, _ = post('/b/c1/board/fileget', transfer, **headers)
                        assert code == 200 and len(block)==1048576
                        received.update(block)
                    assert sent.digest()==received.digest()
                    assert board('fileack',transfer+b'1')[0]==200
                    print('PASS: 512 MiB SHA-256 verified', flush=True)
                    print('PASS: 8 concurrent clients,', sum(f.result() for f in polls), 'cycles in', duration, 's')
        finally:
            server.terminate()


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as scratch:
        test(Path(__file__).resolve().parents[1], Path(scratch))
    print("PASS: retention, pagination, shared cleanup, inbox heads, simultaneous voice and photo, conversation visibility, file limits, LAN grant room scope, resumable upload relay, native/browser WSS and photo movement")
