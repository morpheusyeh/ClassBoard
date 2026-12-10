# 开发与构建

本指南适用于从源码构建、修改或验证 ClassBoard 的开发者。部署、协议和验证分别见 [部署与发布](deployment.md)、[接口与兼容性](protocol.md) 和 [测试与验收](verification.md)。

## 仓库结构与入口

| 组件 | 源码入口 | 修改时同时核对 |
| --- | --- | --- |
| Linux HTTPS 中转服务 | `Linux/native/main.c` 启动监听和 TLS，`routes.c` 分发请求，`relay.c` 管理白板连接、指令和回执，`storage.c` 管理 SQLite，`calls.c` 管理通话，`release.h` 管理发布槽位 | `Linux/deploy.sh`、systemd 单元、管理页和各端请求 |
| 浏览器教师端与 Android PWA | `Linux/teacher.html` 聚合教室，`Linux/phone.html` 提供单教室控制，`Linux/call.html` 提供通话 | `Linux/android-worker.js`、`Linux/pcm.js`、白板局域网内嵌页 |
| Windows 白板接收端 | `Windows-Receiver/source/board.c` 是 Win32 入口，`cloud.h` 管理出站 HTTPS，`server.h` 处理直连，`playlist.h` 与 `tasktimer.h` 管理本地定时任务，`audio_monitor.h` 采集 WASAPI | 打包脚本会将 `Windows-Receiver/source/phone.html` 编入 EXE。通话另由 `ClassBoardCall.py` 处理 |
| Windows 教师端 | `Windows-Teacher/source/Teacher.cs` 管理主界面与请求，`Desktop.cs` 管理画面，`Media.cs` 与 `WebRtcView.cs` 管理通话 | `source/build.ps1` 编译 WinForms，`launcher/build_launcher.py` 生成可自更新的发布包 |
| Android 原生端 | `Android/app/src/main/java/school/classboard/teacher/` 下的 `MainActivity.java`、`BoardApi.java`、`CallActivity.java` 与 `BoardAudioMonitor.java` | Gradle 配置、原生 APK 与网页 PWA 的测试范围 |
| iOS 原生端 | `iOS/ClassBoard/Sources/BoardApp.swift`、`Info.plist` 及 Xcode 项目 | `NativeCall`、`BoardViewport`、`BoardListening`、`NativeInbox`，以及 IPA 内的名称、本地化和 WebRTC 框架 |
| iPhone Scriptable | `Scriptable/ClassBoard-iPhone-HD.scriptable` 的 JSON `script` 字段 | 原生 iOS App 与脚本独立打包。脚本部分页面还会加载服务端网页 |

## 各端本地构建

### Linux 服务端与 Web 控制端

使用 Debian 或 Ubuntu，安装 C 编译器、Make、Python 3、OpenSSL 与 SQLite 开发库。Makefile 会从下载中心页面生成 `downloads_html.h`，并从根目录 `VERSION` 读取版本。

```bash
sudo apt-get install build-essential python3 libssl-dev libsqlite3-dev
make -C Linux/native
node tests/web-preview.cjs
```

- `Linux/native/classboard` 是本地编译产物。发布工作流另外构建 x86_64 静态二进制，并在 ZIP 中放到 `Linux/bin/classboard-x86_64`。
- 网页从运行目录加载。单独启动测试服务时，使用临时运行目录和测试 SQLite、TLS 文件。首次启动前创建 `state/db`，执行 `classboard init PUBLIC_IPV4 BIND_IPV4 PORT`，准备相应的 `tls/server.pem` 后运行 `classboard serve`。
- Linux 网页与白板局域网页是两份源文件。修改共享的任务表单、编码或交互时，两边都要核对。

### Windows 白板接收端

安装 Python 3 和 x64 MinGW-w64，确认 `x86_64-w64-mingw32-gcc` 与 `x86_64-w64-mingw32-windres` 可执行。Linux 也可交叉编译。

```bash
python3 Windows-Receiver/source/build.py --output ClassBoard.exe
```

- 单个 EXE 可用于验证编译和基础连接。完整发布 ZIP 还包含 `Voices/`、Sherpa-ONNX 运行库、实时通话和异常恢复脚本。
- 实时通话需要 Windows x64 Python 3.12 与 `py` 启动器。在测试白板运行一次 `StartCall.cmd` 来初始化依赖。看白板、桌面输入和双路监听由 EXE 处理。
- `message_window.h` 负责「发给教师」独立窗口。 `startup.h` 通过 Windows 每用户桌面路径保存快捷方式 `课堂白板 - 发给教师.lnk`，参数为 `--message`。已有接收端时交给同一实例显示，窗口使用已有本地发件队列与 HTTPS 连接。关闭窗口后草稿仍保留在运行进程中。
- 用固定测试目录和测试教室配置升级。保留 `ClassBoard-server.ini`，本地定时任务、素材及发件队列保存在 Windows 用户的 ClassBoard 数据目录。

### Windows 教师端

使用 Windows、Visual Studio 2022 的 .NET 桌面构建工具与 .NET Framework 4.8。

```powershell
./Windows-Teacher/source/build.ps1
python Windows-Teacher/launcher/build_launcher.py --app Windows-Teacher/source/ClassBoardTeacher.exe --output ClassBoardTeacher.exe --zip ClassBoard-Windows-Teacher.zip
```

- 第一条产出 WinForms 程序。第二条为在线更新场景创建外层启动器和完整 ZIP，所需的工具链以当前 `package-all.yml` 为准。
- 首次构建需要访问 NuGet 以获取 WebView2 SDK。机器缺少 WebView2 Runtime 时，应用可以启动内嵌的微软引导安装器，通话仍可使用 HTTPS。

### Android 教师端

使用 JDK 17、Gradle 8.9、Android SDK 35。最低 Android API 24。

```bash
cd Android
gradle --no-daemon :app:assembleDebug
```

产物为 `Android/app/build/outputs/apk/debug/app-debug.apk`。覆盖安装需要原应用签名密钥与一致的应用 ID。调试 APK 的安装与正式版本覆盖升级分别验收。PWA 从 Linux 服务端的 `/android` 打开，单独检查网页部署与缓存行为。

### iOS 原生端

使用 macOS 和 Xcode，打开 `iOS/ClassBoard/ClassBoard.xcodeproj`，选择 `ClassBoard` scheme。最低系统为 iOS 16。Xcode 通过 Swift Package Manager 解析项目固定的 WebRTC 版本。

```bash
cd iOS
xcodebuild -project ClassBoard/ClassBoard.xcodeproj -scheme ClassBoard \
  -configuration Release -destination 'generic/platform=iOS Simulator' \
  -derivedDataPath build CODE_SIGNING_ALLOWED=NO build
```

如需个人侧载包，将目标改为 `generic/platform=iOS`。把 `build/Build/Products/Release-iphoneos/ClassBoard.app` 复制到空的 `Payload/`，压缩为 IPA。务必保留 `Frameworks/WebRTC.framework`。IPA 内 `CFBundleName` 和默认 `CFBundleDisplayName` 为 `ClassroomWhiteboard`，中文显示名由 `zh-Hans.lproj/InfoPlist.strings` 提供。个人侧载用 `org.classboard.localremote`。学校签名版使用所选描述文件对应的显式 App ID，详见 [安装与签名说明](../iOS/安装说明.md)。

### Scriptable

在 iPhone 的 Scriptable 导入 `ClassBoard-iPhone-HD.scriptable`。源码为 JSON，修改时保留 `script` 字段、图标和其余元数据。可用 Node 检查脚本语法，登录、权限和本地 WebView 桥接需在 Scriptable 真机验证。

## 修改、提交与发布

1. 先确认复现端、入口、服务端和白板版本。若修改协议，同时追踪调用端、服务端校验和白板执行方式。
2. 先用测试凭据做最小回归。修改网络或数据模型时，验证旧版本兼容、失败响应、重试和重启后的数据。
3. 记录实际完成的构建、模拟测试与设备联调。GitHub Actions 在用户明确要求时运行。
4. 日常提交沿用当前版本号。发版需单独核对标签、包版本、校验清单和升级方式。生产操作见 [部署与发布](deployment.md)。
