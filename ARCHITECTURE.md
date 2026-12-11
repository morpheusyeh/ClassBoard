# ClassBoard 软件架构

ClassBoard 以教室为资源边界。教师控制端选择教室并发出请求，Windows 白板负责实际播放、采集、定时执行和现场反馈。学校 Linux 服务验证权限、转发请求并保存需要跨设备读取的数据。

## 模块与数据归属

| 模块 | 职责与源码入口 |
| --- | --- |
| 教师控制端 | [原生 iOS](iOS/ClassBoard/Sources/BoardApp.swift)、[Android](Android)、[Windows](Windows-Teacher)、[浏览器](Linux/teacher.html) 提供各自的操作界面，共用教室操作语义。iOS 预览页与全屏页共享监听、鼠标模式和操控状态。 |
| 学校 Linux 服务 | [路由](Linux/native/routes.c) 处理账号与教室接口，[中转](Linux/native/relay.c) 管理白板设备会话、命令和回执，[存储](Linux/native/storage.c) 管理 SQLite，[通话](Linux/native/calls.c) 管理信令与媒体中转。 |
| Windows 白板 | [主进程](Windows-Receiver/source/board.c) 管理展示与桌面入口，[云连接](Windows-Receiver/source/cloud.h) 主动连接学校服务器，[直连服务](Windows-Receiver/source/server.h) 接受局域网操作。任务和待发送事件保存在白板本地。 |
| 白板消息窗口 | [独立窗口](Windows-Receiver/source/message_window.h) 与接收端共用进程、设备连接和发件队列。[桌面快捷方式](Windows-Receiver/source/startup.h) 通过 `--message` 打开窗口。发件听写在本机录音并复用离线语音识别引擎，识别结果进入草稿，再按原有文字消息流程发送。 |

[Scriptable](Scriptable) 保留 v3.6.10 历史源码。后续 iPhone 控制端由原生 iOS App 提供。Android 原生端暂停维护，服务端继续兼容已有 Android APK。

教师端的近期录音保存在当前会话，点保存时导出 WAV。Windows 实时视频的程序内全屏直接调整工作台布局，继续使用现有视频视图和通话状态。

白板原图由发件窗口联网直传，SQLite 将图片和消息序号关联。教师从授权教室下载原文件。每个教室保留最近 12 张图片，文字消息沿用原有保留规则。

白板在本机编辑待发图片。应用编辑才替换待发文件，之后仍走原图附件接口。裁剪坐标按源像素计算，图片预览的缩放不影响输出尺寸。

白板发件权限按教室写入 SQLite。服务端拒绝已禁止教室的手动文字和图片发件，并通过白板轮询响应头同步禁止状态。白板发件窗口使用最后一次同步的状态。定时任务反馈走独立事件入口。

教师端回复从原消息绑定的教室发出，服务端校验消息归属，写入独立的 SQLite 回复表。白板「发给教师」窗口可见时按设备配置读取回复，发件开关只影响学生发件。新版白板在设备轮询头上报告发消息窗口可见性。教师端在回复时按原教室读取状态，显式选择全屏展示时复用原有文字展示通道。iOS 通过 Speech 框架听写，Windows 教师端通过 .NET Framework 的 System.Speech，网页使用浏览器支持的语音识别。听写只填充本地草稿。

Windows 教师端每次打开桌面预览时协商分辨率。支持时优先请求 `hdframe3`，旧版使用 `hdframe2` 或 `hdframe`。教师端分别处理教室离线、取帧超时和接收端版本不兼容。

iOS 应用从 SwiftUI 的 WindowGroup 应用主题和动态字号，应用内表单、导航及消息窗口复用同一套外观组件。Windows 教师端的 [外观模块](Windows-Teacher/source/Appearance.cs) 向 WinForms 主界面和自绘应用窗口应用主题与字号。Windows 白板的 [外观头文件](Windows-Receiver/source/appearance.h) 为 Win32 管理、展示、发件和更新窗口提供共用绘制。媒体数据和教室通信沿用各端既有接口。

iOS 文字页与媒体页共用内嵌白板画面组件。文字页展开时按当前教室拉取画面，收起、切换栏目或进入全屏预览时停止内嵌请求。iOS 的 Siri 快捷指令将操作交给前台界面。切班读取本机班级列表，发送经用户确认后复用现有白板文字投递接口。

Android 桌面快捷方式进入前台教师界面。选班和口述正文使用系统语音输入，确认发送后复用白板文字接口。学校网页由外部浏览器打开。

管理后台从 Linux 服务端 ZIP 的 `Linux/VERSION`、Windows 教师端和白板端 ZIP 的 `ClassBoard.VERSION` 读取版本。发布时校验版本文件格式，下载列表使用包内版本。服务端解析 iOS 主 App 的 Info.plist、Android APK 的 manifest、Scriptable 文档中的 APP_VERSION 和可选语音模型版本文件。历史已记录的版本仍可显示。

## 主要通信路径

1. **学校模式**。教师通过 HTTPS 登录，服务器按账号列出已授权教室。教师提交命令后，白板通过出站设备会话轮询领取、执行并回传结果。媒体更新使用修订号检测并发覆盖。
2. **局域网模式**。控制端通过白板配对码取得本地会话，直接访问白板 HTTP 接口。账号收件箱、Bark 等学校服务功能依赖学校 HTTPS 连接。
3. **桌面预览与监听**。手机在学校模式协商后优先请求原尺寸二进制 JPEG 帧，相同帧可复用，旧接收端可回退到 Base64 帧。电脑声音和教室麦克风通过独立的 PCM 请求选择。远程输入根据缩放和偏移后的画面映射到白板桌面。浏览手势留在客户端。中转优先处理可越过排队预览帧的操控请求，接收端检查 Windows 输入投递结果。
4. **现场通话**。教师端和白板端通过学校服务交换信令，优先协商 WebRTC，可使用 TURN。协商失败时可通过 HTTPS 传输音视频。iOS 实时视频采用仅视频的 WebRTC 协商和独立 HTTPS 音频，以便按手机麦克风开关选择播放或双工音频会话。
5. **白板发件与任务反馈**。消息先进入白板本地队列，连接可用时上传事件。服务端按教室和事件 ID 去重，教师控制端按学校账号的授权列表读取各班收件箱，将消息按服务器序号倒序合并；部分班级读取失败时保留其他结果。外观和字号由客户端本地保存。已配置 Bark 的账号可收到后台提醒，通知包含班级名称和消息正文。

协议字段、音频掩码、回执格式和兼容规则见[接口与兼容性](docs/protocol.md)。工具链与模块入口见[开发与构建](docs/development.md)，部署单元与升级流程见[部署与发布](docs/deployment.md)。
