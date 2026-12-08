<div align="center">

# ClassBoard 课堂白板

**面向多教室场景的全端远程通知、多媒体展示与高清实时音视频协同系统**

[![Release](https://img.shields.io/github/v/release/morpheusyeh/ClassBoard?label=Release&color=176754)](https://github.com/morpheusyeh/ClassBoard/releases)
[![Server](https://img.shields.io/badge/Server-Linux%20C11%20%2B%20systemd-183e35)](#1-linux-服务端安装)
[![Receiver](https://img.shields.io/badge/Whiteboard-Windows%20x64-115f64)](#2-windows-白板接收端安装)
[![Clients](https://img.shields.io/badge/Clients-Web%20%7C%20Windows%20%7C%20Android%20%7C%20iOS-20573f)](#3-教师控制端安装与接入)

[功能特性](#-核心功能) · [系统架构](#-系统架构) · [安装部署](#-安装与部署步骤) · [在线升级](#-在线升级与版本管理) · [本地构建](#-本地编译与测试) · [常见问题](#-常见问题排查)

</div>

---

## ✨ 核心功能

| 模块 | 能力说明 |
| --- | --- |
| **文字通知与语音播报** | 全屏展示文字并支持离线中文语音朗读（自定义字号、字体、颜色、语速、音量与播报次数），支持插播恢复、定时播报队列、每日免打扰与学生双选项回应 |
| **高清图片与音频** | 支持高分辨率图片展示、多图组切换（白板保留最近 9 张）、拼图展示及远程缩放/拖动；支持本地音频、录音发送、配图讲解与单向实时讲话 |
| **高清白板桌面预览** | 经学校 HTTPS 服务实时回传主屏幕（`hdframe`，长边最高 `1920px`），支持横屏预览与远程拖动图片 |
| **高清直连实时音视频** | 教师端可随时直接发起双向语音或 **1080p / 360 KB 高清摄像头**通话，无需白板端现场确认；支持通话前及通话中随时开关控制端麦克风（静音时仅收听/看画面） |
| **多端统一入口** | 覆盖网页端（桌面/移动端 PWA）、Windows 教师端、Android 原生 App、iPhone 原生 App 与 Scriptable 脚本，主页面直达实时通话 |
| **自动化运维与更新** | 原生 C11 + SQLite + OpenSSL 低开销中转服务，内置 Let's Encrypt IP 证书自动续期、三端后台更新槽位（每 5 分钟自动检查服务端更新）与白板开机恢复机制 |

---

## 🏗 系统架构

```mermaid
flowchart LR
    subgraph Control["教师控制端（任选其一）"]
        W["Web 网页 / PWA"]
        WT["Windows 教师端"]
        AN["Android 原生端"]
        IOS["iOS 原生 / Scriptable"]
    end

    subgraph Server["Linux 中转服务端（原生 C11 + SQLite + TLS）"]
        API["HTTPS 鉴权与指令中转<br/>/admin · /teacher · /call · /b/{room}"]
        REL["三端发布与更新槽位<br/>release · teacher · server"]
    end

    subgraph Board["教室 Windows 白板端"]
        EXE["ClassBoard.exe<br/>通知 / 播报 / 桌面预览 / 自更新"]
        CALL["ClassBoardCall.py<br/>按需拉起 · 高清摄像头 & 麦克风直传"]
    end

    W & WT & AN & IOS -- "HTTPS (教师账号 + 教室权限)" --> API
    EXE -- "出站 HTTPS 长轮询 (BoardKey)" --> API
    EXE -- "按需拉起通话会话" --> CALL
    CALL -- "双向 PCM16 + HD JPEG" --> API
    REL -. "分块校验更新" .-> EXE
    REL -. "分块校验更新" .-> WT
```

### 仓库目录

| 目录 / 文件 | 用途说明 |
| --- | --- |
| [`VERSION`](VERSION) | 全端统一版本号源（当前 `3.6.2`） |
| [`Linux/`](Linux/) | C11 服务端源码（`native/`）、管理后台（`admin.html`）、网页控制端（`teacher.html` / `phone.html` / `call.html`）、`deploy.sh` 及 `systemd` 单元 |
| [`Windows-Receiver/`](Windows-Receiver/) | Windows x64 白板端源码（`source/`）、直连通话组件（`ClassBoardCall.py` / `StartCall.cmd`）及开机异常恢复脚本 |
| [`Windows-Teacher/`](Windows-Teacher/) | Windows 教师端 C# WinForms 源码（`source/`）及自更新外层启动器（`launcher/`） |
| [`Android/`](Android/) | Android 原生教师端 Gradle 工程 |
| [`iOS/`](iOS/) | iPhone 原生教师端 Xcode 工程（iOS 16+） |
| [`Scriptable/`](Scriptable/) | iPhone Scriptable 控制脚本（主菜单直达“实时通话”） |
| [`tests/`](tests/) | 网页预览与拖动交互自动化测试（`web-preview.cjs`） |
| [`.github/workflows/`](.github/workflows/) | GitHub Actions 增量构建与 Release 发布工作流（`package-all.yml` 等） |

---

## 🚀 安装与部署步骤

> **安装包获取**：前往本仓库 [Releases](https://github.com/morpheusyeh/ClassBoard/releases) 下载最新版本的压缩包与客户端文件（含 `SHA256SUMS.txt` 校验清单）。

### 1. Linux 服务端安装

**环境要求**
- 系统：Debian / Ubuntu 64 位（`x86_64` 可直接使用发布包内预编译二进制；其他架构需安装 `build-essential libssl-dev libsqlite3-dev` 自动源码编译），启用 `systemd` 且已安装系统 `python3`（≥ 3.6）、`curl`、`openssl`。
- 网络：具备固定公网 IPv4，并在云安全组与防火墙放行 **TCP 80**（用于 Let's Encrypt 公网 IP 证书签发与自动续期）及自定义 **HTTPS 端口**（如 `8443` 或 `443`）。

**安装步骤**

1. 下载并解压 `ClassBoard-Linux-Server.zip` 到服务器临时目录，执行部署脚本：
   ```bash
   unzip ClassBoard-Linux-Server.zip -d classboard-setup
   cd classboard-setup
   sudo bash Linux/deploy.sh <公网IPv4> 0.0.0.0 <HTTPS端口>
   # 示例：sudo bash Linux/deploy.sh 203.0.113.10 0.0.0.0 8443
   ```
2. 按终端提示输入证书通知邮箱完成 HTTPS 证书签发。
3. **保存初始管理员密码**：首次安装时终端会打印 `admin` 的随机初始密码（仅显示一次）。
4. 安装结束后程序会自动执行本机 HTTPS 健康检查。在浏览器访问管理后台：
   ```text
   https://<公网IPv4>:<HTTPS端口>/admin
   ```
5. 在后台完成基础配置：
   - **「教室」页**：添加教室编号（如 `class1`）与名称（如 `八年级（1）班`），点击 **「下载配置」** 获取该教室专属的 `ClassBoard-server.ini`。
   - **「手机账号」页**：创建教师登录账号（密码 10~128 字节）并勾选其有权控制的教室。

<details>
<summary>📌 常用 Linux 服务端维护命令</summary>

```bash
# 查看服务运行状态与最近日志
sudo systemctl status classboard-relay
sudo journalctl -u classboard-relay -n 40 --no-pager

# 查看证书续期与每 5 分钟自动更新定时器
systemctl list-timers classboard-renew.timer classboard-auto-update.timer

# 查看或修改监听地址与端口
cd /opt/classboard-relay
sudo -u classboard-relay ./classboard show-network
sudo -u classboard-relay ./classboard set-network 0.0.0.0 8443
sudo systemctl restart classboard-relay

# 重置管理员密码（旧管理员会话随即失效）
cd /opt/classboard-relay
sudo -u classboard-relay ./classboard reset-admin

# 检查服务健康与当前版本号
curl https://<公网IPv4>:<HTTPS端口>/health
curl https://<公网IPv4>:<HTTPS端口>/version
```

</details>

---

### 2. Windows 白板接收端安装

**环境要求**
- Windows 10 / 11 x64 教室白板电脑（只需能出站访问学校 HTTPS 服务器，无需公网端口映射）。
- 如需使用高清摄像头与双向语音通话，需安装 **64 位 Python 3.12**（勾选 `py` 启动器）。

**安装步骤**

1. 在固定目录（如 `D:\ClassBoard\`）解压 `ClassBoard-Windows-Receiver.zip`，得到：
   - `ClassBoard.exe`
   - `ClassBoardCall.py`、`StartCall.cmd`
   - `EnableRecovery.cmd`、`DisableRecovery.cmd`、`ReceiverRecovery.ps1`
2. 将管理后台为该教室生成的配置文件重命名为 **`ClassBoard-server.ini`**，放入 `ClassBoard.exe` 同级目录（注意去掉浏览器可能添加的 `(1)` 后缀）。
3. **（可选）离线中文语音包**：如需离线高自然度中文播报，将完整发布包中的 `Voices/` 目录复制到 `ClassBoard.exe` 旁；未放置时会自动回退到 Windows 系统中文语音。
4. **初始化实时通话环境（每台白板仅需首次执行一次）**：
   - 运行 `ClassBoard.exe`，点击 **「连接我的服务器」** 确认状态变为“服务器已连接”，再点击 **「启用开机自启」**（建议顺便设置教师管理密码，并可按需运行 `EnableRecovery.cmd` 启用异常退出自动拉起）。
   - 双击 **`StartCall.cmd`**（或点击白板主窗口 **「启动实时通话服务」**），等待自动创建 `.call-env` 并安装 `requests`、`sounddevice`、`opencv-python`、`pillow` 依赖。
   - 初始化完成后，之后重启电脑只需运行 `ClassBoard.exe`，教师端发起音视频通话时白板会自动拉起通话组件直接传输数据，无需现场确认。

---

### 3. 教师控制端安装与接入

<table>
<tr>
<th width="22%">控制端</th>
<th width="78%">安装与使用步骤</th>
</tr>
<tr>
<td><b>🌐 网页端 / PWA</b></td>
<td>
无需安装。手机或电脑浏览器直接打开 <code>https://&lt;公网IPv4&gt;:&lt;端口&gt;/teacher</code>（安卓 PWA 入口为 <code>/android</code>），使用教师账号登录后即可管理授权教室，在教室列表中直接点击 <b>「实时通话」</b> 进入 <code>/call</code>（支持开关控制端麦克风与摄像头）。
</td>
</tr>
<tr>
<td><b>💻 Windows 教师端</b></td>
<td>
1. 从 Release 下载 <code>ClassBoardTeacher.exe</code>（或解压 <code>ClassBoard-Windows-Teacher.zip</code>）到当前用户可写目录。<br/>
2. 确保系统具备 <b>.NET Framework 4.8</b>，双击运行并输入服务器 HTTPS 地址、教师账号与密码登录。<br/>
3. 在「实时讲话与通话」页可勾选/取消 <b>「开启教师端麦克风」</b>，直接发起双向语音或高清摄像头音视频通话。
</td>
</tr>
<tr>
<td><b>🤖 Android 教师端</b></td>
<td>
1. 从 Release 下载 <code>ClassBoardTeacher-android.apk</code> 安装到安卓手机（Android 7.0+）。<br/>
2. 首次打开输入服务器 HTTPS 地址和教师账号登录。<br/>
3. 主页面顶部卡片可直接查看/横屏预览白板画面，或点击 <b>「实时通话」</b> 进入对讲界面（支持通话前/通话中随时开关手机麦克风，关闭时不申请麦克风权限）。
</td>
</tr>
<tr>
<td><b>📱 iPhone Scriptable</b></td>
<td>
1. 在 App Store 安装 <b>Scriptable</b>。<br/>
2. 从 Release 下载 <code>ClassBoard-iPhone-HD.scriptable</code> 并导入 Scriptable。<br/>
3. 运行脚本登录学校服务器账号，主菜单直接提供「发文字」「图片与语音」「看白板屏幕」与 <b>「实时通话」</b> 入口。
</td>
</tr>
<tr>
<td><b>🍎 iPhone 原生 App</b></td>
<td>
1. <b>个人侧载</b>：从 Release 下载 <code>ClassBoardTeacher-ios.ipa</code>，使用 AltStore / SideStore 签名安装（iOS 16+）。<br/>
2. <b>企业 / Ad Hoc 正式签名</b>：在仓库 Settings → Secrets 配置 <code>IOS_P12_BASE64</code>、<code>IOS_P12_PASSWORD</code>、<code>IOS_PROFILE_BASE64</code>，手动运行 <code>.github/workflows/ios.yml</code>（选择 <code>signed-ipa</code>），详见 <a href="iOS/安装说明.md"><code>iOS/安装说明.md</code></a>。
</td>
</tr>
</table>

---

## 🔄 在线升级与版本管理

管理后台提供三个独立的更新包发布槽位（单包上限 **128 MB**，分块上传 + SHA-256 校验）：

| 后台槽位 | 上传文件 | 更新方式与注意事项 |
| --- | --- | --- |
| **服务端更新**（`server`） | `ClassBoard-Linux-Server.zip` | 内含预编译 `Linux/bin/classboard-x86_64` 与全部网页。服务器 `classboard-auto-update.timer` **每 5 分钟**自动校验并热更新，健康检查失败会自动回滚。如需立即升级或更新 `systemd` 单元，在服务器执行：<br/>`sudo classboard-update`（或 `sudo systemctl start classboard-auto-update.service`） |
| **白板更新**（`release`） | `ClassBoard-Windows-Receiver.zip` | 在白板主窗口点击 **「检查并安装更新」**，原生更新器自动校验解压、替换文件并重启（失败自动回滚），**自动保留** `ClassBoard-server.ini`、`Voices/`、`.call-env/` 与本地密码设置 |
| **教师端更新**（`teacher`） | `ClassBoard-Windows-Teacher.zip` | 使用外层启动器发行版运行的 Windows 教师端，在「播放设置」页点击 **「检查教师端更新」** 即可自动替换并重启 |

> **版本号查看**：
> - 服务端：访问 `GET /version`，或查看管理后台顶部标题栏（如 `v3.3.0`）。
> - Windows 白板端：主窗口右上角显示当前版本号，文件属性亦含 PE `VERSIONINFO`。
> - Windows 教师端 / Android：分别在窗口标题栏与应用信息中查看。

---

## ⚙️ GitHub Actions 增量构建与发版

工作流 [`.github/workflows/package-all.yml`](.github/workflows/package-all.yml) 已配置为**智能增量编译**：

- **日常提交推送（`push`）**：自动通过 `Detect Changed Components` 检测改动目录，**仅编译发生变更的对应端**（例如只改了 `Linux/` 就只构建服务端包；只改了 `README.md` 则跳过全部编译），**不会**自动发布 Release。
- **手动定向编译**：在 Actions → `Package ClassBoard Clients` → `Run workflow`，可在 `target` 中指定单个端（`linux` / `receiver` / `teacher` / `android` / `ios`）或 `all`。
- **正式发布 Release**：按需更新根目录 [`VERSION`](VERSION) 后，推送 `v*` 标签（如 `git tag v3.3.1 && git push origin v3.3.1`），或在 `Run workflow` 勾选 `publish_release: true`，即会自动全端构建并发布含 `SHA256SUMS.txt` 的 GitHub Release。

---

## 🛠 本地编译与测试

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
  *(外层自更新启动器打包说明详见 [`HANDOFF.md`](HANDOFF.md) 与 [`Windows-Teacher/launcher/`](Windows-Teacher/launcher/)。)*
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
<summary><b>1. 教师端发起实时通话提示“白板未在线、通话组件未就绪”</b></summary>

- 确认白板端 `ClassBoard.exe` 已显示“服务器已连接”，且 `ClassBoard-server.ini` 中的 `Room` / `BoardKey` 与后台一致。
- 确认白板端已至少运行过一次 `StartCall.cmd`（检查 `ClassBoard.exe` 同级目录下是否存在 `.call-env\Scripts\pythonw.exe` 和 `ClassBoardCall.py`）。

</details>

<details>
<summary><b>2. 后台上传了服务端更新包，但网页端仍显示旧页面</b></summary>

- 检查自动更新定时器是否启用及运行日志：
  ```bash
  sudo systemctl status classboard-auto-update.timer
  sudo journalctl -u classboard-auto-update.service -n 30 --no-pager
  ```
- 若之前安装版本较旧，建议执行一次 `sudo classboard-update` 刷新 `/etc/systemd/system/` 中的 5 分钟定时器与最新脚本；之后即可每 5 分钟自动更新。

</details>

<details>
<summary><b>3. 白板收到朗读通知但教室没有声音</b></summary>

- 检查 Windows 音量设置与默认音频输出设备（确保指向白板扬声器或 HDMI 音频输出）。
- 点击白板主窗口的 **「测试中文朗读」** 验证；若未复制 `Voices/` 离线语音包，请确认 Windows 已安装中文语音包。

</details>

<details>
<summary><b>4. 如何备份与迁移服务器数据？</b></summary>

- 停止 `classboard-relay.service` 后备份 `/opt/classboard-relay/state/db`、`/opt/classboard-relay/tls` 与 `/opt/classboard-relay/state/boards`（或使用 SQLite 在线备份）。
- **切勿**将真实教室 `ClassBoard-server.ini`、设备密钥、教师/管理员密码、TLS 私钥、签名材料或生产数据库提交到 Git 仓库。

</details>

---

更多开发规范、协议细节与历史交接记录请参阅 [`AGENTS.md`](AGENTS.md) 与 [`HANDOFF.md`](HANDOFF.md)。
