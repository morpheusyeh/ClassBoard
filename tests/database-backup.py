"""在独立数据库测试百班十万条消息、在线快照、失败保全和恢复后禁止重放。"""
import fcntl
import sqlite3
import subprocess
import tempfile
import time
from pathlib import Path

exe = Path(__file__).resolve().parents[1] / 'Linux/native/classboard'
with tempfile.TemporaryDirectory() as tmp:
    root = Path(tmp)
    state = root / 'state/db'
    state.mkdir(parents=True)
    dbpath = state / 'classboard.db'
    backups = state / 'backups'

    def cli(*args, success=True):
        proc = subprocess.run([exe, *args], cwd=root, capture_output=True, timeout=60)
        assert (proc.returncode == 0) == success, (args, proc.stderr)

    cli('init', '127.0.0.1', '127.0.0.1', '18080')
    db = sqlite3.connect(dbpath)
    db.execute('PRAGMA wal_autocheckpoint=0')
    db.executemany('INSERT INTO rooms(id,label,secret) VALUES(?,?,?)', ((str(i), str(i), 'x'*64) for i in range(100)))
    db.executemany('INSERT INTO inbox(room,event,body,created) VALUES(?,?,?,?)',
                   ((str(i%100), str(i), '测试消息', i) for i in range(100000)))
    db.execute("INSERT INTO tokens VALUES('fixture','admin',1)")
    db.execute("INSERT INTO pending VALUES('p','admin','1','read',X'01',1)")
    db.execute("INSERT INTO bark_subscriptions VALUES('admin','test-key')")
    db.execute("INSERT INTO bark_queue VALUES(1,'admin',0,1)")
    db.commit()
    db.execute("UPDATE rooms SET label='uncommitted'")
    started = time.monotonic()
    cli('backup-db', 'before')
    elapsed = time.monotonic()-started
    db.rollback()
    saved = backups / 'before.db'
    assert saved.stat().st_mode & 0o777 == 0o600
    db.execute("UPDATE rooms SET label='after'")
    db.commit()
    db.close()
    cli('backup-db', 'before', success=False)
    cli('backup-db', '../bad', success=False)
    with (state / 'maintenance.lock').open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_SH)
        cli('restore-db', 'before', 'busy', success=False)
        fcntl.flock(lock, fcntl.LOCK_EX)
        cli('show-network', success=False)
    with (state / 'service.lock').open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        cli('restore-db', 'before', 'locked', success=False)
    (backups / 'broken.db').write_bytes(b'not a database')
    cli('restore-db', 'broken', 'invalid', success=False)
    # SQLite 文件本身可读，但字段发生变化时不得将其写到生产表结构上。
    with sqlite3.connect(saved) as original, sqlite3.connect(backups/'different.db') as different:
        original.backup(different)
        different.execute('ALTER TABLE rooms ADD COLUMN unexpected TEXT')
    cli('restore-db', 'different', 'different-rescue', success=False)
    assert not (backups/'different-rescue.db').exists()
    cli('restore-db', 'before', 'before', success=False)
    start = time.monotonic()
    cli('restore-db', 'before', 'rescue')
    restore = time.monotonic()-start
    with sqlite3.connect(dbpath) as live, sqlite3.connect(saved) as source, sqlite3.connect(backups/'rescue.db') as rescue:
        assert live.execute('SELECT count(*) FROM inbox').fetchone() == (100000,)
        assert live.execute('SELECT count(*) FROM rooms WHERE label=id').fetchone() == (100,)
        assert rescue.execute("SELECT count(*) FROM rooms WHERE label='after'").fetchone() == (100,)
        for table in ('tokens', 'pending', 'bark_queue'):
            assert live.execute('SELECT count(*) FROM '+table).fetchone() == (0,)
            assert source.execute('SELECT count(*) FROM '+table).fetchone() == (1,)
    print(f'PASS: 100 rooms, 100000 messages, backup {elapsed:.2f}s, restore including rescue {restore:.2f}s')
