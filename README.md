<div align="center">

# ClassBoard 课堂白板

**面向多教室场景的全端远程通知、多媒体展示、远程桌面操控与高清实时音视频协同系统**

[![Release](https://img.shields.io/github/v/release/morpheusyeh/ClassBoard?label=Release&color=176754)](https://github.com/morpheusyeh/ClassBoard/releases)
[![Server](https://img.shields.io/badge/Server-Linux%20C11%20%2B%20systemd-183e35)](#1-linux-服务端安装)
[![Receiver](https://img.shields.io/badge/Whiteboard-Windows%20x64-115f64)](#2-windows-白板接收端安装)
[![Clients](https://img.shields.io/badge/Clients-Web%20%7C%20Windows%20%7C%20iOS%20%7C%20Android-20573f)](#3-教师控制端安装与接入)

[核心功能](#-核心功能) · [系统架构](#-系统架构) · [安装部署](#-安装与部署步骤) · [下载中心与在线升级](#-下载中心与在线升级) · [本地构建](#-本地编译与测试) · [常见问题](#-常见问题排查)

</div>

**v3.6.14 附件更新**　右键托盘图标，选择「隐藏托盘图标」即可直接隐藏。再次启动白板主程序并输入教师管理密码可恢复窗口。选择退出仍须验证密码。局域网连续传输自动复用可用连接。看白板开启操控后加快取帧。短暂掉线时等待新画面，未确认的点击不会自动重发。

**v3.6.14 高清预览**　看白板时，画面小范围变化可只传变化区域。耗时栏同时显示本次取帧时间和平滑均值。Windows 白板仍可在主窗口或托盘右键菜单手动检查升级。详见[网络说明](docs/network-performance.md)和[测试记录](docs/verification.md)。

学校服务器可在运行期间[备份数据库](docs/deployment.md#数据库备份与恢复)，恢复前必须停服。iOS、Windows 教师端和网页端看白板时显示本次取帧耗时。

白板手动升级可从主窗口或托盘右键菜单选择「检查并安装更新」。自动升级遇到新版启动失败时会暂停该包的自动重试，手动检查仍可重新下载并核对安装内容。

iOS 对话默认显示最近 30 条，点顶部省略号继续展开。学校管理员可在后台展开「服务器运行状态」查看磁盘、数据库和推送积压。开发者可运行 [本地回归脚本](tests/regression.sh)。

学校账号新增授权后，教师端自动同步班级并保留当前选择。退出登录后，仍在途的班级同步结果会被丢弃。

**本地未发布改动**　Android 和 iOS 的「白板画面」会根据直连状态、画质和画面变化调节刷新频率。「实时通话」独立调节视频质量。详见[各档目标与实测方法](docs/network-performance.md)。

开发者可按[功能查找源码注释和对应测试](docs/development.md#按功能查找源码注释)。

---

## 快速开始

**v3.6.17** 支持即时免打扰、教师注册及自主管理教室。先升级 Linux 服务端，再升级控制端。立即开启会保留每日时段，选择全部关闭会同时清除两种设置。

Android 离线听写时请保持页面在前台。切换应用或锁屏后本次听写取消，返回时可重新发起。

iOS「白板画面」下方可分别监听电脑声音和教室麦克风，点「操控白板」切换操作模式，点「全屏」放大预览。「退出展示」在「更多」菜单中。

Android 和 Windows 教师端新注册或登录后若没有教室，可直接在「设置 → 账户管理」创建首个学校教室。

**v3.6.15**　iOS 视频通话保留自动选择，可手动指定 HTTPS 或 WebRTC。通话和白板消息从左边缘右滑返回，底栏左右滑动切页。发送文件前确认文件名、大小和目标教室。白板摄像头的帧率目标与降档条件见[网络性能](docs/network-performance.md)。

| 使用场景 | 第一步 | 详细说明 |
| --- | --- | --- |
| 学校首次部署 | 安装 Linux 服务，在管理后台建立教室并为教师账号分配教室 | [部署与备份](docs/deployment.md) |
| 教室白板 | 首装选 `ClassBoard-Windows-Receiver.zip`，已有语音资源时可用 `ClassBoard-Windows-Receiver-Light.zip` 更新 | [白板安装](#2-windows-白板接收端安装) |
| 教师上课 | 访问学校的 `/teacher`，或安装 [iPhone](iOS/安装说明.md)、[Android](Android/使用说明.txt)、[Windows](Windows-Teacher/使用说明.txt) 客户端。登录后先核对班级 | [教师端接入](#3-教师控制端安装与接入) |
| 开发与联调 | 编译 Linux 服务，用临时教室验证权限、轮询、音频和文件分块 | [开发](docs/development.md) · [回归测试](docs/verification.md) · [当前进度](PROGRESS.md) |

当前维护 Linux 服务与网页、Windows 白板和教师端、原生 iOS 与原生 Android（已恢复维护，对齐 iOS v3.6.15 功能并内置安卓原生信息推送）。iPhone Scriptable 停留在 v3.6.10。本文描述当前源码，已发布包的功能以对应版本的[变更记录](CHANGELOG.md)为准。

## ✨ 核心功能

- iOS「媒体 → 图片」右侧可直接讲话，拖动和缩放图片时保持讲话。语音页的麦克风图标位于录音按钮右边。本地语音最长 10 分钟。
- 控制端拍照或选图后，发送前可先「左旋 / 右旋」90° 调整方向；白板展示图片时也可从 iOS「调整白板图片」、Windows 教师端或网页端远程控制白板「左旋 / 右旋」。
- iOS 原生端支持从系统「文件」、微信、照片等 App 的分享/打开方式直接选择「课堂白板」，照片、音频与文件会分别导入「媒体」对应页待确认发送；「设置 → 通知」提供默认关闭的「后台刷新与本地通知」，与秒级推送的 Bark 通知并存。

- iOS「发送文字」在字数统计下方显示可清除的课堂反馈，「请学生回应」位于听写按钮右侧。Windows 教师端在「账号连接 → 外观 → 菜单字号」选择跟随界面或 12、14、16 磅。
- 清空对话时，先进入目标班级。iOS 点右上角垃圾桶，Windows 教师端和网页教师端点「清空对话」。确认后，同一教师账号的设备刷新后生效。白板在「发给教师 → 教室对话」单独清空。其他账号、其他班级和已保存的文件不受影响。
- 文件发送支持局域网直传 2048 MiB、学校中转 512 MiB。请先更新服务端和接收端。具体步骤见[部署说明](docs/deployment.md)。

- iOS 从「切换班级 → 设置 → 退出登录」移除当前学校会话，保留其他学校和局域网配对。
- 教师端可复制、粘贴草稿。iOS 长按消息、Windows 教师端右键消息、网页端选中文字即可复制。白板可在对话记录和全屏文字上复制内容，点「打开链接」访问网页，多条网址可选。

| 模块 | 能力说明 |
| --- | --- |
| **白板消息与教师回复** | iOS 原生及 Windows 教师端可在班级对话底部输入回复、听写并查看白板发件窗口状态。默认发到白板「发给教师」窗口，也可全屏展示给全班。白板的对话以大字号和本地时间显示，iOS、Windows 和网页教师端可看到已读或展示状态，也可从前台消息弹窗快捷回复。 |
| **文字通知、语音播报与离线字幕** | 全屏展示文字并支持离线中文语音朗读（自定义字号、字体、颜色、语速、音量与播报次数），支持插播恢复、定时播报队列、每日免打扰与学生双选项回应；内置 **Sherpa-ONNX SenseVoice 离线语音转文字**，播放课堂语音时自动识别并同屏显示字幕，支持白板端一键从服务端下载模型 |
| **高清图片与课堂语音** | 支持高分辨率图片展示、发送前本地旋转、多图组切换（白板保留最近 9 张）、拼图展示及远程缩放/拖动/旋转；支持本地音频、录音发送、配图讲解与单向实时讲话；iOS 支持从系统分享/打开方式直接导入照片、音频与文件；全端配备醒目的 **正在录音动效**（红色脉冲按钮、红色横幅、实时音量条与计时），网页端采用 Web Audio 直接采集 **24 kHz 单声道 PCM WAV** |
| **高清白板预览、远程操控与双路监听** | 经学校 HTTPS 服务实时回传主屏幕（支持原分辨率协商，旧版高清长边最高 `1920px`，支持二进制 JPEG 和重复帧去重），支持横屏预览、远程左键/双击/右键/拖拽/滚轮/快捷键与文字输入；白板端原生调用 **Windows WASAPI Loopback + Capture**，看画面时可独立开关 **「电脑声音」** 与 **「麦克风」**（支持双路实时混音，Windows 和 iOS 原生教师端的普通预览与全屏预览均支持）；全程无弹窗、无文字提示，完全由控制端操作与停止 |
| **WebRTC + HTTPS 双引擎实时通话** | 教师端随时免确认发起双向语音或高清摄像头/共享桌面通话，全端采用 **开始/结束单键切换** 并实时显示当前传输通道徽章（`WebRTC · P2P 直连` / `WebRTC · TURN 中继` / `HTTPS 双通道`）；自动模式发起即以 HTTPS 音视频分离双通道秒开画面，后台自动升级至 **WebRTC（H.264 摄像头目标 30 fps、桌面最高 1280×720、目标 24 fps，SDP 建议 2.4 Mbps + Opus）**，支持服务端动态签发 **TURN（coturn）** 凭据；内置 **3.5 秒断连宽限 + 7.5 秒画面停滞看门狗**，自动模式断流切回 HTTPS 视频并周期性自动恢复 WebRTC；**Windows 教师端通过 Edge WebView2 运行时**在窗口内播放 WebRTC 视频并支持弹出全屏，缺少运行时时可在应用内启动微软官方安装器 |
| **全端下载中心与统一标识** | 服务端内置可视化下载中心（`/downloads`）与流式分发接口，提供全端 7 个程序包/模型下载并展示各包版本号；所有控制端统一显示 **教室名称 + 教室编号**（如 `八年级（1）班（class1）`）与程序版本号，全端按键配备按压缩放/波纹/触觉反馈 |
| **自动化运维与热更新** | 原生 C11 + SQLite + OpenSSL 低开销中转服务，内置 Let's Encrypt IP 证书自动续期、7 槽位分块发布与 包内版本识别、每 5 分钟服务端自动热更新（失败自动回滚）与白板开机异常恢复机制 |

---

## 🏗 系统架构

```mermaid
flowchart LR
    subgraph Control["教师控制端（任选其一）"]
        W["Web 网页 / Android PWA"]
        WT["Windows 教师端<br/>（内置 WebView2 WebRTC）"]
        IOS["iOS 原生"]
    end

    subgraph Server["Linux 中转服务端（原生 C11 + SQLite + TLS）"]
        API["HTTPS 鉴权、指令与信令<br/>/admin · /teacher · /call · /b/{room}"]
        DL["统一程序下载中心 & 7 槽位存储<br/>/downloads · /downloads/list · /downloads/{id}"]
        TURN["可选 coturn TURN/STUN<br/>动态 1h HMAC-SHA1 凭据"]
    end

    subgraph Board["教室 Windows 白板端"]
        EXE["ClassBoard.exe（原生 C11）<br/>通知 / 播报 / 离线 ASR / 桌面预览<br/>远程键鼠 / WASAPI 双路监听 / 自更新"]
        CALL["ClassBoardCall.py（按需拉起）<br/>WebRTC H.264+Opus & HTTPS 双通道通话"]
    end

    W & WT & IOS -- "HTTPS (教师账号 + 教室权限)" --> API
    W & WT & IOS -. "WebRTC P2P / TURN 中继" .-> CALL
    CALL -. "ICE / TURN" .-> TURN
    EXE -- "出站 HTTPS 长轮询 (BoardKey)" --> API
    EXE -- "按需拉起实时通话" --> CALL
    CALL -- "信令 / HTTPS 保底双通道" --> API
    DL -. "64 KB 流式下载 / 分块热更新" .-> EXE
    DL -. "64 KB 流式下载 / 分块自更新" .-> WT
    WT & IOS -. "同网验证后直连" .-> EXE
    DL -. "IPA" .-> IOS
```

### 仓库目录

| 目录 / 文件 | 用途说明 |
| --- | --- |
| [`VERSION`](VERSION) | 全端统一版本号源（当前 `3.6.15`） |
| [`Linux/`](Linux/) | C11 服务端源码（`native/`）、管理后台（`admin.html`）、教师工作台（`teacher.html`）、教室控制页（`phone.html`）、下载中心（`downloads.html`）、实时通话页（`call.html`，含嵌入式模式）、一键部署脚本（`deploy.sh`）、TURN 安装脚本（`setup-turn.sh`）、Nginx 反代脚本（`setup-nginx.sh`）及 `systemd` 单元 |
| [`Windows-Receiver/`](Windows-Receiver/) | Windows x64 白板端源码（`source/`，含原生 WASAPI 音频监听 `audio_monitor.h`、远程键鼠 `remote_input.h`、离线语音识别 `asr.h`）、WebRTC/HTTPS 实时通话组件（`ClassBoardCall.py` / `StartCall.cmd`）及开机异常恢复脚本 |
| [`Windows-Teacher/`](Windows-Teacher/) | Windows 教师端 C# WinForms 源码（`source/`，含内置 WebView2 WebRTC 宿主 `WebRtcView.cs`、NAudio 实时监听播放与录音波形横幅）及自更新外层启动器（`launcher/`） |
| [`Android/`](Android/) | Android 原生教师端 Gradle 工程（Android 7.0+，对齐 iOS 全功能，支持学校 HTTPS 与局域网直连、扫码配对、高清差分预览与操控、实时讲话、大文件投递及安卓原生信息推送） |
| [`iOS/`](iOS/) | iPhone 原生教师端 Xcode 工程（iOS 16+，SwiftUI） |
| [`Scriptable/`](Scriptable/) | 历史 iPhone 脚本（最终版本 v3.6.10，已停止维护；独立停靠不遮挡工具栏的横屏白板预览、远程操控、双路音频监听、实时通话与 24 kHz WAV 录音） |
| [`tests/`](tests/) | 网页预览与拖动交互自动化测试（`web-preview.cjs`） |
| [`.github/workflows/`](.github/workflows/) | GitHub Actions 全端按需构建与 Release 发布工作流（`package-all.yml`、`ios.yml` 等） |

---

## 🚀 安装与部署步骤

> **安装包获取**：
> - 首次部署可前往本仓库 [Releases](https://github.com/morpheusyeh/ClassBoard/releases) 下载最新全端压缩包（含 `SHA256SUMS.txt`）。
> - 学校服务端部署完成后，各端程序与模型均可在 **`https://<公网IPv4>:<端口>/downloads`** 直接高速下载。

### 1. Linux 服务端安装

**环境要求**
- 系统：Debian / Ubuntu 64 位（`x86_64` 可直接使用发布包内预编译二进制；其他架构需安装 `build-essential libssl-dev libsqlite3-dev` 自动源码编译），启用 `systemd` 且已安装系统 `python3`（≥ 3.6）、`curl`、`openssl`。
- 网络：具备固定公网 IPv4，并在云安全组与防火墙放行 **TCP 80**（用于 Let's Encrypt 公网 IP 证书签发与自动续期）及自定义 **HTTPS 端口**（如 `8443` 或 `443`）。

**安装步骤**

1. 下载并解压 `ClassBoard-Linux-Server.zip` 到服务器临时目录，执行部署脚本：
   ```bash
   # 在 GitHub Release 下载文件所在的目录校验服务端安装包
   sha256sum --ignore-missing --check SHA256SUMS.txt
   unzip ClassBoard-Linux-Server.zip -d classboard-setup
   cd classboard-setup
   # 将示例 IP 和端口替换为服务器的公网 IPv4 与 HTTPS 端口
   sudo bash Linux/deploy.sh 203.0.113.10 0.0.0.0 8443
   ```
2. 按终端提示输入证书通知邮箱完成 HTTPS 证书签发。
3. **保存初始管理员密码**：首次安装时终端会打印 `admin` 的随机初始密码（仅显示一次）。
4. 安装结束后程序会自动执行本机 HTTPS 健康检查。在浏览器访问管理后台：
   ```text
   https://<公网IPv4>:<HTTPS端口>/admin
   ```
5. 在后台完成基础配置：
   - **「教室」页**：添加教室编号与名称，再点 **「白板登录密码」** 设置该教室的白板密码。白板登录名就是教室编号。
   - **「手机账号」页**：创建教师登录账号（密码 10~128 字节）并勾选其有权控制的教室。

**（可选）一键部署 TURN 中继（推荐用于穿透严格校园网 NAT）**

> 「看白板画面 + 远程操控 + 听电脑声音/麦克风」走标准 HTTPS 端口，**无需 TURN**；仅「实时通话」希望在跨网/严格 NAT 下稳定使用 WebRTC 低延迟直传时建议开启 TURN（未开启时也会自动回退 HTTPS 双通道）。

1. 在云服务器安全组与系统防火墙放行：**`3478/udp`**、**`3478/tcp`**、**`49152-65535/udp`**。
2. 在 Linux 服务端以 root 执行一次一键安装脚本（开机自启且后续升级服务端永久保留）：
   ```bash
   sudo bash /opt/classboard-relay/setup-turn.sh
   # 若旧版本升级上来目录内尚无该脚本，可直接拉取运行：
   # curl -fsSL https://raw.githubusercontent.com/morpheusyeh/ClassBoard/main/Linux/setup-turn.sh | sudo bash
   ```
   脚本会自动安装并启动 `coturn`、生成 `/opt/classboard-relay/state/turn.conf`，ClassBoard 服务端将自动为每次通话签发 1 小时动态 TURN 凭据（TCP TURN 优先，兼顾电信/移动/联通运营商 UDP 限速场景）。

**（推荐）一键启用 Nginx HTTP/2 反代 + BBR 内核调优（保留原非标准 HTTPS 端口）**

> 为降低 4G/5G 蜂窝网与运营商 QoS 下的握手延迟、提升并发多路复用与 BBR 持续吞吐，推荐在服务端开启 Nginx 反向代理：对外仍使用现有非标准 HTTPS 端口（各白板与教师端**无需改任何配置**），后端 `classboard-relay` 自动切到本机 `127.0.0.1:18443` 复用长连接池，同时启用 `fq` + `bbr` + `tcp_slow_start_after_idle=0` + `tcp_mtu_probing=1` 并保留 TCP 80 供证书自动续期。

```bash
sudo bash /opt/classboard-relay/setup-nginx.sh
# 可选指定外部端口与内部端口：sudo bash /opt/classboard-relay/setup-nginx.sh <外部HTTPS端口> 18443
```

<details>
<summary>📌 常用 Linux 服务端维护命令</summary>

```bash
# 查看服务运行状态与最近日志
sudo systemctl status classboard-relay
sudo journalctl -u classboard-relay -n 40 --no-pager

# 查看证书续期、自动更新定时器与 TURN 状态
systemctl list-timers classboard-renew.timer classboard-auto-update.timer
sudo systemctl status coturn

# 查看或修改直连部署的监听地址与端口
cd /opt/classboard-relay
sudo -u classboard-relay ./classboard show-network
sudo -u classboard-relay ./classboard set-network 0.0.0.0 8443
sudo systemctl restart classboard-relay

# 重置管理员密码（旧管理员会话随即失效）
cd /opt/classboard-relay
sudo -u classboard-relay ./classboard reset-admin

# 检查服务健康、版本号与下载清单
base_url="https://203.0.113.10:8443"  # 替换为实际服务地址
curl -fsS "$base_url/health"
curl -fsS "$base_url/version"
curl -fsS "$base_url/downloads/list"
```

</details>

---

### 2. Windows 白板接收端安装

**环境要求**
- Windows 10 / 11 x64 教室白板电脑（只需能出站访问学校 HTTPS 服务器，无需公网端口映射）。
- 如需使用高清摄像头与双向语音实时通话，需安装 **64 位 Python 3.12**（勾选 `py` 启动器）。*(注：「看白板画面」「远程键鼠操控」与「电脑声音/麦克风监听」均已内置于原生 `ClassBoard.exe`，不依赖 Python。)*

**安装步骤**

1. 在固定目录（如 `D:\ClassBoard\`）解压 `ClassBoard-Windows-Receiver.zip`，内含：
   - `ClassBoard.exe`（内置离线中文 TTS、原生 WASAPI 双路监听与自更新器）
   - `Voices/` 与 Sherpa-ONNX 运行库（高自然度离线中文朗读）
   - `ClassBoardCall.py`、`StartCall.cmd`（WebRTC + HTTPS 实时通话组件）
   - `EnableRecovery.cmd`、`DisableRecovery.cmd`、`ReceiverRecovery.ps1`（开机异常恢复）
2. 在学校后台为该教室设置「白板登录密码」。打开白板接收端，点 **「白板账号登录」**，输入学校 HTTPS 地址、教室编号和白板密码。
3. 登录成功后白板会重新启动并连接所选教室。看到“服务器已连接”后，可启用开机自启。Windows 会保护并保存设备凭据，接收端可在同一 Windows 用户下自动连接。
4. **（可选）离线语音转文字字幕**：在管理后台「离线模型」槽位上传 `ClassBoard-ASR-Model.zip` 后，在白板主窗口点击 **「一键下载语音转文字模型」** 即可自动安装 SenseVoice 模型。
5. **（可选）初始化实时通话环境（每台白板仅需首次执行一次）**：
   - 在白板管理窗口点击 **「启动实时通话服务」**，后台会自动创建 `.call-env` 并安装依赖。管理窗口的按钮显示当前状态，启动失败时可点击重试。也可在排查安装错误时手动运行 **`StartCall.cmd`** 查看控制台输出。
   - 初始化后，教师发起、结束通话或通话重连时，白板在后台处理。开机自启和登录后重连也在后台进行。需要查看状态时，可主动打开白板管理窗口。

---

### 3. 教师控制端安装与接入

> 所有客户端安装包均可直接在学校服务器的 **`https://<公网IPv4>:<端口>/downloads`** 下载，也可在 GitHub Releases 获取。

<table>
<tr>
<th width="22%">控制端</th>
<th width="78%">安装与使用步骤</th>
</tr>
<tr>
<td><b>🌐 网页端 / PWA</b></td>
<td>
无需安装。手机或电脑浏览器直接打开 <code>https://&lt;公网IPv4&gt;:&lt;端口&gt;/teacher</code>（安卓 PWA 入口为 <code>/android</code>），登录后可查看各教室名称与编号、点击 <b>「看白板画面」</b> 进行横屏预览、远程桌面操控与双路监听（电脑声音 / 麦克风），点击 <b>「实时通话」</b> 进入 <code>/call</code>（单键开始/结束并实时展示 P2P / TURN / HTTPS 通道徽章）；录音支持红色脉冲横幅与 5 根实时音量条。
</td>
</tr>
<tr>
<td><b>💻 Windows 教师端</b></td>
<td>
1. 从 <code>/downloads/teacher</code> 或从 [最新发行页](https://github.com/morpheusyeh/ClassBoard/releases/latest) 下载并解压 <code>ClassBoard-Windows-Teacher.zip</code> 到当前用户可写目录。<br/>
2. 系统需具备 <b>.NET Framework 4.8</b>，双击 <code>ClassBoardTeacher.exe</code> 登录。应用内 WebRTC 视频通话需要 <b>Microsoft Edge WebView2 运行时</b>。<br/>
3. <b>「白板画面」</b> 内嵌页与 <b>「独立大窗 / 全屏」</b> 均支持随时开关 <b>「电脑声音」</b>、<b>「麦克风」</b> 与 <b>「桌面操控」</b>；<b>「实时通话」</b> 页点击 <b>「WebRTC 视频通话」</b> 直接在窗口内播放并支持大窗/全屏。缺少 WebView2 运行时时，按应用提示联网安装，成功后会自动重试 WebRTC。跳过安装或安装未完成时会尝试切换到内置 <b>「HTTPS 视频 + 语音」</b>。
</td>
</tr>
<tr>
<td><b>🤖 Android 教师端</b></td>
<td>
1. 从 <code>/downloads/android</code> 或 GitHub Actions（<code>build-apk.yml</code>）获取最新 APK（Android 7.0+ / API 24+，详见 <a href="Android/使用说明.txt"><code>Android/使用说明.txt</code></a>）。<br/>
2. 支持同时管理学校 HTTPS 账号与局域网 HTTP（<code>:18765</code>）白板，支持扫码自动识别学校地址或局域网配对二维码；提供中英文切换、4 套界面色系、字号与夜间模式以及服务端/白板端在线版本查询。<br/>
3. 完整支持文字通知、多班群发、高清差分预览与单指操控/双指缩放并存、双路监听、单向实时讲话、图片旋转与 9 图拼图、白板图片调整、录音与 10 分钟音频、大文件分块投递回执、8 类定时任务与播放记录、双向白板消息中心及 <b>安卓原生后台信息推送</b>（实时前台服务 + 60 秒低功耗唤醒 / 省电定时双模式，建议在「设置 → 信息推送」中关闭电池优化限制）；CI 已启用固定签名支持覆盖安装。
</td>
</tr>
<tr>
<td><b>📱 iPhone Scriptable（已停止维护）</b></td>
<td>
1. 在 App Store 安装 <b>Scriptable</b>。<br/>
2. 从 <code>/downloads/scriptable</code> 或从 [v3.6.10 历史发行页](https://github.com/morpheusyeh/ClassBoard/releases/tag/v3.6.10) 下载 <code>ClassBoard-iPhone-HD.scriptable</code> 导入 Scriptable。<br/>
3. 运行脚本登录学校服务器账号，主菜单直达 <b>「看白板画面」</b>（底部工具栏独立停靠不遮挡白板并支持一键「隐藏 / 工具栏」切换，含远程操控与电脑声/麦克风监听）、<b>「实时通话」</b>、<b>「发文字」</b> 与 <b>「图片与语音」</b>（支持 24 kHz WAV 录音与实时音量条）。
</td>
</tr>
<tr>
<td><b>🍎 iPhone 原生 App</b></td>
<td>
1. <b>个人侧载</b>：从 <code>/downloads/ios</code> 或从 [最新发行页](https://github.com/morpheusyeh/ClassBoard/releases/latest) 下载 <code>ClassBoardTeacher-ios.ipa</code>，使用 AltStore / SideStore 签名安装（iOS 16+）。<br/>
2. <b>企业 / Ad Hoc 正式签名</b>：在仓库 Settings → Secrets 配置 <code>IOS_P12_BASE64</code>、<code>IOS_P12_PASSWORD</code>、<code>IOS_PROFILE_BASE64</code>，手动运行 <code>.github/workflows/ios.yml</code>（选择 <code>signed-ipa</code>），详见 <a href="iOS/安装说明.md"><code>iOS/安装说明.md</code></a>。<br/>
3. <b>「看白板」</b>和<b>「白板画面」</b>均可独立开启 <b>「电脑声音」</b> 与 <b>「教室麦克风」</b>，两路同时开启时混音播放。监听使用白板的音频设备，无需开启 iPhone 麦克风。全屏预览支持收起和恢复操控工具栏，键盘与滚动快捷键在画面内横向展开。<br/>
4. 在<b>「实时通话」</b>接通视频后点画面内的<b>「全屏」</b>进入横屏，点右上角的退出图标返回，通话继续。
</td>
</tr>
</table>

### 继续上次设置

iOS 可在「切换班级 → 设置 → 界面语言」选择跟随系统、简体中文或 English。班级名称及消息内容保留原文。

iOS 在左上角「切换班级 → 设置」集中管理显示模式、字号、界面色系、正文颜色和 Bark 通知。版本、构建号及帮助也从这里查看。发送图片后，点「调整白板图片」，可在独立预览中拖动，也可使用方向、缩放及居中按钮。

iOS、Windows 和网页教师端会在当前设备上自动记住操作偏好，包括文字展示时长、同时朗读、互动选项、适用的投递有效期，以及定时任务的类型、时长与循环星期。主题和字号沿用原有设置。iOS 和 Windows 会恢复上次教室与功能页。网页工作台保留勾选的教室，登录后可点「继续上次教室」，教室页也会恢复上次的文字、图片或语音栏目。

如果需要重新登录或配对，完成后即可继续使用上次的设置。消息草稿、附件及本次会话录音需要重新准备。重新打开时，发送、录音、通话、声音监听和远程操控均需手动启动。

### 白板消息与定时反馈

登录学校账号后，教师端在前台检查已授权班级的新消息，无需逐班切换。首次检查只记录各班已有消息，历史内容可在「白板消息」中查看。新版服务器一次返回各班最新可见序号，有新来信时才取对应班级的内容。旧服务器仍可逐班查询。iPhone 锁屏或应用在后台时，请在「设置 → Bark 通知」另行配置提醒。

「白板消息」先显示授权班级，点班级进入历史对话。收到的消息、图片和定时反馈在左侧，教师发出的回复在右侧。对话按时间从旧到新排列，回复保留原消息编号和发送方式。更新学校服务器后，已有的窗口回复也能查阅。全屏回复从新版开始在白板确认后记入记录。

在控制端「白板消息」点「查看图片」即可看原图细节。iOS 双指捏合或双击缩放。Windows 和网页使用滚轮或缩放按钮，网页也支持双指捏合。放大后可拖动查看，Windows 和网页可点「适应窗口」恢复全图。保存时仍保留原图。

在 Windows 桌面打开「课堂白板 - 发给教师」，或从接收端主窗口、托盘菜单打开独立发件窗口。窗口在鼠标所在屏幕的工作区中间偏下打开。可以直接输入，或使用「语音转文字」录音最多 20 秒。听写需白板预先安装离线语音模型，识别后的草稿可修改。确认后点「发送」或按 Ctrl+Enter。消息经学校服务器送达有该教室权限的教师账号，网络中断时由白板保留待发送队列。新版 iOS、Windows 和网页教师端在同一收件箱汇总授权班级的消息，按班级分批读取可见来信，和已保存的回复一起按时间显示。各端提供跟随系统、浅色、夜间和本机字号设置。各教师端可从「白板消息」或「白板消息与任务反馈」查看记录。

教师端发送文字默认勾选「同时朗读」，需要安静展示时可取消。

iOS 和 Windows 教师端的语音页显示本次会话最近八条录音的时间和时长，可再次选择、试听或保存 WAV。新版 Windows 视频通话默认展开视频内框，保留应用导航，退出全屏后可继续通话。

白板端可在「发给教师」选择一张 JPEG 或 PNG 原图，可附文字，每张最多 8 MB。图片需联网发送，失败后当前窗口保留草稿，可重试。教师从「白板消息」保存原文件。

开发版选图后可点「编辑图片」，拖动裁剪、用画笔涂抹，或输入文字后点击画面放置。点「应用编辑」再发送，或点「取消」保留之前的附件。

Windows 教师端从左侧「课堂控制 → 白板消息」进入各授权教室的消息及定时反馈，可在同页刷新。

Windows 教师端的白板预览可在学校 HTTPS 模式下请求原分辨率，兼容旧版高清传输。短时断线后会自动重连。

iOS 开发版可在「文字」页展开「白板实时画面」，保留当前文字草稿。底部栏目切换有短过渡，可用系统「减少动态效果」关闭。

文字页将「退出展示」放在发送键旁，并提供「清空文字」以清除当前草稿。教师可按教室关闭白板发件。关闭后，已同步的白板显示「禁止发信息」，重新允许后可继续使用发件窗口。

iOS 全屏白板预览收起工具栏后，从横屏画面右上角点「显示工具栏」恢复。

开发版 iOS 的连接、教室、媒体、课堂任务、通话和收件箱采用统一外观。教室页的「看白板」「白板消息」「实时通话」随宽度自动换行。Windows 教师工作台与应用内独立窗口共用主题和字号。Windows 白板的管理、发件、全屏展示和更新状态采用同一套配色。

创建定时任务时，选择带「请学生反馈」的任务类型。任务执行时，白板会展示「已收到」「需要讲解」两个按钮。教师可查看应答或未作答结果。局域网直连可读取当前白板的最近反馈，历史消息和 Bark 通知需要学校 HTTPS 服务器。

Android 源码中的未发行版本支持长按桌面图标打开白板消息、查看白板、切换班级或发送文字，并可在「服务端网页」打开教师工作台或管理后台。

iOS 原生端的「看白板」支持收起操控工具栏。在学校服务器和白板端都更新后，iOS 与 Android 的主屏预览可按原始像素传输至 4K，超限时回退到高清。浏览模式可双指缩放或拖动画面，使用「适应」复位。开启「操控白板」后，单指点击或拖拽白板，双指捏合可在手机上缩放至 1–4 倍，双指平移可查看放大后的其他位置。双指先后松开不会产生点击。开发版监听会先缓冲一小段声音再播放；观看实时视频时，关闭手机麦克风即可使用系统媒体音量。App 在前台时，新白板消息和定时反馈会弹窗显示。Windows 教师工作台和 Android 主界面也会弹出各授权班级的新消息，首次读取仅建立基线。后台提醒可从「白板消息」配置 Bark。[Bark 配置说明](iOS/安装说明.md#bark-通知)

### 记录保留和手动清理（v3.6.14）

对话、原图、未读回复及播放记录不按条数淘汰。断网后教师端按上次已提示的位置补读来信。白板的「教室对话」可点「更早」和「最新」翻页。记录受实际可用存储空间限制，旧版已经淘汰的内容无法恢复。

- 对话按班级清空。教师在「白板消息」中操作，同一账号同步生效。白板在「发给教师」窗口独立清空。只清理自己的记录不会删除其他人可见的对话。
- 播放记录由白板共享。先读取最新一页，点「清空播放记录」并确认后，所有教师都无法再查看这些记录。正在播放的内容、定时任务和已下载文件不受影响。

### 最近播放记录

刷新后按时间从新到旧显示最多 30 条。点列表底部的「…」每次追加最多 30 条，点「收起」回到前 30 条。收起不会删除记录。

在当前教室刷新「最近播放记录」。iOS 位于「课堂」的工具页，Windows 位于「播报记录」，网页位于「定时任务与播放设置」。新版白板按每页最多 20 条保存展示、朗读和语音播放记录，包括插播与配图讲解。记录可查看完整文字、实际开始及结束时间、状态、任务编号、设定播放次数和单遍时长。尚在播放或因重启丢失结束状态的记录以实际已知信息显示。

旧版白板仅保存文字摘要，升级后仍可查看。学校连接读取详细记录需同时更新 Linux 服务端和白板端。

### 4. 首次部署验收

1. 从教师实际使用的网络打开 `/health` 和 `/teacher`，确认 HTTPS 可访问，教师登录后只显示已授权的教室。
2. 确认白板显示「服务器已连接」，向测试教室发送一条文字通知，并在白板上确认收到。
3. 在教师端打开「看白板画面」，确认预览正常。若要使用监听，分别开启电脑声音和教室麦克风，确认两路均可播放。
4. 若已配置实时通话，用测试教室发起一次通话，检查画面、声音和通道状态，结束后确认白板退出通话。

---

## 📦 下载中心与在线升级

教师可在 iOS「媒体 → 文件」从系统文件或相册选择照片和视频，也可从 Windows「发送文件」或网页入口发送。文件保存到目标白板的 Windows「下载」。局域网直传单文件最多 2048 MiB，学校中转最多 512 MiB。iOS 和 Windows 教师端优先探测局域网，连通后直接发送；异地继续通过学校服务器投递。浏览器可在白板的局域网页面配对后直传，学校网页教师工作台继续走服务器。

服务端提供 **可视化下载中心（`/downloads`）** 与 **7 个独立发布槽位**（管理后台分块上传 + SHA-256 校验 + 包内版本识别，64 KB 零内存膨胀流式下载）：

| 下载路径 | 后台槽位 | 文件名 | 容量上限 | 说明与自动更新机制 |
| --- | --- | --- | ---: | --- |
| `/downloads/teacher` | `teacher` | `ClassBoard-Windows-Teacher.zip` | 128 MB | Windows 教师端在「播放设置」点 **「检查教师端更新」** 自动替换并重启（内含 WebView2 嵌入组件） |
| `/downloads/receiver` | `release` | `ClassBoard-Windows-Receiver.zip` | 128 MB | 白板主窗口点 **「检查并安装更新」** 自动校验解压并重启（保留 `ClassBoard-server.ini`、`Voices/`、`.call-env/`、`asr/` 与密码） |
| `/downloads/android` | `android` | `ClassBoardTeacher-android.apk` | 128 MB | 后台「移动端与脚本」页上传，手机浏览器直接下载安装 |
| `/downloads/scriptable` | `scriptable` | `ClassBoard-iPhone-HD.scriptable` | 2 MB | 后台「移动端与脚本」页上传，iPhone 下载后共享导入 Scriptable |
| `/downloads/ios` | `ios` | `ClassBoardTeacher-ios.ipa` | 128 MB | 后台「移动端与脚本」页上传，供 AltStore / SideStore 签名侧载 |
| `/downloads/asr` | `asr` | `ClassBoard-ASR-Model.zip` | 320 MB | 离线 SenseVoice 语音转文字模型，白板主窗口可一键下载安装 |
| `/downloads/server` | `server` | `ClassBoard-Linux-Server.zip` | 128 MB | 服务器 `classboard-auto-update.timer` **每 5 分钟**自动校验并热更新（失败自动回滚）；立即执行可运行 `sudo systemctl start classboard-auto-update.service` |

[下载 v3.6.15](https://github.com/morpheusyeh/ClassBoard/releases/tag/v3.6.15)。已安装白板且保留语音资源时可以选轻量包。发布附件和学校服务器升级是独立操作，见[升级指引](docs/deployment.md#v3613-升级步骤)。

新版后台所有发布入口都只需选择文件。服务端从 Linux 和 Windows ZIP、iOS IPA、Android APK、Scriptable 及带版本文件的语音模型 ZIP 中读取版本。缺少可选版本时，下载中心显示「版本未知」。

> **版本号查看**：
> - **服务端 / 网页端**：访问 `GET /version`，或查看管理后台、教师工作台、通话页、下载中心（`/downloads` 逐项展示 7 个包的版本号）。
> - **Windows 白板端**：主窗口右上角显示版本号，文件属性含 PE `VERSIONINFO`。
> - **Windows 教师端**：窗口标题栏及文件属性中查看。
> - **iOS 原生**：打开「切换班级 → 设置 → 关于课堂白板」查看版本和构建号。

---

## ⚙️ GitHub Actions 构建与发版

工作流 [`.github/workflows/package-all.yml`](.github/workflows/package-all.yml) 采用**按需构建**。仅在用户明确要求时运行 GitHub Actions。日常代码提交沿用当前版本号。

- **日常分支推送（`push`）**：**不会**自动触发构建。
- **手动定向编译**：在 Actions → `Package ClassBoard Clients` → `Run workflow`，可在 `target` 中指定单个端（`linux` / `receiver` / `teacher` / `ios`）或 `all`（`publish_release` 默认 `false`，仅产出 Artifacts 不发 Release）。
- **正式发布 Release**：统一更新 [`VERSION`](VERSION) 与各端版本号后，推送 `v*` 标签（使用尚未发布的新版本号），或在 `Run workflow` 勾选 `publish_release: true`，即可构建受维护的组件。后续 Release 提供 Linux 服务端、白板完整版、白板轻量版、Windows 教师端四个 ZIP、iOS IPA 和 Android APK，另附 `SHA256SUMS.txt`。

---

## 🛠 本地编译与测试

开发者可从以下文档查阅完整流程。

| 文档 | 内容 |
| --- | --- |
| [开发与构建](docs/development.md) | 各端源码入口、工具链、编译命令和产物 |
| [接口与兼容性](docs/protocol.md) | 鉴权、画面、监听、通话、定时任务与消息格式 |
| [实时性能与 XHTTP](docs/network-performance.md) | 传输设计对比、iOS 白板预览优化与测量方式 |
| [部署与发布](docs/deployment.md) | 部署、服务端在线升级、发布槽位、Bark、备份与回退 |
| [测试与验收](docs/verification.md) | 跨端回归、iOS 验包和设备联调记录 |
| [架构](ARCHITECTURE.md) · [进度](PROGRESS.md) · [变更记录](CHANGELOG.md) | 模块关系、待验收项目及逐版更新 |
| [开发约定](AGENTS.md) · [交接记录](HANDOFF.md) | 仓库操作约定与当前维护信息 |


- **Linux 服务端**（Ubuntu / Debian）：
  ```bash
  sudo apt-get install -y build-essential libssl-dev libsqlite3-dev
  make -C Linux/native
  ```
- **Windows 白板接收端**（Python 3 + x64 MinGW-w64，支持在 Linux 上交叉编译）：
  ```bash
  python3 Windows-Receiver/source/build.py --output ClassBoard.exe
  ```
- **Windows 教师端**（Windows + Visual Studio 2022 .NET 桌面生成工具 / .NET Framework 4.8）：
  ```powershell
  ./Windows-Teacher/source/build.ps1
  ```
  *(脚本首次构建会自动从 NuGet 拉取并缓存 `Microsoft.Web.WebView2` `1.0.2903.40` 并嵌入单文件资源；外层自更新启动器打包说明详见 [`HANDOFF.md`](HANDOFF.md) 与 [`Windows-Teacher/launcher/`](Windows-Teacher/launcher/)。)*
- **Android 教师端**（JDK 17 + Gradle 8.9 + Android SDK 35）：
  ```bash
  cd Android && gradle --no-daemon :app:assembleDebug
  ```
- **iOS 原生端**（macOS + Xcode，最低部署版本 iOS 16）：
  打开 `iOS/ClassBoard/ClassBoard.xcodeproj`，选择 `ClassBoard` scheme 构建。
- **网页端自动化逻辑测试**：
  ```bash
  node tests/web-preview.cjs
  ```

---

## ❓ 常见问题排查

<details>
<summary><b>1. 实时通话始终显示“HTTPS 传输”或 WebRTC 偶发中断怎么办？</b></summary>

- 先确认白板端已更新至最新版接收端，并通过新版 `StartCall.cmd` 安装了 `aiortc` / `av` / `numpy`（升级白板后若 `.call-env` 为旧版本，重新双击一次 `StartCall.cmd` 即可自动补装）。
- 若控制端与教室白板处于不同网络或严格对称型 NAT 下，需在学校 Linux 服务端执行一次 `sudo bash /opt/classboard-relay/setup-turn.sh` 并放行 `3478/udp,tcp` 与 `49152-65535/udp`，开启 TURN 中继后即可稳定显示 `WebRTC · TURN 中继`。
- 若中途网络波动导致 WebRTC 断流或画面停滞超过 7.5 秒，控制端会自动无缝切回 HTTPS 双通道恢复视频，并在 12 秒后自动尝试重新升级回 WebRTC。

</details>

<details>
<summary><b>2. Windows 教师端点击「WebRTC 视频通话」提示未就绪并回退 HTTPS？</b></summary>

- 在「实时通话」页点击「WebRTC 视频通话」。若弹出「自动安装 Edge WebView2 运行时」，确认电脑可联网后点「是」，等待安装完成并自动重新发起通话。
- 若跳过安装或安装未完成，教师端会尝试切换到内置「HTTPS 视频 + 语音」。也可手动安装微软官方的 Evergreen 运行时，再重新打开教师端。[Microsoft Edge WebView2 下载](https://developer.microsoft.com/microsoft-edge/webview2/#download-section)

</details>

<details>
<summary><b>3. 看白板画面同时打开“电脑声音”和“麦克风”时有轻微回声？</b></summary>

- 当白板音箱正在外放课件/视频声音时，教室麦克风会把音箱声音二次拾取进去，双路混音会产生轻微重影。
- 建议按场景单独切换：听课件/视频声音时仅开 **「电脑声音」**，听教室现场发言时仅开 **「麦克风」**；需要同时听时可适当调低白板本地外放音量。

</details>

<details>
<summary><b>4. 教师端发起实时通话提示“白板未在线、通话组件未就绪”</b></summary>

- 确认白板端 `ClassBoard.exe` 已显示“服务器已连接”。若提示设备凭据失效，请用学校后台为本教室设置的密码重新登录。
- 确认白板端已至少运行过一次 `StartCall.cmd`（检查 `ClassBoard.exe` 同级目录下是否存在 `.call-env\Scripts\pythonw.exe` 和 `ClassBoardCall.py`）。

</details>

<details>
<summary><b>5. 后台上传了服务端更新包，但网页端仍显示旧页面</b></summary>

- 检查自动更新定时器是否启用及运行日志：
  ```bash
  sudo systemctl status classboard-auto-update.timer
  sudo journalctl -u classboard-auto-update.service -n 30 --no-pager
  ```
- 上传完成只代表服务端 ZIP 已进入下载中心。若 `/version` 仍显示旧版本，也可以通过自动更新日志和后台是否已移除移动端手填版本框，确认新附件已生效。
- 可运行 `sudo systemctl start classboard-auto-update.service` 立即检查。若旧部署缺少该定时器，解压新版服务端包后，用原公网 IP 重新运行包内 `Linux/deploy.sh`，以更新定时器与部署脚本。

</details>

<details>
<summary><b>6. 如何备份与迁移服务器数据？</b></summary>

- 停止 `classboard-relay.service` 后备份 `/opt/classboard-relay/state/db`、`/opt/classboard-relay/tls`、`/opt/classboard-relay/state/boards` 与 `/opt/classboard-relay/state/turn.conf`（如已部署 TURN）。
- **切勿**将真实教室 `ClassBoard-server.ini`、设备密钥、教师/管理员密码、TLS 私钥、签名材料或生产数据库提交到 Git 仓库。

</details>

---

更多开发规范、协议细节与历史交接记录请参阅 [`AGENTS.md`](AGENTS.md) 与 [`HANDOFF.md`](HANDOFF.md)。

## 局域网直连、异地拖图与断点续传

| 功能 | iOS 原生端和 Windows 教师端 | 网页教师端 |
| --- | --- | --- |
| 同网发送媒体、看画面、听声音、控屏 | 学校账号验证当前教室的白板后优先直连。iOS 需要允许本地网络访问。 | 通过学校服务器转发。 |
| 异地调整图片位置 | 通过学校服务器的 WebSocket 发送位移。 | 同样支持。 |
| 即时图片和录音续传 | App 保持打开时，网络恢复后可从白板确认的分块继续。 | 页面保持打开时，同样支持。 |
| 白板声音监听 | 短时断网后自动重连，继续播放恢复后的声音。 | 同样支持。 |

上传完成后白板只展示或播放一次。教师端会对短时失败自动重试约 45 秒。重启白板、关闭控制端或白板切换到另一项展示后，当前上传需要重新发起。账号、消息历史、Bark 和定时补送继续通过各自的原有入口。启用学校账号下的新链路需要同步更新 Linux 服务端与 Windows 白板接收端。[协议说明](docs/protocol.md#即时媒体续传) · [升级步骤](docs/deployment.md#升级直连与媒体续传)

在新版学校后台的「服务端更新」中，可直接选择 GitHub Actions 下载的 ZIP 或 `ClassBoard-Linux-Server.zip`。旧版后台或浏览器无法自动解包时，请手动取出内层 ZIP 后上传。[上传故障排查](docs/deployment.md#服务端更新包上传失败)

## 界面与通话状态

Windows 教师端、Windows 白板和 iOS 的主要界面采用 AppCraft Pro 的柔光、亮边与圆角设计。白板的实时通话服务注册成功后显示「已启动」，接通后显示「通话中」。[视觉和通话验收](docs/verification.md#界面及通话状态验收)
