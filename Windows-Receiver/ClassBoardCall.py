"""Windows classroom station. Device capture lives in a disposable child process."""
import configparser
import ctypes
from ctypes import wintypes
import multiprocessing as mp
import os
from pathlib import Path
import queue
import struct
import threading
import time
import tkinter as tk
from tkinter import messagebox, ttk

ROOT = Path(__file__).resolve().parent
TITLE = 'ClassBoard · 实时通话状态'

class SessionEnded(Exception):
    pass

def desktop_frame():
    from PIL import ImageGrab
    import io
    frame = ImageGrab.grab(all_screens=False).convert('RGB')
    frame.thumbnail((1280, 800))
    for quality in (68, 46, 30):
        stream = io.BytesIO()
        frame.save(stream, format='JPEG', quality=quality)
        if stream.tell() <= 60000:
            return stream.getvalue()
        frame.thumbnail((max(1, frame.width*3//4), max(1, frame.height*3//4)))
    return b''

def call_worker(video_allowed, events, controls):
    import requests
    import sounddevice as sd
    from contextlib import ExitStack
    secrets = configparser.ConfigParser(interpolation=None)
    raw=(ROOT / 'ClassBoard-server.ini').read_bytes()
    secrets.read_string(raw.decode('utf-16' if raw.startswith((b'\xff\xfe',b'\xfe\xff')) else 'utf-8-sig'))
    cfg = secrets['server']
    from ipaddress import IPv4Address
    host = IPv4Address(cfg['Host'])
    import re
    room = cfg['Room']
    if not re.fullmatch('[a-z0-9-]{1,31}', room):
        raise ValueError('教室编号无效')
    base = f"https://{host}:{cfg.getint('Port',443)}/b/{room}/station/"
    http = requests.Session()
    http.headers['X-Device-Key'] = cfg['BoardKey']
    def post(action, data):
        r = http.post(base+action,data=data,timeout=(2,3),allow_redirects=False)
        if action=='media' and r.status_code==410:
            raise SessionEnded()
        if r.status_code != 200:
            raise ValueError({403:'教室授权无效',409:'教室已有会话',410:'通话已结束或等待超时'}.get(r.status_code,'连接失败'))
        return r.content
    sid = post('arm', b'V' if video_allowed else b'A').decode()
    http.headers['X-Device-Session'] = sid
    events.put(('armed',sid))
    captured, speaker = bytearray(), bytearray()
    lock = threading.Lock()
    def duplex(indata,outdata,frames,timing,status):
        with lock:
            captured.extend(indata)
            del captured[:-16000]
            n=min(len(outdata),len(speaker))
            outdata[:n]=bytes(speaker[:n])
            outdata[n:]=bytes(len(outdata)-n)
            del speaker[:n]
    try:
        active=False
        with ExitStack() as stack:
            cam=None
            desktop=False
            while True:
                try:
                    if controls.get_nowait()=='end':break
                except queue.Empty:pass
                with lock:
                    chunk=bytes(captured);captured.clear()
                jpg=b''
                if desktop:
                    # Capture only after the visible classroom indicator acknowledges local consent.
                    jpg=desktop_frame()
                elif cam is not None:
                    ok,frame=cam.read()
                    if not ok:raise RuntimeError('摄像头已断开')
                    for limit,quality in ((1280,86),(1280,72),(960,70),(640,68),(480,55),(320,48)):
                        scale=min(1.0,limit/max(frame.shape[:2]))
                        view=frame if scale==1 else cv2.resize(frame,(max(1,round(frame.shape[1]*scale)),max(1,round(frame.shape[0]*scale))),interpolation=cv2.INTER_AREA)
                        ok,j=cv2.imencode('.jpg',view,[cv2.IMWRITE_JPEG_QUALITY,quality])
                        if ok and len(j)<=60000:
                            jpg=j.tobytes()
                            break
                data=post('media',struct.pack('>H',len(chunk))+chunk+jpg)
                events.put(('tick',None))
                if data==b'W':
                    time.sleep(.32);continue
                if len(data)<3 or data[:1] not in (b'A',b'V'):raise ValueError('服务器数据异常')
                if not active:
                    video=data[:1]==b'V'
                    if video and not video_allowed:raise ValueError('摄像头未授权')
                    events.put(('opening',video))
                    if controls.get(timeout=2)!='visible':break
                    desktop=video and video_allowed=="desktop"
                    if video and not desktop:
                        import cv2
                        cam=cv2.VideoCapture(0,cv2.CAP_DSHOW)
                        stack.callback(cam.release)
                        cam.set(cv2.CAP_PROP_FRAME_WIDTH,1280)
                        cam.set(cv2.CAP_PROP_FRAME_HEIGHT,720)
                        if not cam.isOpened():raise RuntimeError('无法打开默认摄像头')
                    stack.enter_context(sd.RawStream(samplerate=16000,blocksize=640,channels=1,dtype='int16',callback=duplex))
                    active=True;events.put(('live',video))
                n=int.from_bytes(data[1:3],'big')
                with lock:
                    speaker.extend(data[3:3+n]);del speaker[:-16000]
                time.sleep(.11)
    finally:
        try:post('end',b'')
        except Exception:pass
        http.close()

def worker(video,events,controls,heartbeat,deadline=0):
    def watch_visible_ui():
        parent=mp.parent_process()
        while True:
            time.sleep(.3)
            if not parent.is_alive() or time.monotonic()-heartbeat.value>3 or (deadline and time.monotonic()>=deadline):
                os._exit(1)
    threading.Thread(target=watch_visible_ui,daemon=True).start()
    try:
        while True:
            try:
                call_worker(video,events,controls)
                break
            except SessionEnded:
                if not deadline or time.monotonic()>=deadline:break
                events.put(('waiting',None))
                try:
                    if controls.get(timeout=.15)=='end':break
                except queue.Empty:pass
    except Exception as exc:events.put(('error',str(exc)))
    finally:events.put(('done',None))

class Station:
    def __init__(self,root):
        self.root=root;self.proc=None;self.closing=False;self.reason=''
        self.user32=ctypes.windll.user32
        self.user32.FindWindowW.argtypes=[wintypes.LPCWSTR,wintypes.LPCWSTR]
        self.user32.FindWindowW.restype=wintypes.HWND
        self.user32.MonitorFromWindow.argtypes=[wintypes.HWND,wintypes.DWORD]
        self.user32.MonitorFromWindow.restype=wintypes.HANDLE
        self.user32.GetMonitorInfoW.argtypes=[wintypes.HANDLE,ctypes.c_void_p]
        self.user32.SetWindowPos.argtypes=[wintypes.HWND,wintypes.HWND,ctypes.c_int,ctypes.c_int,ctypes.c_int,ctypes.c_int,wintypes.UINT]
        root.title('课堂白板 · 现场通话');root.protocol('WM_DELETE_WINDOW',self.close)
        self.status=tk.StringVar(value='麦克风和摄像头已关闭')
        self.camera=tk.BooleanVar()
        self.source=tk.StringVar(value="摄像头")
        self.setup=ttk.Frame(root,padding=12);self.setup.pack()
        ttk.Checkbutton(self.setup,text='本次允许共享所选画面及麦克风',variable=self.camera).pack(anchor='w')
        ttk.Combobox(self.setup,textvariable=self.source,values=('摄像头','白板桌面（主屏幕）'),state='readonly').pack(fill='x')
        ttk.Button(self.setup,text='允许下一次通话（5 分钟内）',command=self.arm).pack(fill='x')
        ttk.Button(self.setup,text='开启本节课通话（45 分钟）',command=lambda:self.arm(45)).pack(fill='x')
        self.bar=ttk.Frame(root);self.bar.pack(fill='x')
        ttk.Label(self.bar,textvariable=self.status,font=('Microsoft YaHei UI',11)).pack(side='left',padx=8)
        self.end=ttk.Button(self.bar,text='结束',command=self.cancel)
        self.root.after(80,self.poll)
    def place(self):
        class Info(ctypes.Structure):
            _fields_=[('size',wintypes.DWORD),('monitor',wintypes.RECT),('work',wintypes.RECT),('flags',wintypes.DWORD)]
        home=self.user32.FindWindowW('ClassBoardLocalWindowV1','课堂白板 · 电脑接收端')
        m=Info();m.size=ctypes.sizeof(m)
        monitor=self.user32.MonitorFromWindow(home,1)
        if not self.user32.GetMonitorInfoW(monitor,ctypes.byref(m)):raise OSError('无法定位白板屏幕')
        h=max(self.bar.winfo_reqheight()+4,34)
        wrapper=self.user32.FindWindowW(None,TITLE) or int(self.root.wm_frame(),0)
        if not self.user32.SetWindowPos(wrapper,-1,m.monitor.left,m.monitor.bottom-h,m.monitor.right-m.monitor.left,h,0x0010):
            raise OSError('无法显示现场通话状态栏')
    def arm(self,minutes=0):
        if self.proc:return
        self.deadline=time.monotonic()+minutes*60 if minutes else 0
        self.until=time.strftime('%H:%M',time.localtime(time.time()+minutes*60)) if minutes else ''
        self.setup.pack_forget();self.end.pack(side='right',padx=8)
        self.root.overrideredirect(True);self.root.title(TITLE)
        self.root.attributes('-topmost',True);self.root.update_idletasks();self.place()
        self.status.set('连接中 · 麦克风和摄像头已关闭')
        self.events=mp.Queue();self.controls=mp.Queue();self.last=time.monotonic()
        self.reason='';self.stopping=0
        self.heartbeat=mp.Value("d",time.monotonic(),lock=False)
        self.proc=mp.Process(target=worker,args=(("desktop" if self.source.get().startswith("白板桌面") else "camera") if self.camera.get() else False,self.events,self.controls,self.heartbeat,self.deadline),daemon=True)
        self.proc.start()
    def cancel(self):
        if self.proc and not self.stopping:
            self.stopping=time.monotonic();self.controls.put('end')
            self.status.set('正在关闭通话设备…')
    def close(self):
        if self.proc:self.closing=True;self.cancel()
        else:self.root.destroy()
    def reset(self):
        self.proc.join();self.proc.close();self.proc=None
        self.events.close();self.controls.close()
        if self.closing:self.root.destroy();return
        self.root.overrideredirect(False);self.root.attributes('-topmost',False)
        self.root.title('课堂白板 · 现场通话');self.end.pack_forget()
        self.setup.pack(before=self.bar);self.root.geometry('+80+80');self.root.geometry('')
        self.camera.set(False);self.status.set('麦克风和摄像头已关闭')
        if self.reason:messagebox.showinfo('通话已结束',self.reason)
    def poll(self):
        try:self.poll_once()
        except Exception as exc:
            if self.proc and self.proc.is_alive():
                self.proc.terminate();self.proc.join()
            self.reason=str(exc)
            if self.proc:self.reset()
            if not self.closing:self.root.after(100,self.poll)
    def poll_once(self):
        if self.proc:
            self.heartbeat.value=time.monotonic()
            if self.deadline and time.monotonic()>=self.deadline:self.cancel()
            while True:
                try:kind,v=self.events.get_nowait()
                except queue.Empty:break
                self.last=time.monotonic()
                if self.stopping:continue
                suffix=' · 至 '+self.until if self.until else ''
                if kind in ('armed','waiting'):self.status.set('等待教师接通 · 麦克风和摄像头已关闭'+suffix)
                elif kind in ('opening','live'):
                    mode=('麦克风和'+self.source.get()) if v else '麦克风'
                    self.status.set(('正在开启' if kind=='opening' else '通话中 · 已开启')+mode+suffix)
                    if kind=='opening':
                        self.root.update_idletasks();self.place();self.controls.put('visible')
                elif kind=='error':self.reason=v
            if not self.proc.is_alive():
                self.reset()
                if self.closing:return
            else:
                self.place()
                if time.monotonic()-self.last>6 and not self.stopping:
                    self.reason='设备或网络超时';self.cancel()
                if self.stopping and time.monotonic()-self.stopping>.35:self.proc.terminate()
        self.root.after(100,self.poll)

if __name__=='__main__':
    mp.freeze_support()
    ctypes.windll.user32.SetProcessDPIAware()
    kernel=ctypes.windll.kernel32
    kernel.CreateMutexW.argtypes=[ctypes.c_void_p,wintypes.BOOL,wintypes.LPCWSTR]
    kernel.CreateMutexW.restype=wintypes.HANDLE
    mutex=kernel.CreateMutexW(None,False,'Local\\ClassBoardCallStation')
    if kernel.GetLastError()==183:
        raise SystemExit('现场通话窗口已打开')
    root=tk.Tk();Station(root);root.mainloop()
