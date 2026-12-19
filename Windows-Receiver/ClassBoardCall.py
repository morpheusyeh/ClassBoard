# 通话进程独立于管理面板。设备身份用于连接学校服务，每一次通话再由自己的会话编号区分。
"""Windows classroom call worker. Streams microphone and camera via WebRTC (H.264/Opus) with automatic HTTPS fallback."""
import argparse
import asyncio
import configparser
from contextlib import ExitStack, contextmanager
from fractions import Fraction
import io
from ipaddress import IPv4Address
import json
import os
from pathlib import Path
import re
import struct
import sys
import threading
import time

ROOT = Path(__file__).resolve().parent

CAMERA_FPS = 30
STUN_URLS = (
    'stun:stun.miwifi.com:3478',
    'stun:stun.chat.bilibili.com:3478',
    'stun:stun.l.google.com:19302',
)


def call_h264_encoder(fps=CAMERA_FPS):
    """仅对当前通话启用低延迟硬编，保留 aiortc 的 RTP 分包、时钟和码率控制。"""
    import av
    from aiortc.codecs.h264 import H264Encoder

    class AdaptiveEncoder(H264Encoder):
        def __init__(self):
            super().__init__()
            self.backends = [name for name in ('h264_nvenc', 'h264_qsv', 'h264_amf', 'h264_mf')
                             if name in av.codecs_available]

        def _encode_frame(self, frame, force_keyframe):
            # 仅有驱动名不代表能创建会话。初始化或运行失败时放弃该后端，不逐帧重复探测。
            while self.backends:
                name = self.backends[0]
                try:
                    if self.codec and (self.codec.width != frame.width or self.codec.height != frame.height
                                       or abs(self.codec.bit_rate - self.target_bitrate) > self.target_bitrate * .2):
                        self.codec = None
                    if self.codec is None:
                        codec = av.CodecContext.create(name, 'w')
                        codec.width, codec.height = frame.width, frame.height
                        codec.bit_rate = self.target_bitrate
                        codec.time_base = frame.time_base
                        # RTP 时钟可能是 90 kHz，不能直接把时间基的倒数当作帧率。
                        codec.framerate = Fraction(fps, 1)
                        codec.pix_fmt = 'nv12'
                        codec.gop_size = 60
                        codec.max_b_frames = 0
                        codec.options = {
                            'h264_nvenc': {'tune':'ull', 'zerolatency':'1', 'delay':'0', 'profile':'baseline'},
                            'h264_qsv': {'async_depth':'1', 'look_ahead':'0', 'profile':'baseline'},
                            'h264_amf': {'usage':'ultralowlatency', 'profile':'baseline'},
                            'h264_mf': {'scenario':'live_streaming', 'hw_encoding':'1'},
                        }[name]
                        codec.open()
                        self.codec = codec
                        force_keyframe = True
                    picture = frame.reformat(format='nv12')
                    picture.pict_type = av.video.frame.PictureType.I if force_keyframe else av.video.frame.PictureType.NONE
                    packets = b''.join(bytes(p) for p in self.codec.encode(picture))
                    # 实时链路不排队等待延迟帧；无可用 Annex B 输出就立即切换并重发关键帧。
                    units = list(self._split_bitstream(packets))
                    if not units or not any(n and (n[0] & 31) in (1, 5) for n in units):
                        raise ValueError('no immediate H264 slice')
                except Exception:
                    self.codec = None
                    self.backends.pop(0)
                    force_keyframe = True
                    continue
                yield from units
                return
            yield from super()._encode_frame(frame, force_keyframe)

    return AdaptiveEncoder()


def prefer_call_video(pc, track):
    # 未来 aiortc 版本若改变编码器接口，保持默认协商，音频发送器不受影响。
    sender = pc.addTrack(track)
    transceiver = next((t for t in pc.getTransceivers() if t.sender is sender), None)
    if transceiver and hasattr(sender, '_RTCRtpSender__encoder'):
        codecs = sender.getCapabilities('video').codecs
        transceiver.setCodecPreferences(sorted(codecs, key=lambda c: c.mimeType.lower() != 'video/h264'))
        return transceiver
    return None


def configure_call_encoder(video, fps=CAMERA_FPS):
    # 仅在最终协商结果确认为 H.264 时注入。VP8 对端继续使用原编码器。
    codecs = getattr(video, '_codecs', None)
    if codecs and codecs[0].mimeType.lower() == 'video/h264':
        try:
            encoder = call_h264_encoder(fps)
            if encoder.backends:
                video.sender._RTCRtpSender__encoder = encoder
        except (AttributeError, ImportError, TypeError):
            pass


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


def read_enrolled_board():
    if os.name != 'nt' or not os.environ.get('LOCALAPPDATA'):
        return None
    path = Path(os.environ['LOCALAPPDATA']) / 'ClassBoard' / 'board-login.bin'
    try:
        with path.open('rb') as stream:
            encrypted = stream.read(1025)
    except FileNotFoundError:
        return None
    if not 1 <= len(encrypted) <= 1024:
        raise ValueError('白板设备凭据格式无效')
    import ctypes
    from ctypes import wintypes

    class Blob(ctypes.Structure):
        _fields_ = [('size', wintypes.DWORD), ('data', ctypes.c_void_p)]

    crypt = ctypes.WinDLL('crypt32', use_last_error=True)
    unprotect = crypt.CryptUnprotectData
    unprotect.argtypes = [ctypes.POINTER(Blob), ctypes.c_void_p, ctypes.c_void_p,
                          ctypes.c_void_p, ctypes.c_void_p, wintypes.DWORD, ctypes.POINTER(Blob)]
    unprotect.restype = wintypes.BOOL
    kernel = ctypes.WinDLL('kernel32', use_last_error=True)
    kernel.LocalFree.argtypes = [ctypes.c_void_p]
    kernel.LocalFree.restype = ctypes.c_void_p
    buffer = ctypes.create_string_buffer(encrypted)
    source = Blob(len(encrypted), ctypes.addressof(buffer))
    clear = Blob()
    if not unprotect(ctypes.byref(source), None, None, None, None, 1, ctypes.byref(clear)):
        raise ctypes.WinError(ctypes.get_last_error())
    try:
        return decode_enrolled_board(ctypes.string_at(clear.data, clear.size))
    finally:
        ctypes.memset(clear.data, 0, clear.size)
        kernel.LocalFree(clear.data)


def decode_enrolled_board(record):
    # Must match the BoardLogin layout asserted by board_login.h.
    host, room, key, port = struct.unpack('<40s32s65sxH', record)
    return tuple(item.split(b'\0', 1)[0].decode('ascii') for item in (host, room, key)) + (port,)


def load_config(root=ROOT):
    enrolled = read_enrolled_board()
    if enrolled is None:
        secrets = configparser.ConfigParser(interpolation=None)
        raw = (root / 'ClassBoard-server.ini').read_bytes()
        secrets.read_string(raw.decode('utf-16' if raw.startswith((b'\xff\xfe', b'\xfe\xff')) else 'utf-8-sig'))
        cfg = secrets['server']
        enrolled = cfg['Host'], cfg['Room'], cfg['BoardKey'], cfg.getint('Port', 443)
    host, room, key, port = enrolled
    host = IPv4Address(host)
    if not re.fullmatch('[a-z0-9][a-z0-9-]{0,30}', room):
        raise ValueError('教室编号无效')
    if not re.fullmatch('[0-9a-f]{64}', key) or not 1 <= port <= 65535:
        raise ValueError('设备凭据或服务器端口无效')
    return f"https://{host}:{port}/b/{room}/station/", key


# HTTPS 回退通道与 WebRTC 独立调速。下表依次为长边、JPEG 质量、字节上限、桌面周期（秒）。
# 摄像头按相同下标读取 CAMERA_GAPS，等待新帧的时间不计入编码和上传耗时。
CAMERA_GAPS = (1 / 20, 1 / 25, 1 / 12, 1 / 8)
VIDEO_TIERS = (
    (1920, 84, 220000, 0.10),
    (1280, 82, 140000, 0.08),
    (960, 74, 90000, 0.18),
    (854, 70, 65000, 0.26),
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


def configure_camera(cv2, cam, width, height):
    # 部分驱动只接受部分属性，单个选项失败不能跳过其他配置。
    for prop, value in (('FRAME_WIDTH', width), ('FRAME_HEIGHT', height),
                        ('FPS', CAMERA_FPS), ('BUFFERSIZE', 1)):
        try:
            cam.set(getattr(cv2, 'CAP_PROP_' + prop), value)
        except Exception:
            continue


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
    try:
        cam.set(cv2.CAP_PROP_FOURCC, cv2.VideoWriter_fourcc(*'MJPG'))
    except Exception:
        pass
    configure_camera(cv2, cam, 1920, 1080)
    if cam.get(cv2.CAP_PROP_FRAME_WIDTH) < 1280:
        configure_camera(cv2, cam, 1280, 720)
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


class CameraFeed:
    """一个采集线程独占摄像头，HTTPS 与 WebRTC 只读取最新一帧。"""

    def __init__(self, source='camera'):
        self.source = source
        self.cv2 = None
        self.cam = None
        self.changed = threading.Condition()
        self.frame = None
        self.seq = 0
        self.stop_event = threading.Event()
        self.thread = None
        self.opened = threading.Event()

    def ensure_started(self):
        if self.source == 'desktop':
            return True
        # 两个通道可能同时进入。等待同一次打开完成，不能把「正在打开」误判成没有摄像头。
        with self.changed:
            if self.stop_event.is_set():
                return False
            if self.thread is None or not self.thread.is_alive():
                self.opened.clear()
                self.thread = threading.Thread(target=self._capture, daemon=True)
                self.thread.start()
        self.opened.wait(8)
        with self.changed:
            return self.cam is not None and not self.stop_event.is_set()

    def _capture(self):
        # OpenCV 驱动在同一线程打开、读取和释放。重开前结束上一轮资源作用域。
        first = True
        try:
            while not self.stop_event.is_set():
                with ExitStack() as stack:
                    try:
                        cv2, cam = open_camera(stack)
                    except Exception:
                        cam = None
                    if cam is None:
                        if first:
                            return
                        self.stop_event.wait(0.5)
                        continue
                    first = False
                    with self.changed:
                        self.cv2, self.cam = cv2, cam
                        self.opened.set()
                    fails = 0
                    sample_start = None
                    samples = 0
                    adjusted = False
                    while not self.stop_event.is_set():
                        try:
                            ok, frame = cam.read()
                        except Exception:
                            ok, frame = False, None
                        if not ok or frame is None:
                            fails += 1
                            if fails >= 40:
                                break
                            self.stop_event.wait(0.025)
                            continue
                        fails = 0
                        with self.changed:
                            self.frame = frame
                            self.seq += 1
                            self.changed.notify_all()
                        # 实测连续三秒才决定是否降低采集分辨率，忽略打开摄像头和启动首帧的耗时。
                        if not adjusted and frame.shape[1] > 1280:
                            now = time.monotonic()
                            if sample_start is None:
                                sample_start = now
                            else:
                                samples += 1
                                elapsed = now - sample_start
                                if elapsed >= 3:
                                    adjusted = True
                                    if samples < 22 * elapsed:
                                        configure_camera(cv2, cam, 1280, 720)
                    with self.changed:
                        self.cam = self.frame = None
        finally:
            with self.changed:
                self.cam = self.frame = None
                self.opened.set()
                self.changed.notify_all()

    def latest(self, after=None, timeout=0):
        with self.changed:
            if timeout:
                self.changed.wait_for(lambda: self.stop_event.is_set() or
                                      (self.frame is not None and self.seq != after), timeout)
            return self.frame, self.seq

    def close(self):
        with self.changed:
            self.stop_event.set()
            self.opened.set()
            self.changed.notify_all()
        if self.thread is not None:
            self.thread.join(timeout=1.2)


def board_video_track(feed, stop_event):
    # 延迟导入，缺少 WebRTC 依赖时仍能走 HTTPS。
    import av
    import numpy as np
    from aiortc import MediaStreamTrack
    from aiortc.mediastreams import MediaStreamError

    class BoardVideoTrack(MediaStreamTrack):
        kind = 'video'
        fps = 24 if feed.source == 'desktop' else CAMERA_FPS

        def __init__(self):
            super().__init__()
            self.pts = 0
            self.start_t = None
            self.last_seq = -1

        def _grab_frame(self):
            if feed.source == 'desktop':
                from PIL import ImageGrab
                img = ImageGrab.grab(all_screens=False).convert('RGB')
                img.thumbnail((1280, 720))
                return np.asarray(img), 'rgb24'
            # 等待新帧唤醒，低帧率摄像头不反复缩放编码同一张图。
            img, seq = feed.latest(self.last_seq, 0.20)
            if seq == self.last_seq or img is None:
                return None, None
            self.last_seq = seq
            if feed.cv2 is not None and max(img.shape[:2]) > 1280:
                scale = 1280.0 / max(img.shape[:2])
                img = feed.cv2.resize(
                    img,
                    (max(2, round(img.shape[1] * scale) & ~1), max(2, round(img.shape[0] * scale) & ~1)),
                    interpolation=feed.cv2.INTER_AREA,
                )
            return img, 'bgr24'

        async def recv(self):
            now = time.monotonic()
            if self.start_t is None:
                self.start_t = now
            target = self.start_t + self.pts / self.fps
            await asyncio.sleep(max(0, target - now))
            while not stop_event.is_set() and self.readyState == 'live':
                arr, fmt = await asyncio.to_thread(self._grab_frame)
                if stop_event.is_set() or self.readyState != 'live':
                    raise MediaStreamError
                if arr is not None:
                    break
            else:
                raise MediaStreamError
            # 慢采集、慢编码时跳过错过的时间戳，不追发导致积压或播放速度漂移。
            self.pts = max(self.pts, round((time.monotonic() - self.start_t) * self.fps))
            # 色度子采样要求偶数宽高。部分屏幕按比例缩小后会产生奇数边长。
            height, width = arr.shape[:2]
            arr = np.ascontiguousarray(arr[:height & ~1, :width & ~1])
            vframe = av.VideoFrame.from_ndarray(arr, format=fmt)
            vframe.pts = self.pts
            vframe.time_base = Fraction(1, self.fps)
            self.pts += 1
            return vframe

    return BoardVideoTrack()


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
        stack.enter_context(sd.RawStream(samplerate=16000, blocksize=320, channels=1, dtype='int16', callback=duplex))
        return
    except Exception:
        pass
    try:
        stack.enter_context(sd.RawInputStream(samplerate=16000, blocksize=320, channels=1, dtype='int16', callback=input_only))
    except Exception:
        pass
    try:
        stack.enter_context(sd.RawOutputStream(samplerate=16000, blocksize=320, channels=1, dtype='int16', callback=output_only))
    except Exception:
        pass


# 媒体通道建立和音频可用是两个状态，不能只根据视频已连接就停止备用音频。
def start_webrtc_worker(base, key, sid, want_video, feed, captured, speaker, lock, stop_event, webrtc_active, webrtc_audio_active):
    import requests

    def worker():
        shttp = requests.Session()
        shttp.headers['X-Device-Key'] = key
        shttp.headers['X-Device-Session'] = sid
        try:
            try:
                import av
                import numpy as np
                from aiortc import MediaStreamTrack, RTCConfiguration, RTCIceServer, RTCPeerConnection, RTCSessionDescription
                has_rtc = True
            except Exception:
                has_rtc = False

            def send_sig(obj):
                payload = json.dumps(obj, separators=(',', ':')).encode('utf-8')
                shttp.post(base + 'signal', data=payload, timeout=(2, 4), allow_redirects=False)

            async def run_rtc():
                pc = None
                rx_tasks = []
                drop_task = None

                def cancel_drop():
                    nonlocal drop_task
                    if drop_task is not None:
                        drop_task.cancel()
                        drop_task = None

                async def close_pc(target=None):
                    nonlocal pc
                    if target is not None and pc is not target:
                        return
                    cancel_drop()
                    webrtc_active.clear()
                    webrtc_audio_active.clear()
                    for t in rx_tasks:
                        t.cancel()
                    rx_tasks.clear()
                    cur = pc
                    pc = None
                    if cur is not None:
                        try:
                            await cur.close()
                        except Exception:
                            pass

                if has_rtc:
                    class BoardAudioTrack(MediaStreamTrack):
                        kind = 'audio'

                        def __init__(self):
                            super().__init__()
                            self.pts = 0
                            self.start_t = None

                        async def recv(self):
                            now = time.monotonic()
                            if self.start_t is None:
                                self.start_t = now
                            target = self.start_t + (self.pts / 16000.0)
                            delay = target - now
                            if delay > 0:
                                await asyncio.sleep(delay)
                            else:
                                if delay < -0.15:
                                    self.start_t = now - (self.pts / 16000.0)
                                await asyncio.sleep(0)
                            with lock:
                                if len(captured) >= 640:
                                    raw = bytes(captured[:640])
                                    del captured[:640]
                                else:
                                    raw = bytes(captured) + bytes(640 - len(captured))
                                    captured.clear()
                            arr = np.frombuffer(raw, dtype=np.int16).reshape(1, 320)
                            frame = av.AudioFrame.from_ndarray(arr, format='s16', layout='mono')
                            frame.sample_rate = 16000
                            frame.pts = self.pts
                            frame.time_base = Fraction(1, 16000)
                            self.pts += 320
                            return frame

                # SDP 仅提供协商参数，实际码率仍受编码器及链路拥塞控制影响。
                def boost_sdp_bitrate(sdp, kbps=2400):
                    lines = []
                    in_video = False
                    has_b = False
                    for ln in sdp.splitlines():
                        if ln.startswith('m='):
                            in_video = ln.startswith('m=video')
                            has_b = False
                        elif in_video and ln.startswith('b=AS:'):
                            ln = f'b=AS:{kbps}'
                            has_b = True
                        lines.append(ln)
                        if in_video and ln.startswith('c=IN') and not has_b:
                            lines.append(f'b=AS:{kbps}')
                            has_b = True
                    return '\r\n'.join(lines) + '\r\n'

                def fetch_ice_servers():
                    servers = [RTCIceServer(urls=list(STUN_URLS))]
                    try:
                        r = shttp.post(base + 'ice', data=b'', timeout=(2, 4), allow_redirects=False)
                        if r.status_code == 200:
                            parsed = json.loads(r.content.decode('utf-8', 'ignore'))
                            items = parsed.get('iceServers') or []
                            built = []
                            for it in items:
                                urls = it.get('urls')
                                if not urls:
                                    continue
                                kw = {'urls': urls}
                                if it.get('username'):
                                    kw['username'] = it['username']
                                if it.get('credential'):
                                    kw['credential'] = it['credential']
                                built.append(RTCIceServer(**kw))
                            if built:
                                return built
                    except Exception:
                        pass
                    return servers

                async def handle_offer(sdp_text):
                    nonlocal pc, drop_task
                    if not has_rtc:
                        await asyncio.to_thread(send_sig, {'type': 'unavailable'})
                        return
                    await close_pc()
                    ice_servers = await asyncio.to_thread(fetch_ice_servers)
                    cfg = RTCConfiguration(iceServers=ice_servers)
                    my_pc = RTCPeerConnection(configuration=cfg)
                    pc = my_pc

                    carries_audio = any(line.startswith("m=audio ") for line in sdp_text.splitlines())

                    async def delayed_drop():
                        try:
                            await asyncio.sleep(3.5)
                            if pc is my_pc and (my_pc.connectionState in ('disconnected', 'failed', 'closed') or my_pc.iceConnectionState in ('disconnected', 'failed', 'closed')):
                                await close_pc(my_pc)
                        except asyncio.CancelledError:
                            pass

                    async def handle_pc_state():
                        nonlocal drop_task
                        if pc is not my_pc:
                            return
                        cs = my_pc.connectionState
                        ics = my_pc.iceConnectionState
                        if cs in ('failed', 'closed') or ics in ('failed', 'closed'):
                            await close_pc(my_pc)
                        elif cs == 'disconnected' or ics == 'disconnected':
                            if drop_task is None:
                                drop_task = asyncio.create_task(delayed_drop())
                        elif cs == 'connected' or ics in ('connected', 'completed'):
                            cancel_drop()
                            if carries_audio:
                                webrtc_audio_active.set()
                            webrtc_active.set()

                    @my_pc.on('connectionstatechange')
                    async def on_state():
                        await handle_pc_state()

                    @my_pc.on('iceconnectionstatechange')
                    async def on_ice_state():
                        await handle_pc_state()

                    @my_pc.on('track')
                    def on_track(track):
                        if track.kind != 'audio':
                            return

                        async def consume_audio():
                            resampler = av.AudioResampler(format='s16', layout='mono', rate=16000)
                            try:
                                while not stop_event.is_set() and pc is my_pc:
                                    frame = await track.recv()
                                    for rf in resampler.resample(frame):
                                        raw = rf.to_ndarray().tobytes()
                                        if raw:
                                            with lock:
                                                speaker.extend(raw)
                                                del speaker[:-AUDIO_BUF_LIMIT]
                            except Exception:
                                pass

                        rx_tasks.append(asyncio.create_task(consume_audio()))

                    if carries_audio:
                        my_pc.addTrack(BoardAudioTrack())
                    video = None
                    if want_video and await asyncio.to_thread(feed.ensure_started):
                        track = board_video_track(feed, stop_event)
                        video = prefer_call_video(my_pc, track)

                    await my_pc.setRemoteDescription(RTCSessionDescription(sdp=boost_sdp_bitrate(sdp_text), type='offer'))
                    if video is not None:
                        configure_call_encoder(video, track.fps)
                    answer = await my_pc.createAnswer()
                    await my_pc.setLocalDescription(answer)
                    gather_deadline = time.monotonic() + 2.0
                    while my_pc.iceGatheringState != 'complete' and time.monotonic() < gather_deadline and not stop_event.is_set():
                        await asyncio.sleep(0.05)
                    await asyncio.to_thread(send_sig, {'type': my_pc.localDescription.type, 'sdp': boost_sdp_bitrate(my_pc.localDescription.sdp)})

                def poll_sig():
                    r = shttp.post(base + 'signal', data=b'', timeout=(2, 4), allow_redirects=False)
                    return r.status_code, r.content

                try:
                    while not stop_event.is_set():
                        try:
                            code, body = await asyncio.to_thread(poll_sig)
                        except Exception:
                            await asyncio.sleep(0.4)
                            continue
                        if code in (403, 404, 410) or body == b'W':
                            break
                        if code == 204 or not body:
                            continue
                        for line in body.decode('utf-8', 'ignore').splitlines():
                            line = line.strip()
                            if not line:
                                continue
                            try:
                                msg = json.loads(line)
                            except Exception:
                                continue
                            if msg.get('type') == 'offer' and msg.get('sdp'):
                                try:
                                    await handle_offer(msg['sdp'])
                                except Exception:
                                    await close_pc()
                                    try:
                                        await asyncio.to_thread(send_sig, {'type': 'unavailable'})
                                    except Exception:
                                        pass
                            elif msg.get('type') == 'fallback':
                                await close_pc()
                finally:
                    await close_pc()

            asyncio.run(run_rtc())
        finally:
            webrtc_active.clear()
            webrtc_audio_active.clear()
            shttp.close()

    th = threading.Thread(target=worker, daemon=True)
    th.start()
    return th


@contextmanager
def call_signal(name):
    if os.name != 'nt':
        yield lambda: None
        return
    import ctypes
    from ctypes import wintypes
    kernel = ctypes.WinDLL('kernel32', use_last_error=True)
    kernel.CreateEventW.argtypes = [ctypes.c_void_p, wintypes.BOOL, wintypes.BOOL, wintypes.LPCWSTR]
    kernel.CreateEventW.restype = wintypes.HANDLE
    kernel.SetEvent.argtypes = [wintypes.HANDLE]
    kernel.ResetEvent.argtypes = [wintypes.HANDLE]
    kernel.CloseHandle.argtypes = [wintypes.HANDLE]
    handle = kernel.CreateEventW(None, True, False, 'Local\\ClassBoardCall' + name)
    try:
        yield lambda: kernel.SetEvent(handle) if handle else None
    finally:
        if handle:
            kernel.ResetEvent(handle)
            kernel.CloseHandle(handle)


# 通话结束、配置重载和临时网络失败需要分别处理，避免旧会话继续占用采集设备。
def stream_call(base, key, sid=None, mode='V', source='camera', script_mtime=None, ready=None, connected=None):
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
        if not re.fullmatch('[0-9a-f]{32}', sid):
            raise ValueError('无效的通话服务会话')
        if ready:
            ready()
    http.headers['X-Device-Session'] = sid

    captured, speaker = bytearray(), bytearray()
    lock = threading.Lock()
    script_path = Path(__file__).resolve()
    stop_workers = threading.Event()
    webrtc_active = threading.Event()
    webrtc_audio_active = threading.Event()
    feed = CameraFeed(source=source)
    video_thread = None
    rtc_thread = None

    def start_media_workers(video_mode):
        nonlocal video_thread, rtc_thread
        if rtc_thread is None:
            rtc_thread = start_webrtc_worker(base, key, sid, video_mode, feed, captured, speaker, lock, stop_workers, webrtc_active, webrtc_audio_active)
        if not video_mode or video_thread is not None:
            return

        def worker():
            vhttp = requests.Session()
            vhttp.headers['X-Device-Key'] = key
            vhttp.headers['X-Device-Session'] = sid
            tier = 1
            fast_streak = 0
            try:
                if not feed.ensure_started():
                    return
                last_seq = -1
                was_rtc = False
                while not stop_workers.is_set():
                    if webrtc_active.is_set():
                        was_rtc = True
                        stop_workers.wait(0.2)
                        continue
                    if was_rtc:
                        was_rtc = False
                        last_seq = -1
                    started = time.monotonic()
                    try:
                        if source == 'desktop':
                            jpg = desktop_frame(tier)
                        else:
                            f, seq = feed.latest(last_seq, 0.20)
                            if f is None or seq == last_seq or stop_workers.is_set() or webrtc_active.is_set():
                                continue
                            started = time.monotonic()
                            last_seq = seq
                            jpg = encode_frame(feed.cv2, f, tier)
                    except Exception:
                        jpg = b''
                    if not jpg:
                        stop_workers.wait(0.15)
                        continue
                    try:
                        r = vhttp.post(base + 'video', data=jpg, timeout=(2, 4), allow_redirects=False)
                    except Exception:
                        tier = min(len(VIDEO_TIERS) - 1, tier + 1)
                        fast_streak = 0
                        stop_workers.wait(0.35)
                        continue
                    if r.status_code in (403, 404, 410) or r.content in (b'A', b'W'):
                        return
                    elapsed = time.monotonic() - started
                    # 正常链路优先流畅度。发送明显慢于目标时逐档降低 JPEG 成本。
                    camera = source != 'desktop'
                    if elapsed > (0.14 if camera else 0.65):
                        tier = min(len(VIDEO_TIERS) - 1, tier + 1)
                        fast_streak = 0
                    elif elapsed < (0.045 if camera else 0.28):
                        fast_streak += 1
                        if fast_streak >= 4 and tier > 0:
                            tier -= 1
                            fast_streak = 0
                    else:
                        fast_streak = 0
                    target_gap = CAMERA_GAPS[tier] if camera else VIDEO_TIERS[tier][3]
                    wait = max(0.001 if camera else 0.015, target_gap - elapsed)
                    if elapsed > 1.1:
                        wait = max(wait, 0.25)
                    stop_workers.wait(wait)
            finally:
                vhttp.close()

        video_thread = threading.Thread(target=worker, daemon=True)
        video_thread.start()

    try:
        with ExitStack() as stack:
            active = False
            split_supported = True
            legacy_last_video = 0.0
            if direct:
                open_audio(stack, captured, speaker, lock)
                active = True
                start_media_workers(mode == 'V')
            next_tick = time.monotonic()
            while True:
                if active and webrtc_audio_active.is_set():
                    # WebRTC carries all audio & video directly; only send lightweight keep-alive heartbeat.
                    data = post('audio', b'\x00\x00', allow_404=True)
                    if data == b'W':
                        if direct:
                            raise SessionEnded()
                    elif data is not None and connected:
                        connected()
                        connected = None
                    stop_workers.wait(1.2)
                    next_tick = time.monotonic()
                    continue
                with lock:
                    chunk = bytes(captured[:16000])
                    del captured[:len(chunk)]
                jpg = b''
                if active and not split_supported and not webrtc_active.is_set():
                    now_t = time.monotonic()
                    if now_t - legacy_last_video >= 0.35:
                        legacy_last_video = now_t
                        if source == 'desktop':
                            jpg = desktop_frame(2)
                        elif feed.ensure_started():
                            f, _ = feed.latest()
                            jpg = encode_frame(feed.cv2, f, 2)
                started = time.monotonic()
                if split_supported:
                    data = post('audio', struct.pack('>H', len(chunk)) + chunk, allow_404=True)
                    if data is None:
                        split_supported = False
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
                    if split_supported:
                        start_media_workers(want_video)
                    elif want_video:
                        feed.ensure_started()
                if connected:
                    connected()
                    connected = None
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
        stop_workers.set()
        if video_thread is not None:
            video_thread.join(timeout=1.5)
        if rtc_thread is not None:
            rtc_thread.join(timeout=2.0)
        feed.close()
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
            with call_signal('Ready') as ready, call_signal('StationLive') as connected:
                stream_call(base, key, sid=None, mode='V', source=source, script_mtime=mtime,
                            ready=ready, connected=connected)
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
            with call_signal('DirectLive') as connected:
                stream_call(base, key, sid=args.session, mode=args.mode, source=args.source, connected=connected)
        except SessionEnded:
            pass
        return

    mutex = acquire_mutex('Local\\ClassBoardCallStation')
    if mutex is False:
        return
    run_standby(source=args.source)


if __name__ == '__main__':
    main()

