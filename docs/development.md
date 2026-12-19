# 开发与构建

`bash tests/regression.sh` 在有 JDK 时同时运行 `tests/PreviewPacerTest.java`。Android 运行 `gradle :app:assembleDebug :app:lintDebug :app:bundleDebug`。Lint 31.7.3 对语言拆分的误报只在 `attachBaseContext` 豁免，构建检查最终配置，验包时核对 `BundleConfig.pb` 的 `LANGUAGE` 维度为 `negate: true`。

全端工作流与独立 APK 构建使用 Ubuntu 托管镜像自带的 sdkmanager。若日志出现 Failed to find package 'tools'，检查是否仍有步骤请求旧版 tools 包。

在仓库根目录用 JDK 17 运行模型目录回归，无需手机或原生识别库。

```sh
javac -encoding UTF-8 -d Android/build/asr-test Android/app/src/main/java/school/classboard/teacher/AsrModelStore.java tests/AsrModelStoreTest.java
java -cp Android/build/asr-test school.classboard.teacher.AsrModelStoreTest
```

Android 本机构建 Release 需设置 `ANDROID_KEYSTORE_FILE`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS` 和签名证书指纹 `ANDROID_CERT_SHA256`。私钥密码不同时另设 `ANDROID_KEY_PASSWORD`。无发布凭据时使用 `:app:assembleDebug`。

页面设计统一使用 [App Craft Pro](../AGENTS.md)。运行 `python3 tests/ios-navigation.py` 编译并测试抽取的 Swift 逻辑。运行 `python3 tests/camera-feed.py` 模拟摄像头，安装 aiortc、PyAV 和 NumPy 后另跑 `python3 tests/rtc-encoder.py`，使用白板实际视频轨道做本地协商和解码。

使用 Swift 5.9 或更新工具链运行 `python3 tests/ios-control.py`。测试编译 `BoardPreview.swift` 中的输入通道、触点处理和坐标函数，用替身提供 UIKit 和网络对象。回归脚本检测到 swiftc 时自动运行。

操控延迟先检查 iOS 的 `BoardApp.swift` 路由与 `BoardPreview.swift` 取帧任务、Windows 教师端的 `ClassroomTransport.cs` 与 `Desktop.cs`、中转的 `relay.c` 和白板的 `lan_route.h`。运行 `python3 tests/preview-browser.py` 验证网页断线后整帧恢复及拒绝授权后停止。

白板本地传输使用 `python3 tests/lan-http.py` 运行 TCP 回环，托盘用 `python3 tests/tray-visibility.py` 编译并模拟菜单动作。两者均需要 C 编译器。另用 Windows 构建验证 WinSock 与 Shell API 的调用。

新增数据库表时同步更新 `Linux/native/database_backup.c` 的快照检查和 `tests/database-backup.py`。运行 `bash tests/regression.sh`，确保临时数据库测试与真实 TLS 服务进程测试均通过。

白板更新器的进程检查与回滚位于 `Windows-Receiver/source/receiver_health.h`。修改时运行 `tests/receiver-health.c` 和白板交叉编译。手动检查不受摘要跳过规则限制，仍需通过完整性、空间及安装条件检查。

Linux 开发环境安装 C 编译器、Make、SQLite 和 OpenSSL 开发库、Node.js 与 Python 3 后执行 `bash tests/regression.sh`。主打包工作流在组件选择前执行同一套检查。Xcode 的 Sources 阶段应包含 Sources 下全部 Swift 文件，每份一次。

更新白板发布流程时，只有发布线程可以先持有 `release_lock` 再获取 `receiver_hash_lock`。轮询读取摘要只取后者。修改 Windows 截屏路径时，直接访问 DIB 像素前须由绘图线程调用 `GdiFlush()`，失败帧不得写入哈希缓存。

## 按功能查找源码注释

以下路径从仓库根目录起算。排查跨端问题时，先确定最后一次成功的操作，再沿表中顺序查找下一步。

| 问题 | 阅读顺序与判断依据 | 回归入口 |
| --- | --- | --- |
| 教师端已发送，白板是否执行？ | 从 `Linux/native/routes.c` 进入 `relay.c`，再看 `Windows-Receiver/source/cloud.h` 与 `board.c`。核对任务编号和设备租约，区分领取任务与执行回执。 | `tests/classroom-transport.py` |
| 切换班级后未读数或已读状态有误 | 先查 `Linux/native/storage.c` 的去重和摘要，再查 `Windows-Teacher/source/Connections.cs`、`Linux/teacher.html` 或 `iOS/ClassBoard/Sources/BoardApp.swift` 的刷新条件。没有新消息时，回执也可能变化。 | `tests/inbox-poll.cjs` |
| 播放记录展开后跳条 | `Windows-Receiver/source/receipts.h` 每页归档 20 条。对照 iOS 的 `NativePlanner`、Windows 的 `Teacher.cs` 和两份 `phone.html`，检查每次展开 30 条后剩余记录的衔接。 | `tests/playback-history.c`、`tests/playback-display.cjs` |
| 网络切换后上传停滞 | 对照 `Linux/native/files.c` 与 `Windows-Receiver/source/media_upload.h`，分别检查中转文件是否可领取、白板已确认的偏移和最终保存结果。 | `tests/file-chunk.c`、`tests/media-upload-core.c`、`tests/classroom-transport.py` |
| 更新包上传后未生效 | 对照 `Linux/classboard-auto-update` 的摘要与 `Linux/classboard-update` 的安装步骤。首次启用会登记已有包的摘要，避免重复安装。 | 见[验收说明](verification.md) |

## 开发检查

播放记录界面改动后运行 `node tests/playback-display.cjs`。同时核对 NativePlanner、Teacher.cs、Linux/phone.html 和 Windows-Receiver/source/phone.html。

## 从改动定位测试

| 变更 | 需要一起看的代码 | 从仓库根目录运行 |
| --- | --- | --- |
| 教师收件消息 | `storage.c` 的 `VISIBLE_INBOX`、`routes.c`、`BoardApp.swift` 的 `watchInbox`、`Connections.cs` 的 `PollInbox`、`teacher.html` 的 `pollInbox` | `node tests/inbox-poll.cjs` 与下方 HTTPS 测试 |
| 实时讲话和拖图 | `relay.c` 的 `phone`、`next_device_job` 及白板的 `scene` 处理 | `make -C Linux/native && python3 tests/classroom-transport.py` |
| 中转文件下载 | `files.c`、白板的 `cloud_files.h` 和 `file_chunk.h` | `cc -std=c11 -Wall -Wextra tests/file-chunk.c -o /tmp/cb-chunk && /tmp/cb-chunk` |
| 个人侧载包 | 仓库 `VERSION`、iOS `Info.plist` 和中文本地化 | `python3 tests/ios-ipa.py ClassBoardTeacher-ios.ipa` |

版本升级时同步根目录 `VERSION` 和 iOS 的 `CFBundleShortVersionString`，递增 `CFBundleVersion`。Windows 教师端标题读取构建时写入的程序集版本。Linux 本地更换版本号后先运行 `make -C Linux/native clean` 再构建，以免沿用旧二进制。发布说明提取自 CHANGELOG 中与标签同名的二级标题。

## 对话和菜单维护

`Windows-Receiver/source/receipts.h` 使用固定大小的当前页和历史页缓存。`RECEIPT_LIMIT` 同时影响二进制文件布局和单次 H2 响应大小。保持旧格式可读，增加条数通过翻页完成。大历史测试见[验收说明](verification.md)。

- `storage.c` 统一处理清空范围。修改收件、回复、旧版回复或白板对话查询时，先按教室及身份过滤再进行游标分页。保留单条删除、回执和清空各自的语义。
- `Workspace.cs` 按行绘制菜单，鼠标悬停仅更新相邻的旧、新命中区域。`Appearance.cs` 的外观配置第三行保存菜单字号选项，旧两行配置默认跟随界面。
- 修改文件大小时同时核对原生端、学校网页、白板内嵌网页、`server.h`、`local_files.h`、`cloud_files.h` 和 `Linux/native/files.c`。运行 `python3 tests/classroom-transport.py` 检查会话权限、清空游标和中转边界。

本指南适用于从源码构建、修改或验证 ClassBoard 的开发者。部署、协议和验证分别见 [部署与发布](deployment.md)、[接口与兼容性](protocol.md) 和 [测试与验收](verification.md)。

## 仓库结构与入口

| 组件 | 源码入口 | 修改时同时核对 |
| --- | --- | --- |
| Linux HTTPS 中转服务 | `Linux/native/main.c` 启动监听和 TLS，`routes.c` 分发请求，`relay.c` 管理白板连接、指令和回执，`storage.c` 管理 SQLite，`calls.c` 管理通话，`release.h` 管理发布槽位 | `Linux/deploy.sh`、systemd 单元、管理页和各端请求 |
| 浏览器教师端与 Android PWA | `Linux/teacher.html` 聚合教室，`Linux/phone.html` 提供单教室控制，`Linux/call.html` 提供通话 | `Linux/android-worker.js`、`Linux/pcm.js`、白板局域网内嵌页 |
| Windows 白板接收端 | `Windows-Receiver/source/board.c` 是 Win32 入口，`cloud.h` 管理出站 HTTPS，`server.h` 处理直连，`playlist.h` 与 `tasktimer.h` 管理本地定时任务，`audio_monitor.h` 采集 WASAPI | 打包脚本会将 `Windows-Receiver/source/phone.html` 编入 EXE。通话另由 `ClassBoardCall.py` 处理 |
| Windows 教师端 | `Windows-Teacher/source/Teacher.cs` 管理主界面与请求，`Desktop.cs` 管理画面，`TeacherPreferences.cs` 恢复本机工作台偏好，`InboxImagePreview.cs` 负责收件原图预览，`Media.cs` 与 `WebRtcView.cs` 管理通话 | `source/build.ps1` 编译 WinForms，`launcher/build_launcher.py` 生成可自更新的发布包 |
| Android 原生端 | `Android/app/src/main/java/school/classboard/teacher/` 下的 `MainActivity.java`、`BoardApi.java`、`BoardSession.java`、`BoardAppearance.java`、`CallActivity.java`、`InboxActivity.java`、`InboxPushManager.java`、`InboxPushService.java`、`InboxPollJobService.java`、`InboxWakeReceiver.java`、`BootReceiver.java`、`SettingsActivity.java`、`PhotoAdjustActivity.java`、`QrScannerActivity.java`、`LiveSpeechSession.java`、`BoardAudioMonitor.java` 等 | Gradle 配置（含 ZXing 与自适应图标资源）、原生 APK、固定签名、Android 13+ 推送权限及网页 PWA 的测试范围 |
| iOS 原生端 | `iOS/ClassBoard/Sources/`、`Info.plist` 及 Xcode 项目 | BoardApp 入口与收件、BoardSession 会话、LiveCall 通话、CallVideo 视频、AudioBuffers 音频、MediaPanel 媒体、BoardPreview 预览、BoardAppearance 主题。验包时核对名称、本地化和 WebRTC 框架 |
| iPhone Scriptable | `Scriptable/ClassBoard-iPhone-HD.scriptable` 的 JSON `script` 字段 | v3.6.10 后停止打包脚本。脚本部分页面还会加载服务端网页 |

学校单教室控制页与白板局域网网页分别随 Linux 和 Windows 白板发布。更改单教室表单的可记忆选项时，两份页面需同步核对，并保留各自的登录流程。新增偏好明确读取范围和默认值，旧设备没有对应数据时直接使用现有默认值。

## 各端本地构建

### Linux 服务端与 Web 控制端

使用 Debian 或 Ubuntu，安装 C 编译器、Make、Python 3、OpenSSL 与 SQLite 开发库。Makefile 会从下载中心页面生成 `downloads_html.h`，并从根目录 `VERSION` 读取版本。

```bash
sudo apt-get install build-essential python3 libssl-dev libsqlite3-dev
make -C Linux/native
node tests/web-preview.cjs
```

- `Linux/native/classboard` 是本地编译产物。发布时把根目录 `VERSION` 写入 ZIP 的 `Linux/VERSION`，使用 ZIP Stored 保存。发布工作流另外构建 x86_64 静态二进制，并在 ZIP 中放到 `Linux/bin/classboard-x86_64`。
- 网页从运行目录加载。单独启动测试服务时，使用临时运行目录和测试 SQLite、TLS 文件。首次启动前创建 `state/db`，执行 `classboard init PUBLIC_IPV4 BIND_IPV4 PORT`，准备相应的 `tls/server.pem` 后运行 `classboard serve`。
- `Linux/native/files.c` 管理课堂文件暂存、传输限额和送达状态。接收端 `cloud_files.h` 使用独立 WinHTTP 连接写入系统下载文件夹。
- 发布包版本解析见 `Linux/native/package_version.py`。Makefile 生成 `package_version_command.h`，将解析逻辑编入服务端二进制。服务端运行时使用部署环境已有的系统 Python 3，后台更新 ZIP 时解析器随二进制一起更新。
- Linux 网页与白板局域网页是两份源文件。修改共享的任务表单、编码或交互时，两边都要核对。

### Windows 白板接收端

安装 Python 3 和 x64 MinGW-w64，确认 `x86_64-w64-mingw32-gcc` 与 `x86_64-w64-mingw32-windres` 可执行。Linux 也可交叉编译。

```bash
python3 Windows-Receiver/source/build.py --output ClassBoard.exe
```

- 单个 EXE 可用于验证编译和基础连接。完整发布 ZIP 还包含 `Voices/`、Sherpa-ONNX 运行库、实时通话和异常恢复脚本。
- `appearance.h` 提供管理页、发件窗口、课堂展示和更新状态共用的配色与绘制函数。
- `message_image_editor.h` 在独立 Win32 窗口中编辑待发附件。编辑用原像素位图，预览按窗口缩放。支持最长边 8192 像素、最多 2400 万像素的编辑用图，导出受原发件接口 8 MiB 限制。
- 实时通话需要 Windows x64 Python 3.12 与 `py` 启动器。在测试白板运行一次 `StartCall.cmd` 来初始化依赖。看白板、桌面输入和双路监听由 EXE 处理。
- `message_window.h` 负责「发给教师」独立窗口。 `startup.h` 通过 Windows 每用户桌面路径保存快捷方式 `课堂白板 - 发给教师.lnk`，参数为 `--message`。已有接收端时交给同一实例显示，窗口使用已有本地发件队列与 HTTPS 连接。关闭窗口后草稿仍保留在运行进程中。发件快捷方式显式使用接收端的图标资源，启动时会刷新旧快捷方式。`message_voice.h` 管理默认麦克风和听写状态，并与播放字幕共享 `asr.h` 的离线识别引擎。
- 用固定测试目录和测试教室配置升级。保留当前 Windows 用户的 ClassBoard 数据目录。旧版教室同时保留 `ClassBoard-server.ini`。账号登录的设备凭据用该 Windows 用户的 DPAPI 保护。

### Windows 教师端

`MessageReplies.cs` 复用收件序号、教室连接和 WinForms 外观显示回复。听写依赖 .NET Framework 自带的 `System.Speech.dll` 和 Windows 安装的听写语言。构建端需安装 .NET Framework 4.8 Developer Pack，脚本从其引用程序集目录读取 System.Speech。iOS Speech 框架需要麦克风与语音识别权限，支持设备端中文识别时优先使用。网页通过 Web Speech API 听写，在不支持的浏览器中使用系统键盘听写。

使用 Windows、Visual Studio 2022 的 .NET 桌面构建工具与 .NET Framework 4.8。

```powershell
./Windows-Teacher/source/build.ps1
python Windows-Teacher/launcher/build_launcher.py --app Windows-Teacher/source/ClassBoardTeacher.exe --output ClassBoardTeacher.exe --zip ClassBoard-Windows-Teacher.zip
```

- 第一条产出 WinForms 程序。第二条为在线更新场景创建外层启动器和完整 ZIP，所需的工具链以当前 `package-all.yml` 为准。
- Windows 教师端和白板端的完整 ZIP 使用 Stored 格式保存根目录 `ClassBoard.VERSION`。后台读取该文件作为下载中心版本。
- `Appearance.cs` 应用主窗口和独立应用窗口的主题与字号。 预览入口先通过状态接口检查连通性，内嵌预览和独立窗口的请求使用可取消的超时。卡片、媒体操作栏和按钮使用 `Teacher.cs` 中的共用样式。
- 首次构建需要访问 NuGet 以获取 WebView2 SDK。机器缺少 WebView2 Runtime 时，应用可以启动内嵌的微软引导安装器，通话仍可使用 HTTPS。

### Android 教师端

使用 JDK 17、Gradle 8.9、Android SDK 35，最低 Android API 24（`targetSdk 34`）。

```bash
cd Android
gradle --no-daemon :app:assembleDebug
```

产物为 `Android/app/build/outputs/apk/debug/app-debug.apk`。覆盖安装需要原应用签名密钥与一致的应用 ID；CI（`.github/workflows/build-apk.yml`）已通过 `ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD` 在 `Android/app/build.gradle` 中配置固定 PKCS#12 签名并经 `apksigner` 校验（从旧临时调试签名包升级需卸载一次，此后可直接覆盖安装）。调试 APK 的安装与正式版本覆盖升级分别验收。PWA 从 Linux 服务端的 `/android` 打开，单独检查网页部署与缓存行为。

### iOS 原生端

使用 macOS 和 Xcode，打开 `iOS/ClassBoard/ClassBoard.xcodeproj`，选择 `ClassBoard` scheme。最低系统为 iOS 16。Xcode 通过 Swift Package Manager 解析项目固定的 WebRTC 版本。

`BoardAppearance.swift` 中的 `BoardAppearance` 处理应用主题和动态字号。普通页面使用共用背景和操作栏，全屏媒体控件使用独立的深色媒体配色。

iOS 界面使用中文源文案作为本地化键，英文翻译放在 `en.lproj/Localizable.strings`。带变量的界面提示使用完整格式字符串，并保持中英文参数类型一致。权限说明和桌面显示名使用对应语言的 `InfoPlist.strings`。

```bash
cd iOS
xcodebuild -project ClassBoard/ClassBoard.xcodeproj -scheme ClassBoard \
  -configuration Release -destination 'generic/platform=iOS Simulator' \
  -derivedDataPath build CODE_SIGNING_ALLOWED=NO build
```

手动运行「Build personal iPhone IPA」时，可选择 macOS 15 或 macOS 26 托管 runner。两个选项使用同一 Xcode 项目并上传个人侧载 IPA。

如需个人侧载包，将目标改为 `generic/platform=iOS`。把 `build/Build/Products/Release-iphoneos/ClassBoard.app` 复制到空的 `Payload/`，压缩为 IPA。务必保留 `Frameworks/WebRTC.framework`。IPA 内 `CFBundleName` 和默认 `CFBundleDisplayName` 为 `ClassroomWhiteboard`，中文显示名由 `zh-Hans.lproj/InfoPlist.strings` 提供。个人侧载用 `org.classboard.localremote`。学校签名版使用所选描述文件对应的显式 App ID，详见 [安装与签名说明](../iOS/安装说明.md)。

### Scriptable（历史版本）

v3.6.10 为最终发行版。后续 iPhone 开发、编译和验收使用上方原生 iOS 工程。

## 修改、提交与发布

1. 先确认复现端、入口、服务端和白板版本。若修改协议，同时追踪调用端、服务端校验和白板执行方式。
2. 先用测试凭据做最小回归。修改网络或数据模型时，验证旧版本兼容、失败响应、重试和重启后的数据。
3. 记录实际完成的构建、模拟测试与设备联调。GitHub Actions 在用户明确要求时运行。
4. 日常提交沿用当前版本号。发版需单独核对标签、包版本、校验清单和升级方式。生产操作见 [部署与发布](deployment.md)。

受维护的 GitHub Actions 工作流使用 Node.js 24 版的 GitHub 官方组件（checkout v5、upload-artifact v6、download-artifact v7）。它们运行在 GitHub 托管构建机上，无需在本机为此安装 Node.js。

## 验证自动直连与拖图协议

运行 `cc -std=c11 -Wall -Wextra tests/media-upload-core.c -o /tmp/cb-upload-test && /tmp/cb-upload-test` 测试白板状态机。`python3 tests/classroom-transport.py` 还会核对新媒体指令的中转及班级隔离。


构建 Linux 服务端后运行 `python3 tests/classroom-transport.py`。测试用临时学校服务、测试账号及模拟白板验证跨教室授权和 WebSocket 位移。白板和 Windows 教师端需要编译新源码，iOS 还需用 Xcode 真机确认本地网络权限与切网行为。

## AppCraft Pro 原生界面

Windows 教师工作台的柔光底场和光学曲面在 `Windows-Teacher/source/WorkspaceOptics.cs`，白板共用曲面在 `Windows-Receiver/source/appearance.h`，iOS 使用 `BoardBackdrop`、`BoardGlassSurface` 和 `BoardPressStyle`。字体为 Noto Sans SC 的界面子集，命名为 ClassBoard Sans，许可文件与字体同目录。更新文案时核对两个字重的字形覆盖。教师端导航和 iOS 切页尊重系统减少动画设置。AppCraft Pro 的网页审计脚本面向 HTML 和 TSX，原生端按桌面与手机验收表检查。
