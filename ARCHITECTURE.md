# ClassBoard 软件架构

ClassBoard 以教室为资源边界。教师控制端选择教室并发出请求，Windows 白板负责实际播放、采集、定时执行和现场反馈。学校 Linux 服务验证权限、转发请求并保存需要跨设备读取的数据。

## 模块与数据归属

| 模块 | 职责与源码入口 |
| --- | --- |
| 教师控制端 | [原生 iOS](iOS/ClassBoard/Sources/BoardApp.swift)、[Android](Android)、[Windows](Windows-Teacher)、[浏览器](Linux/teacher.html) 提供各自的操作界面，共用教室操作语义。iOS 预览页与全屏页共享监听、鼠标模式和操控状态。 |
| 学校 Linux 服务 | [路由](Linux/native/routes.c) 处理账号与教室接口，[中转](Linux/native/relay.c) 管理白板设备会话、命令和回执，[存储](Linux/native/storage.c) 管理 SQLite，[通话](Linux/native/calls.c) 管理信令与媒体中转。 |
| Windows 白板 | [主进程](Windows-Receiver/source/board.c) 管理展示与桌面入口，[云连接](Windows-Receiver/source/cloud.h) 主动连接学校服务器，[直连服务](Windows-Receiver/source/server.h) 接受局域网操作。任务和待发送事件保存在白板本地。 |
| 白板消息窗口 | [独立窗口](Windows-Receiver/source/message_window.h) 与接收端共用进程、设备连接和发件队列。[桌面快捷方式](Windows-Receiver/source/startup.h) 通过 `--message` 打开窗口。发件听写在本机录音并复用离线语音识别引擎，识别结果进入草稿，再按原有文字消息流程发送。 |

[Scriptable](Scriptable) 保留 v3.6.10 历史源码。后续 iPhone 控制端由原生 iOS App 提供。

iOS 的 Siri 快捷指令将操作交给前台界面。切班读取本机班级列表，发送经用户确认后复用现有白板文字投递接口。

Android 桌面快捷方式进入前台教师界面。选班和口述正文使用系统语音输入，确认发送后复用白板文字接口。学校网页由外部浏览器打开。

## 主要通信路径

1. **学校模式**。教师通过 HTTPS 登录，服务器按账号列出已授权教室。教师提交命令后，白板通过出站设备会话轮询领取、执行并回传结果。媒体更新使用修订号检测并发覆盖。
2. **局域网模式**。控制端通过白板配对码取得本地会话，直接访问白板 HTTP 接口。账号收件箱、Bark 等学校服务功能依赖学校 HTTPS 连接。
3. **桌面预览与监听**。iOS 在学校模式优先请求二进制 JPEG 帧，相同帧可复用，旧接收端可回退到 Base64 帧。电脑声音和教室麦克风通过独立的 PCM 请求选择。远程输入将视频内容区域坐标映射到白板桌面。
4. **现场通话**。教师端和白板端通过学校服务交换信令，优先协商 WebRTC，可使用 TURN。协商失败时可通过 HTTPS 传输音视频。iOS 实时视频采用仅视频的 WebRTC 协商和独立 HTTPS 音频，以便按手机麦克风开关选择播放或双工音频会话。
5. **白板发件与任务反馈**。消息先进入白板本地队列，连接可用时上传事件。服务端按教室和事件 ID 去重，教师控制端按学校账号的授权列表读取各班收件箱，将消息按服务器序号倒序合并；部分班级读取失败时保留其他结果。外观和字号由客户端本地保存。已配置 Bark 的账号可收到后台提醒，通知包含班级名称和消息正文。

协议字段、音频掩码、回执格式和兼容规则见[接口与兼容性](docs/protocol.md)。工具链与模块入口见[开发与构建](docs/development.md)，部署单元与升级流程见[部署与发布](docs/deployment.md)。
