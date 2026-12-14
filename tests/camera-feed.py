"""模拟两种消费者、低帧率驱动与断流重开。无需真实摄像头和 OpenCV。"""
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from queue import Queue, Empty
import runpy
import threading
from types import SimpleNamespace

worker = runpy.run_path(str(Path(__file__).resolve().parents[1] / 'Windows-Receiver/ClassBoardCall.py'))
Feed = worker['CameraFeed']
scope = Feed._capture.__globals__
frames = Queue()
opened, released, sizes = [], [], []
opening = threading.Event()
ready = threading.Event()
changed = threading.Event()
clock = SimpleNamespace(now=0)
scope['time'] = SimpleNamespace(monotonic=lambda: clock.now)


class Device:
    def read(self):
        try:
            frame = frames.get(timeout=0.1)
        except Empty:
            return False, None
        if frame is None:
            raise OSError('driver disconnected')
        clock.now = frame.when
        return True, frame


def open_device(stack):
    opened.append(threading.get_ident())
    stack.callback(lambda: released.append(threading.get_ident()))
    opening.set()
    ready.wait(2)
    return object(), Device()


def configure(cv2, cam, width, height):
    sizes.append((width, height))
    changed.set()


scope.update(open_camera=open_device, configure_camera=configure)
feed = Feed()
try:
    with ThreadPoolExecutor(2) as pool:
        one = pool.submit(feed.ensure_started)
        assert opening.wait(2)
        two = pool.submit(feed.ensure_started)
        ready.set()
        assert one.result() and two.result() and len(opened) == 1
    # 1080p 仅有 10 fps，三秒后降一次。慢消费者只能拿到最新序号。
    for i in range(31):
        frames.put(SimpleNamespace(shape=(1080, 1920), when=i/10))
    assert changed.wait(2) and sizes == [(1280, 720)]
    last, seq = feed.latest()
    assert seq == 31 and last.when == 3
    for _ in range(40):
        frames.put(None)
    frames.put(SimpleNamespace(shape=(720, 1280), when=4))
    recovered, current = feed.latest(seq, 4)
    assert recovered.when == 4 and current == seq + 1
    assert len(opened) == 2 and released == opened[:1]
finally:
    feed.close()
assert opened == released and not feed.ensure_started()
assert Feed('desktop').ensure_started() and len(opened) == 2

# 达到目标的设备保留高清采集。
feed = Feed()
try:
    assert feed.ensure_started()
    for i in range(92):
        frames.put(SimpleNamespace(shape=(1080, 1920), when=i/30))
    with feed.changed:
        assert feed.changed.wait_for(lambda: feed.seq == 92, 2)
finally:
    feed.close()
assert sizes == [(1280, 720)] and opened == released
print('PASS: camera startup, newest frame, slow/fast capture, reconnect, release')
