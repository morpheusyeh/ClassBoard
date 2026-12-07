# ClassBoard 课堂白板

面向教室的远程通知、多媒体展示与实时音视频协同系统。教师通过网页、Windows 教师端、Android 或 iPhone 控制端选中教室后，可向教室 Windows 白板发送文字通知（支持语音播报与学生回应）、图片、录音和定时任务，实时查看白板主屏幕并拖拽画面，或直接发起双向实时通话与查看教室摄像头。

---

## 核心功能

- **通知与课堂交互**：全屏文字展示与中文离线语音朗读（支持自定义字号、字体、颜色、语速、重复次数与插播恢复），支持双选项课堂反馈。
- **图片与音频**：支持高分辨率图片展示、多图切换与远程缩放/拖动；支持本地音频、录音发送与配图讲解。
- **定时任务与回执**：支持按日期或单双周/星期循环的定时播报队列、每日免打扰时段与播放状态回执。
- **高清白板桌面预览**：支持 `hdframe` 高清主屏幕回传与远程拖动，白板端提供可见共享提示与本机停止入口。
- **直连实时音视频通话**：教师端发起双向语音或视频通话时，白板端无需现场确认即可按需拉起通话组件直接传输麦克风与摄像头数据；网页端、Windows 教师端与 Android 端均支持通话前及通话中随时开关控制端麦克风。
- **多端统一发布与自更新**：Linux 管理后台提供白板端、教师端、服务端三个独立更新槽位，支持分块上传、SHA-256 校验及自动/手动更新。

---

## 目录结构

| 目录 | 说明 |
| --- | --- |
| [`Linux/`](Linux/) | C11 原生服务端（`native/`）、管理后台（`admin.html`）、网页控制端（`teacher.html` / `phone.html` / `call.html`）及 `systemd` 部署与自动更新脚本 |
| [`Windows-Receiver/`](Windows-Receiver/) | Windows x64 白板接收端源码（`source/`）、实时通话组件（`ClassBoardCall.py` / `StartCall.cmd`）与开机恢复脚本 |
| [`Windows-Teacher/`](Windows-Teacher/) | Windows 教师端 C# WinForms 源码（`source/`）及自更新外层启动器（`launcher/`） |
| [`Android/`](Android/) | Android 原生教师端工程（支持主页面直达实时通话与麦克风开关） |
| [`iOS/`](iOS/) | iPhone 原生教师端 Xcode 工程 |
| [`Scriptable/`](Scriptable/) | iPhone Scriptable 控制脚本（主菜单含“实时通话”直达入口） |
| [`tests/`](tests/) | 网页控制端与交互逻辑模拟测试（`web-preview.cjs`） |
| [`.github/workflows/`](.github/workflows/) | GitHub Actions 全端构建与 Release 自动发布工作流（`package-all.yml` 等） |

---

## 下载与部署

### 1. 获取安装包

前往仓库的 [Releases](../../releases) 页面或 GitHub Actions 构建记录下载对应产物：

- `ClassBoard-Linux-Server.zip`：Linux 服务端完整部署与更新包（含预编译 `Linux/bin/classboard-x86_64` 与完整源码/网页）
- `ClassBoard-Windows-Receiver.zip` / `ClassBoard.exe`：Windows x64 白板接收端（含 `ClassBoardCall.py`、`StartCall.cmd` 及恢复脚本）
- `ClassBoard-Windows-Teacher.zip` / `ClassBoardTeacher.exe`：Windows 教师端
- `ClassBoardTeacher-android.apk`：Android 教师端安装包
- `ClassBoardTeacher-ios.ipa`：iOS 个人签名/侧载包（如需正式证书签名请使用 `.github/workflows/ios.yml`）
- `ClassBoard-iPhone-HD.scriptable`：iPhone Scriptable 脚本

### 2. 部署 Linux 服务端

- 运行环境：Debian / Ubuntu（原生 Linux + `systemd`），依赖 `build-essential`、`libssl-dev`、`libsqlite3-dev`、`python3`。
- 详情请阅读 [`Linux/部署说明.txt`](Linux/部署说明.txt)。部署入口：
  ```bash
  sudo bash Linux/deploy.sh <公网IPv4> <监听IPv4> <HTTPS端口>
  ```
- 部署完成后，访问 `https://<公网IPv4>:<端口>/admin` 登录管理后台，创建教室并导出各教室的 `ClassBoard-server.ini`，以及分配教师账号与教室权限。

### 3. 配置 Windows 白板端

1. 将 `ClassBoard.exe`、`ClassBoardCall.py`、`StartCall.cmd` 及管理后台生成的 `ClassBoard-server.ini` 放在同一目录。
2. 如需离线中文语音播报，请将发布包中的 `Voices/` 文件夹复制到 `ClassBoard.exe` 同级目录。
3. 首次使用实时通话前，需先在白板端运行一次 `StartCall.cmd`（或点击白板主窗口 **“启动实时通话服务”**）初始化 `.call-env` Python 环境；之后运行 `ClassBoard.exe` 即可自动响应教师端直连通话。

---

## 在线升级说明

在管理后台上传对应 ZIP 更新包后（单包上限 128 MB）：

- **Linux 服务端（`server` 槽位）**：上传 `ClassBoard-Linux-Server.zip`，`classboard-auto-update.timer` 每 10 分钟自动校验并应用更新；如需立即生效，可在服务器执行：
  ```bash
  sudo systemctl start classboard-auto-update.service
  # 或指定校验值手动全量更新：
  sudo classboard-update <SHA-256>
  ```
- **Windows 白板端（`release` 槽位）**：上传 `ClassBoard-Windows-Receiver.zip`，白板端点击 **“检查并安装更新”** 即可自动校验替换（自动保留 `ClassBoard-server.ini`、`Voices/` 与本地设置）。
- **Windows 教师端（`teacher` 槽位）**：上传 `ClassBoard-Windows-Teacher.zip`，使用外层启动器运行教师端时可在设置页点击 **“检查教师端更新”**。

---

## 本地构建与测试

- **Linux 服务端**（Ubuntu / Debian）：
  ```bash
  sudo apt-get install -y build-essential libssl-dev libsqlite3-dev
  make -C Linux/native
  ```
- **Windows 白板端**（Python 3 + x64 MinGW-w64）：
  ```bash
  python3 Windows-Receiver/source/build.py --output ClassBoard.exe
  ```
- **Windows 教师端**（Windows + Visual Studio 2022 .NET 桌面生成工具 / .NET Framework 4.8）：
  ```powershell
  ./Windows-Teacher/source/build.ps1
  ```
  *(如需构建带自更新外层启动器的发布版，参见 [`HANDOFF.md`](HANDOFF.md) 与 `Windows-Teacher/launcher/`。)*
- **Android 教师端**（JDK 17 + Gradle 8.9 + Android SDK 35）：
  ```bash
  cd Android && gradle --no-daemon :app:assembleDebug
  ```
- **iPhone 原生版**（macOS + Xcode，最低 iOS 16）：打开 `iOS/ClassBoard/ClassBoard.xcodeproj` 选择 `ClassBoard` scheme 构建，或通过 GitHub Actions 工作流构建。
- **网页端逻辑测试**：
  ```bash
  node tests/web-preview.cjs
  ```

---

## 注意事项

- 请勿向仓库提交真实的 `ClassBoard-server.ini`、设备密钥、教师/管理员密码、TLS 私钥、签名证书或部署数据库。
- 更多开发基线与交接细节请参阅 [`AGENTS.md`](AGENTS.md) 与 [`HANDOFF.md`](HANDOFF.md)。

