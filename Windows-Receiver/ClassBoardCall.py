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


def desktop_frame():
    from PIL import ImageGrab
    frame = ImageGrab.grab(all_screens=False).convert('RGB')
    frame.thumbnail((1920, 1080))
    for quality in (82, 68, 50):
        stream = io.BytesIO()
        frame.save(stream, format='JPEG', quality=quality)
        if stream.tell() <= 360000:
            return stream.getvalue()
        frame.thumbnail((max(1, frame.width * 3 // 4), max(1, frame.height * 3 // 4)))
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
    cam.set(cv2.CAP_PROP_FRAME_WIDTH, 1920)
    cam.set(cv2.CAP_PROP_FRAME_HEIGHT, 1080)
    return cv2, cam


def camera_frame(cv2, cam):
    ok, frame = cam.read()
    if not ok:
        return b''
    for limit, quality in ((1920, 82), (1920, 72), (1280, 84), (1280, 72), (960, 70), (640, 68)):
        scale = min(1.0, limit / max(frame.shape[:2]))
        view = frame if scale == 1 else cv2.resize(
            frame,
            (max(1, round(frame.shape[1] * scale)), max(1, round(frame.shape[0] * scale))),
            interpolation=cv2.INTER_AREA,
        )
        ok, encoded = cv2.imencode('.jpg', view, [cv2.IMWRITE_JPEG_QUALITY, quality])
        if ok and len(encoded) <= 360000:
            return encoded.tobytes()
    return b''


def open_audio(stack, captured, speaker, lock):
    import sounddevice as sd

    def duplex(indata, outdata, frames, timing, status):
        with lock:
            captured.extend(indata)
            del captured[:-16000]
            n = min(len(outdata), len(speaker))
            outdata[:n] = bytes(speaker[:n])
            outdata[n:] = bytes(len(outdata) - n)
            del speaker[:n]

    def input_only(indata, frames, timing, status):
        with lock:
            captured.extend(indata)
            del captured[:-16000]

    def output_only(outdata, frames, timing, status):
        with lock:
            n = min(len(outdata), len(speaker))
            outdata[:n] = bytes(speaker[:n])
            outdata[n:] = bytes(len(outdata) - n)
            del speaker[:n]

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

    def post(action, data):
        r = http.post(base + action, data=data, timeout=(2, 5), allow_redirects=False)
        if action == 'media' and r.status_code in (403, 410):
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

    def activate(stack, video):
        cv2_mod, cam_dev = None, None
        use_desktop = video and source == 'desktop'
        if video and not use_desktop:
            try:
                cv2_mod, cam_dev = open_camera(stack)
            except Exception:
                cv2_mod, cam_dev = None, None
        open_audio(stack, captured, speaker, lock)
        return cv2_mod, cam_dev, use_desktop

    try:
        with ExitStack() as stack:
            active = False
            cv2_mod, cam, desktop = None, None, False
            if direct:
                cv2_mod, cam, desktop = activate(stack, mode == 'V')
                active = True
            while True:
                with lock:
                    chunk = bytes(captured)
                    captured.clear()
                jpg = b''
                if active:
                    if desktop:
                        jpg = desktop_frame()
                    elif cam is not None:
                        jpg = camera_frame(cv2_mod, cam)
                started = time.monotonic()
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
                    continue
                if len(data) < 3 or data[:1] not in (b'A', b'V'):
                    raise ValueError('服务器数据异常')
                if not active:
                    cv2_mod, cam, desktop = activate(stack, data[:1] == b'V')
                    active = True
                n = int.from_bytes(data[1:3], 'big')
                if n and 3 + n <= len(data):
                    with lock:
                        speaker.extend(data[3:3 + n])
                        del speaker[:-16000]
                time.sleep(0.10)
    finally:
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

