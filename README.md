# ClassBoard 课堂白板

面向教室的远程通知和播放工具。教师选中教室后，可以发送文字、图片、录音与定时任务，查看回执和白板主屏幕。Windows 白板接收端负责播放与展示，Linux C 服务负责账号、教室、HTTPS 中转和版本发布。

| 目录 | 用途 |
| --- | --- |
| `Linux/` | C 服务、管理后台、网页控制端及 systemd 部署 |
| `Windows-Receiver/` | Windows x64 白板接收端、附带的通话与开机恢复脚本 |
| `Windows-Teacher/` | Windows 教师端 C# WinForms、发布启动器源码 |
| `Android/` | 安卓原生控制端 2.5 |
| `iOS/` | iPhone 原生控制端 Xcode 工程 |
| `Scriptable/` | iPhone 的 Scriptable 控制脚本 |
| `.github/workflows/` | 安卓和 iOS 构建流程 |

在 ChatGPT 桌面端或本地 Codex 中打开本目录。用 Codex Cloud 时，先将本目录提交到自己的 GitHub 仓库，再在 Codex 选择该仓库。用 CLI 可在本目录运行 `codex`。

新开发任务可从这段话开始：

> 先读 AGENTS.md 和 HANDOFF.md。这是课堂白板多端项目，请以现有高清版为基线继续，优先核对 Windows 白板和教师端能否完成更新，验证后再修改。

## 本地构建

- **Linux**（Debian / Ubuntu）。依赖 C 编译器、make、OpenSSL 和 SQLite3 开发包。安装 `build-essential libssl-dev libsqlite3-dev` 后，运行 `make -C Linux/native`。在 Linux 部署包已有的机器上更新时，保持原服务配置。部署前读 `Linux/部署说明.txt`。源码部署入口是 `sudo bash Linux/deploy.sh 公网IPv4 监听IPv4 端口`。
- **Windows 白板**。装好 Python 3 和 x64 MinGW-w64，从仓库根目录运行 `python Windows-Receiver/source/build.py --output ClassBoard.exe`。运行时保留原教室 INI。若需要离线音色模型，从已发布的白板完整版复制 `Voices/` 到 EXE 旁。现场通话脚本的依赖单独由 `StartCall.cmd` 安装。
- **Windows 教师端**。在 Windows 装好 Visual Studio 2022 的 .NET 桌面生成工具和 .NET Framework 4.8，执行 `Windows-Teacher/source/build.ps1`。这会生成直接运行的 WinForms 程序。验证在线自更新时，用包含外层启动器的发布版，见交接文档。
- **安卓**。安装 JDK 17、Gradle 8.9 和 Android SDK 35。在 `Android/` 运行 `gradle --no-daemon :app:assembleDebug`，或者运行 GitHub Actions 的安卓工作流。
- **iPhone 原生版**。用 Xcode 打开 `iOS/ClassBoard/ClassBoard.xcodeproj`，选择 `ClassBoard` scheme，最低部署版本 iOS 16。GitHub Actions 可构建模拟器包。真机 IPA 另需 Apple 签名及描述文件。签名工作流只读取仓库 Secrets。
- **Scriptable**。将 `Scriptable/ClassBoard-iPhone-HD.scriptable` 导入 Scriptable，使用学校服务器分配的账号。

在仓库根目录运行 `node tests/web-preview.cjs`，可以用模拟接口检查网页预览入口、横屏、拖动数据与停止行为。
