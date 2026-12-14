"""真实本地 WebRTC 协商与解码测试，不使用摄像头、外部 STUN 或 TURN 服务。"""
import asyncio
from fractions import Fraction
from pathlib import Path
import runpy
import av
from aiortc import RTCPeerConnection, RTCConfiguration, VideoStreamTrack

worker = runpy.run_path(str(Path(__file__).resolve().parents[1]/'Windows-Receiver/ClassBoardCall.py'))


async def check():
    config = RTCConfiguration(iceServers=[])
    offerer = RTCPeerConnection(config)
    answerer = RTCPeerConnection(config)
    received = asyncio.Queue()
    offerer.on('track', received.put_nowait)
    try:
        offerer.addTransceiver('video', direction='recvonly')
        await offerer.setLocalDescription(await offerer.createOffer())
        video = worker['prefer_call_video'](answerer, VideoStreamTrack())
        await answerer.setRemoteDescription(offerer.localDescription)
        worker['configure_call_encoder'](video)
        assert video._codecs[0].mimeType.lower() == 'video/h264'
        await answerer.setLocalDescription(await answerer.createAnswer())
        await offerer.setRemoteDescription(answerer.localDescription)
        track = await received.get()
        for _ in range(30):
            frame = await track.recv()
            assert (frame.width, frame.height) == (640, 480)
        encoder = video.sender._RTCRtpSender__encoder
        print('PASS: 30 decoded H264 frames using', encoder.codec.name)
    finally:
        await asyncio.gather(offerer.close(), answerer.close())


# 模拟当前机器不存在所选硬件，验证首帧当场切回软件编码。
encoder = worker['call_h264_encoder']()
encoder.backends = ['missing-hardware']
frame = av.VideoFrame(320, 240, 'yuv420p')
frame.pts, frame.time_base = 3, Fraction(1, 15)
packets, stamp = encoder.encode(frame)
assert packets and stamp == 18000 and encoder.codec.name == 'libx264'
asyncio.run(asyncio.wait_for(check(), timeout=30))
