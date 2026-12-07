"""Windows classroom call worker. Streams microphone and camera directly without local confirmation."""
import argparse
import configparser
from contextlib import ExitStack
import io
from ipaddress import IPv4Address
import os
from pathlib import Path
import re
import struct
import sys
import threading
import time

ROOT = Path(__file__).resolve().parent


class SessionEnded(Exception):
    pass


class ReloadRequested(Exception):
    pass


def acquire_mutex(name):
    if os.name != 'nt':
        return None
    import ctypes
    from ctypes import wintypes
    kernel = ctypes.windll.kernel32
    kernel.CreateMutexW.argtypes = [ctypes.c_void_p, wintypes.BOOL, wintypes.LPCWSTR]
    kernel.CreateMutexW.restype = wintypes.HANDLE
    handle = kernel.CreateMutexW(None, False, name)
    if not handle or kernel.GetLastError() == 183:
        return False
    return handle


def load_config(root=ROOT):
    secrets = configparser.ConfigParser(interpolation=None)
    raw = (root / 'ClassBoard-server.ini').read_bytes()
    secrets.read_string(raw.decode('utf-16' if raw.startswith((b'\xff\xfe', b'\xfe\xff')) else 'utf-8-sig'))
    cfg = secrets['server']
    host = IPv4Address(cfg['Host'])
    room = cfg['Room']
    if not re.fullmatch('[a-z0-9-]{1,31}', room):
        raise ValueError('教室编号无效')
    key = cfg['BoardKey']
    if not re.fullmatch('[0-9a-f]{64}', key):
        raise ValueError('设备密钥无效')
    base = f"https://{host}:{cfg.getint('Port', 443)}/b/{room}/station/"
    return base, key


VIDEO_TIERS = (
    (1280, 70, 95000, 0.085),
    (854, 68, 55000, 0.095),
    (640, 62, 35000, 0.14),
    (480, 52, 22000, 0.24),
)
AUDIO_BUF_LIMIT = 32000
AUDIO_PRIME_BYTES = 2560  # 80ms @ 16kHz mono PCM16


def desktop_frame(tier=1):
    from PIL import ImageGrab
    frame = ImageGrab.grab(all_screens=False).convert('RGB')
    for limit, quality, max_bytes, _ in VIDEO_TIERS[tier:]:
        view = frame.copy()
        view.thumbnail((limit, limit))
        stream = io.BytesIO()
        view.save(stream, format='JPEG', quality=quality)
        if stream.tell() <= max_bytes:
            return stream.getvalue()
    return b''


def open_camera(stack):
    import cv2
    cam = cv2.VideoCapture(0, cv2.CAP_DSHOW) if os.name == 'nt' else cv2.VideoCapture(0)
    if not cam.isOpened() and os.name == 'nt':
        cam.release()
        cam = cv2.VideoCapture(0)
    if not cam.isOpened():
        cam.release()
        return cv2, None
    stack.callback(cam.release)
    cam.set(cv2.CAP_PROP_FRAME_WIDTH, 1280)
    cam.set(cv2.CAP_PROP_FRAME_HEIGHT, 720)
    try:
        cam.set(cv2.CAP_PROP_BUFFERSIZE, 1)
    except Exception:
        pass
    return cv2, cam


def encode_frame(cv2, frame, tier=1):
    if frame is None:
        return b''
    for limit, quality, max_bytes, _ in VIDEO_TIERS[tier:]:
        scale = min(1.0, limit / max(frame.shape[:2]))
        view = frame if scale == 1 else cv2.resize(
            frame,
            (max(1, round(frame.shape[1] * scale)), max(1, round(frame.shape[0] * scale))),
            interpolation=cv2.INTER_AREA,
        )
        ok, encoded = cv2.imencode('.jpg', view, [cv2.IMWRITE_JPEG_QUALITY, quality])
        if ok and len(encoded) <= max_bytes:
            return encoded.tobytes()
    return b''


def camera_frame(cv2, cam, tier=1):
    ok, frame = cam.read()
    if not ok:
        return b''
    return encode_frame(cv2, frame, tier)


def open_audio(stack, captured, speaker, lock):
    import sounddevice as sd
    state = {'primed': False}

    def drain_speaker(outdata):
        if not state['primed']:
            if len(speaker) < AUDIO_PRIME_BYTES:
                outdata[:] = bytes(len(outdata))
                return
            state['primed'] = True
        n = min(len(outdata), len(speaker))
        if n:
            outdata[:n] = bytes(speaker[:n])
            del speaker[:n]
        if n < len(outdata):
            outdata[n:] = bytes(len(outdata) - n)
            if not speaker:
                state['primed'] = False

    def duplex(indata, outdata, frames, timing, status):
        with lock:
            captured.extend(indata)
            del captured[:-AUDIO_BUF_LIMIT]
            drain_speaker(outdata)

    def input_only(indata, frames, timing, status):
        with lock:
            captured.extend(indata)
            del captured[:-AUDIO_BUF_LIMIT]

    def output_only(outdata, frames, timing, status):
        with lock:
            drain_speaker(outdata)

    try:
        stack.enter_context(sd.RawStream(samplerate=16000, blocksize=640, channels=1, dtype='int16', callback=duplex))
        return
    except Exception:
        pass
    try:
        stack.enter_context(sd.RawInputStream(samplerate=16000, blocksize=640, channels=1, dtype='int16', callback=input_only))
    except Exception:
        pass
    try:
        stack.enter_context(sd.RawOutputStream(samplerate=16000, blocksize=640, channels=1, dtype='int16', callback=output_only))
    except Exception:
        pass


def stream_call(base, key, sid=None, mode='V', source='camera', script_mtime=None):
    import requests

    http = requests.Session()
    http.headers['X-Device-Key'] = key

    def post(action, data, allow_404=False):
        r = http.post(base + action, data=data, timeout=(2, 5), allow_redirects=False)
        if allow_404 and r.status_code == 404:
            return None
        if action in ('media', 'audio', 'video') and r.status_code in (403, 410):
            raise SessionEnded()
        if r.status_code != 200:
            raise ValueError({403: '教室授权无效', 409: '教室已有会话', 410: '通话已结束'}.get(r.status_code, '连接失败'))
        return r.content

    direct = sid is not None
    if not direct:
        sid = post('arm', b'V').decode()
    http.headers['X-Device-Session'] = sid

    captured, speaker = bytearray(), bytearray()
    lock = threading.Lock()
    script_path = Path(__file__).resolve()
    stop_video = threading.Event()
    video_thread = None

    def start_video_worker(video_mode):
        nonlocal video_thread
        if not video_mode or video_thread is not None:
            return

        def worker():
            vhttp = requests.Session()
            vhttp.headers['X-Device-Key'] = key
            vhttp.headers['X-Device-Session'] = sid
            tier = 1
            fast_streak = 0
            try:
                with ExitStack() as vstack:
                    cv2_mod, cam_dev = None, None
                    use_desktop = source == 'desktop'
                    latest = {'frame': None, 'seq': 0}
                    flock = threading.Lock()
                    grab_stop = threading.Event()
                    grab_thread = None
                    if not use_desktop:
                        try:
                            cv2_mod, cam_dev = open_camera(vstack)
                        except Exception:
                            cv2_mod, cam_dev = None, None
                        if cam_dev is None:
                            return

                        def grabber():
                            while not grab_stop.is_set() and not stop_video.is_set():
                                ok, f = cam_dev.read()
                                if ok and f is not None:
                                    with flock:
                                        latest['frame'] = f
                                        latest['seq'] += 1
                                else:
                                    grab_stop.wait(0.03)

                        grab_thread = threading.Thread(target=grabber, daemon=True)
                        grab_thread.start()
                        vstack.callback(grab_stop.set)
                        vstack.callback(lambda: grab_thread.join(timeout=1.0))

                    last_seq = 0
                    while not stop_video.is_set():
                        started = time.monotonic()
                        try:
                            if use_desktop:
                                jpg = desktop_frame(tier)
                            else:
                                with flock:
                                    f = latest['frame']
                                    seq = latest['seq']
                                if f is None or seq == last_seq:
                                    stop_video.wait(0.02)
                                    continue
                                last_seq = seq
                                jpg = encode_frame(cv2_mod, f, tier)
                        except Exception:
                            jpg = b''
                        if not jpg:
                            stop_video.wait(0.15)
                            continue
                        try:
                            r = vhttp.post(base + 'video', data=jpg, timeout=(2, 4), allow_redirects=False)
                        except Exception:
                            tier = min(len(VIDEO_TIERS) - 1, tier + 1)
                            fast_streak = 0
                            stop_video.wait(0.35)
                            continue
                        if r.status_code in (403, 404, 410) or r.content in (b'A', b'W'):
                            return
                        elapsed = time.monotonic() - started
                        if elapsed > 0.22:
                            tier = min(len(VIDEO_TIERS) - 1, tier + 1)
                            fast_streak = 0
                        elif elapsed < 0.08:
                            fast_streak += 1
                            if fast_streak >= 6 and tier > 0:
                                tier -= 1
                                fast_streak = 0
                        else:
                            fast_streak = 0
                        target_gap = VIDEO_TIERS[tier][3]
                        wait = max(0.01, target_gap - elapsed)
                        if elapsed > 0.50:
                            wait = max(wait, 0.25)
                        stop_video.wait(wait)
            finally:
                vhttp.close()

        video_thread = threading.Thread(target=worker, daemon=True)
        video_thread.start()

    try:
        with ExitStack() as stack:
            active = False
            split_supported = True
            legacy_cv2, legacy_cam, legacy_desktop = None, None, False
            legacy_last_video = 0.0
            if direct:
                open_audio(stack, captured, speaker, lock)
                active = True
                if mode == 'V':
                    start_video_worker(True)
            next_tick = time.monotonic()
            while True:
                with lock:
                    chunk = bytes(captured[:16000])
                    del captured[:len(chunk)]
                jpg = b''
                if active and not split_supported:
                    now_t = time.monotonic()
                    if now_t - legacy_last_video >= 0.35:
                        legacy_last_video = now_t
                        if legacy_desktop:
                            jpg = desktop_frame(2)
                        elif legacy_cam is not None:
                            jpg = camera_frame(legacy_cv2, legacy_cam, 2)
                started = time.monotonic()
                if split_supported:
                    data = post('audio', struct.pack('>H', len(chunk)) + chunk, allow_404=True)
                    if data is None:
                        split_supported = False
                        stop_video.set()
                        if active and mode == 'V':
                            if source == 'desktop':
                                legacy_desktop = True
                            else:
                                try:
                                    legacy_cv2, legacy_cam = open_camera(stack)
                                except Exception:
                                    legacy_cv2, legacy_cam = None, None
                        data = post('media', struct.pack('>H', len(chunk)) + chunk)
                else:
                    data = post('media', struct.pack('>H', len(chunk)) + chunk + jpg)
                elapsed = time.monotonic() - started
                if data == b'W':
                    if direct:
                        raise SessionEnded()
                    if script_mtime is not None:
                        try:
                            if script_path.stat().st_mtime != script_mtime:
                                raise ReloadRequested()
                        except OSError:
                            pass
                    time.sleep(0.25 if elapsed < 0.25 else 0.03)
                    next_tick = time.monotonic()
                    continue
                if len(data) < 3 or data[:1] not in (b'A', b'V'):
                    raise ValueError('服务器数据异常')
                if not active:
                    open_audio(stack, captured, speaker, lock)
                    active = True
                    want_video = data[:1] == b'V'
                    if want_video:
                        if split_supported:
                            start_video_worker(True)
                        elif source == 'desktop':
                            legacy_desktop = True
                        else:
                            try:
                                legacy_cv2, legacy_cam = open_camera(stack)
                            except Exception:
                                legacy_cv2, legacy_cam = None, None
                n = int.from_bytes(data[1:3], 'big')
                if n and 3 + n <= len(data):
                    with lock:
                        speaker.extend(data[3:3 + n])
                        del speaker[:-AUDIO_BUF_LIMIT]
                now_t = time.monotonic()
                next_tick = max(now_t, next_tick + 0.08)
                sleep_for = next_tick - now_t
                if sleep_for > 0.005:
                    time.sleep(sleep_for)
    finally:
        stop_video.set()
        if video_thread is not None:
            video_thread.join(timeout=1.5)
        try:
            post('end', b'')
        except Exception:
            pass
        http.close()


def run_standby(source='camera'):
    script_path = Path(__file__).resolve()
    try:
        mtime = script_path.stat().st_mtime
    except OSError:
        mtime = None
    while True:
        try:
            base, key = load_config()
            stream_call(base, key, sid=None, mode='V', source=source, script_mtime=mtime)
        except SessionEnded:
            time.sleep(0.1)
        except ReloadRequested:
            os.execv(sys.executable, [sys.executable, str(script_path), '--source', source])
        except KeyboardInterrupt:
            break
        except Exception:
            time.sleep(2.0)


def main(argv=None):
    parser = argparse.ArgumentParser(description='ClassBoard direct classroom call worker')
    parser.add_argument('--session', default='', help='Server-assigned 32-hex call session ID')
    parser.add_argument('--mode', choices=('A', 'V'), default='V', help='Call media mode (A=audio, V=audio+video)')
    parser.add_argument('--source', choices=('camera', 'desktop'), default='camera', help='Video source when mode=V')
    args = parser.parse_args(argv)

    if args.session:
        if not re.fullmatch('[0-9a-f]{32}', args.session):
            raise SystemExit('无效的会话标识')
        mutex = acquire_mutex('Local\\ClassBoardCallActive')
        if mutex is False:
            return
        base, key = load_config()
        try:
            stream_call(base, key, sid=args.session, mode=args.mode, source=args.source)
        except SessionEnded:
            pass
        return

    mutex = acquire_mutex('Local\\ClassBoardCallStation')
    if mutex is False:
        return
    run_standby(source=args.source)


if __name__ == '__main__':
    main()

