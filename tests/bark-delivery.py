"""使用临时队列和模拟投递检查跨教师并行、同教师保序与失败重试，不连接 Bark。"""
import os
from pathlib import Path
import runpy
import sqlite3
from tempfile import TemporaryDirectory
from threading import Barrier

main = runpy.run_path(str(Path(__file__).resolve().parents[1] / "Linux/classboard-bark"))["main"]
ready = Barrier(2, timeout=5)
seen = []


def fake_send(opener, key, room, body):
    if body in ("first", "other"):
        ready.wait()
    seen.append(body)
    return 503 if body == "other" else 200


main.__globals__["send_bark"] = fake_send
with TemporaryDirectory() as tmp:
    os.chdir(tmp)
    Path("state/db").mkdir(parents=True)
    with sqlite3.connect("state/db/classboard.db") as db:
        db.executescript("""
        CREATE TABLE bark_queue(seq,uid,attempts,next);
        CREATE TABLE inbox(seq,room,body,created);
        CREATE TABLE rooms(id,label);
        CREATE TABLE grants(uid,room);
        CREATE TABLE users(id,enabled,admin);
        CREATE TABLE bark_subscriptions(uid,device_key);
        INSERT INTO rooms VALUES ('r','room');
        INSERT INTO grants VALUES (1,'r'),(2,'r');
        INSERT INTO users VALUES (1,1,0),(2,1,0);
        INSERT INTO bark_subscriptions VALUES (1,'testkey1'),(2,'testkey2');
        INSERT INTO inbox VALUES (1,'r','first',unixepoch()),(2,'r','other',unixepoch()),(3,'r','last',unixepoch());
        INSERT INTO bark_queue VALUES (1,1,0,0),(2,2,0,0),(3,1,0,0);
        """)
        main()
        assert seen.index("first") < seen.index("last")
        assert db.execute("SELECT uid,attempts FROM bark_queue").fetchall() == [(2, 1)]
print("PASS: concurrent Bark delivery, order and retry")
