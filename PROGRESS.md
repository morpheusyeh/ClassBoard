# 当前开发进度

- 已核对[移动端预览与视频调速参数](docs/network-performance.md)。后续按[验收说明](docs/verification.md)分别记录直连、中转、WebRTC 和 HTTPS 的真机结果。当前未测得实际帧率或延迟改善幅度。

- 本地 Android 3.6.17（33）Debug APK、AAB、Lint、预览节奏测试、MinGW x64 白板编译和跨端回归通过。待 Xcode 编译与同网真机测量，未发布。 Android Lint 0 错误、0 警告，已核对 AAB 语言拆分配置。

- 已修复 **Android「媒体」子页底部操作栏按钮重复叠加** 及 **全部 13 类 Android Lint 警告**（[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java)、[CallActivity.java](Android/app/src/main/java/school/classboard/teacher/CallActivity.java)、[SettingsActivity.java](Android/app/src/main/java/school/classboard/teacher/SettingsActivity.java)、[InboxActivity.java](Android/app/src/main/java/school/classboard/teacher/InboxActivity.java)、[PhotoAdjustActivity.java](Android/app/src/main/java/school/classboard/teacher/PhotoAdjustActivity.java)、[PhotoDrag.java](Android/app/src/main/java/school/classboard/teacher/PhotoDrag.java)、[InboxPushManager.java](Android/app/src/main/java/school/classboard/teacher/InboxPushManager.java)、[InboxPushService.java](Android/app/src/main/java/school/classboard/teacher/InboxPushService.java)、[QrScannerActivity.java](Android/app/src/main/java/school/classboard/teacher/QrScannerActivity.java)、[AndroidManifest.xml](Android/app/src/main/AndroidManifest.xml)、[build.gradle](Android/app/build.gradle) 及图标/备份/快捷方式资源）：原地切换媒体/课堂子页前清空底部操作栏并同步显隐；加固 WebRTC 同源与按需媒体权限；补齐数据提取排除规则、电池优化引导说明、12 处触摸无障碍、录音波形零分配绘制、纯白通知小图标、Android 13 单色图标、API 25 快捷方式资源目录及 `SetTextI18n` 格式化（9 个 Java 文件括号配平与 9 个 XML 文件解析校验全部通过，本地构建与 Lint 通过，待真机验收）。

- 此前 Android 本地录音修复版 lintDebug 为 0 错误、63 警告。已安装到测试手机，待复测权限撤销和实际录音，未替换线上正式包。

- 已修复 **Android 端更换外观/语言设置后卡死**（[SettingsActivity.java](Android/app/src/main/java/school/classboard/teacher/SettingsActivity.java)、[AppearanceActivity.java](Android/app/src/main/java/school/classboard/teacher/AppearanceActivity.java)、[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java)）：取消脆弱的 `readyCount` 计数跳过，改为与当前偏好值比对后才保存并延迟到下一帧 `recreate()`，并跨重建保留 `RESULT_OK` 通知主页面同步刷新（正式包已发布，手机已覆盖安装同源码调试包，待真机交互复测）。

- v3.6.17 已通过 WSL 回归和全端 Actions 构建，学校服务端及五个下载项均已更新。教室设备升级及真机联调待验收。

- 已完成 **免打扰模式支持即时开启**（Linux 服务端 [storage.c](Linux/native/storage.c) + iOS / Android / Windows 教师端 / 网页 `phone.html` + [docs/protocol.md](docs/protocol.md)）：`quiet` 表自动迁移 `manual` 列，`POST /b/{room}/api/quiet` 支持 `now` 立即开启（保留每日时段）与 `0|0|0` 全部关闭，查询兼容 3/4 段返回，全端新增「立即开启」入口（源码与文档已就绪，待各端编译与真机验收）。

- Android 离线语音已串行维护模型，支持替换失败回滚与页面暂停取消。Debug 构建、签名和目录模拟测试通过，待真机验证麦克风和原生识别器。

- iOS 内嵌白板底栏已分组并适配紧凑横屏，完成源码审查及 Swift 源文件归属检查。未进行 Xcode 构建或设备验收。

- 已完成 **Android 应用内离线语音转文字**（[OfflineAsrManager.java](Android/app/src/main/java/school/classboard/teacher/OfflineAsrManager.java)、[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java)、[InboxActivity.java](Android/app/src/main/java/school/classboard/teacher/InboxActivity.java)、[SettingsActivity.java](Android/app/src/main/java/school/classboard/teacher/SettingsActivity.java)、[build.gradle](Android/app/build.gradle)、[proguard-rules.pro](Android/app/proguard-rules.pro)、`build-apk.yml`、`package-all.yml`）：接入 `sherpa-onnx-2.0.4.aar`（仅打包 `arm64-v8a` / `armeabi-v7a`），按需从学校服务端 `GET <origin>/downloads/asr` 下载或从本机导入 `ClassBoard-ASR-Model.zip`（支持 SenseVoice / Paraformer），下载后全程离线转文字且不再依赖 Google 语音服务；源码与 CI 配置已就绪，待 CI `assembleRelease` 编译与国内安卓真机验收。

- 账户管理与 Android 发布签名修复已在本地完成。Android Debug、Windows 教师端源码编译和 WSL 回归通过。未发布，待 iOS 编译、固定签名覆盖安装及多校真机验收。

- 已完成**服务端管理员登录防破解（选项 1、2）、iOS/Android 控制端账户管理与教室服务端同步及 Android R8 防二次打包加固**（源码与文档已就绪，待 CI/原生编译与真机验收）：
  - **Linux 服务端（[routes.c](Linux/native/routes.c)、[main.c](Linux/native/main.c)）**：`/admin/login` 接入单 IP 5 分钟 5 次独立限流 + 全局连续失败指数退避锁定（5 次起锁 60 秒翻倍至 30 分钟，锁定期直接返回 `429 wait` 不跑 PBKDF2），本地回环反代 `X-Real-IP` 信任扩展至 `127.0.0.1` / `::1` / `::ffff:127.0.0.1`。
  - **iOS/Android/Windows 控制端账户管理（[BoardApp.swift](iOS/ClassBoard/Sources/BoardApp.swift)、[BoardApi.java](Android/app/src/main/java/school/classboard/teacher/BoardApi.java)、[SettingsActivity.java](Android/app/src/main/java/school/classboard/teacher/SettingsActivity.java)、[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java)、[Teacher.cs](Windows-Teacher/source/Teacher.cs)）**：三端均在「设置」顶部集成「账户管理」（已登录账号信息、退出登录、新增学校教室账号密码、添加局域网教室、本人教室重命名/重置白板密码/删除直连同步服务端），退出设置保持原选中班级；Windows 教师端同步修复顶部栏右上角拥挤截断问题（改用 `DockStyle.Fill` 并将退出按钮移入设置）；iOS/Android 左上角菜单精简为管理中班级列表、「教师管理台」与「设置」，登录默认选中首班并记忆退出前选班，未登录直达登录界面。
  - **Android R8 加固与局部子页动效（[build.gradle](Android/app/build.gradle)、[proguard-rules.pro](Android/app/proguard-rules.pro)、[IntegrityGuard.java](Android/app/src/main/java/school/classboard/teacher/IntegrityGuard.java)、[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java)、`build-apk.yml`、`package-all.yml`）**：开启发布版 R8 深度混淆与签名/包名/防调试校验（沿用固定签名支持覆盖升级）；将「媒体」（图片/语音/文件）与「课堂」（播放设置/任务队列/课堂工具）的三项切换改为独立子容器局部滑入动效，保持顶栏、状态条与三项切换栏不动。
- 已完成**教师自助注册、教师工作台名下教室管理与控制端仅保留教师管理台入口**（已完成本机与 CI 四端编译并上传学校服务器，待真机联调）：Linux 服务端（[board.h](Linux/native/board.h)、[storage.c](Linux/native/storage.c)、[routes.c](Linux/native/routes.c)）新增 `rooms.owner` 自动迁移、`POST /account/register` 以及 `owned-rooms` / `create-room` / `rename-room` / `board-password` / `delete-room` 五个教师名下教室管理接口（严格按 `owner` 隔离权限并受 PBKDF2 限流保护）；Web 教师工作台（[Linux/teacher.html](Linux/teacher.html)）新增教师登录/注册切换与登录后「注册与管理我的教室」面板；iOS（[BoardApp.swift](iOS/ClassBoard/Sources/BoardApp.swift)）、Android（[BoardApi.java](Android/app/src/main/java/school/classboard/teacher/BoardApi.java)、[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java)）与 Windows 教师端（[Teacher.cs](Windows-Teacher/source/Teacher.cs)）均已支持教师账号注册，并彻底移除进入服务器管理后台（`/admin`）的入口，仅保留进入教师管理台（`/teacher`）的入口；同步修复 `BoardApi.java` 异常类型与 `tests/database-backup.py` 4 列插入。本轮已将 Windows 白板轻量包（`552,276 B`）、Windows 教师端完整包（`3,341,389 B`）、Actions Linux 服务端（[50364850093](https://github.com/morpheusyeh/ClassBoard/actions/runs/50364850093)，`3,928,321 B`）与 Actions iOS IPA（[50364860792](https://github.com/morpheusyeh/ClassBoard/actions/runs/50364860792)，`10,120,037 B`，通过 `tests/ios-ipa.py`）上传学校服务器下载中心核对 `MATCH`，Android 调试包已 `adb` 安装至测试机（线上固定签名 Android 槽位暂保留）。
- 已完成**iOS/Android 全屏看白板去重、全端倒计时默认收起与 Android 界面动效及按键物理反馈**（源码已就绪，待各端编译与真机验收）：iOS（[BoardPreview.swift](iOS/ClassBoard/Sources/BoardPreview.swift)）与 Android（[CallActivity.java](Android/app/src/main/java/school/classboard/teacher/CallActivity.java)）全屏横屏操控条直接平铺不重复辅助键并移除冗余折叠键盘/「更多键」入口；iOS（[BoardApp.swift](iOS/ClassBoard/Sources/BoardApp.swift)）、Android（[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java)）、Windows 教师端（[Workspace.cs](Windows-Teacher/source/Workspace.cs)）与网页端（[Linux/phone.html](Linux/phone.html)、[Windows-Receiver/source/phone.html](Windows-Receiver/source/phone.html)）倒计时均默认收起并支持点击标题行展开；Android（[BoardAppearance.java](Android/app/src/main/java/school/classboard/teacher/BoardAppearance.java)、[AppearanceActivity.java](Android/app/src/main/java/school/classboard/teacher/AppearanceActivity.java)、[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java)、[CallActivity.java](Android/app/src/main/java/school/classboard/teacher/CallActivity.java) 及 `res/anim/cb_slide_*.xml`）补齐应用内页面转场、Tab/子页定向切换、局部展开收起与按钮物理压缩/弹性回弹反馈（遵循系统减少动态效果设置）。
- 已完成**全端倒计时自定义时长（最高 24 小时，三列滚轮拨动）**：白板端 [countdown.h](Windows-Receiver/source/countdown.h) 将 `K<0|1><秒数>` 扩展至 1–86400 秒并支持满 1 小时 `HH:MM:SS` 显示，iOS（`.wheel`）、Android（`NumberPicker`）、Windows 教师端（三列鼠标滚轮拨盘）、学校网页与白板局域网页（`scroll-snap` 三列滚轮）均保留 1/3/5/10/15 分钟、1 小时、24 小时快捷选项并支持时/分/秒滚轮拨动与持久化（超过 1 小时需同步升级白板端）。本地已通过 Windows 白板 MinGW-w64 编译（`Windows-Receiver/source/build.py`）、Windows 教师端 Roslyn 编译及自更新启动器打包、Android `gradle --no-daemon :app:assembleDebug` 编译与 `adb` 真机安装、网页 JS 语法校验、三项 `.cjs` 回归测试与 `tests/ios-source-membership.py`；已将 Windows 白板轻量包（`552,089 B`）与 Windows 教师端完整包（`3,339,906 B`）上传至学校服务器下载中心核对 SHA-256 `MATCH`（线上固定签名 Android APK 暂保留未覆盖）；iOS 已通过 [Actions 构建 50052026489](https://github.com/morpheusyeh/ClassBoard/actions/runs/50052026489) 编出并通过 `tests/ios-ipa.py` 验包（`10,117,429 B`，`sha256=fe32669e4ae5...`），已替换 [v3.6.16 Release](https://github.com/morpheusyeh/ClassBoard/releases/tag/v3.6.16) 的 `ClassBoardTeacher-ios.ipa` 与 `SHA256SUMS.txt`，并已上传学校服务器下载中心 `ios` 槽位核对 SHA-256 `MATCH`；待 CI 编译 Android 正式签名包 / Linux 服务端及真机联调验证。

- GitHub v3.6.16 已换用构建 50005997130 的白板完整版和轻量版，验包通过；新版白板轻量包（`549,305 B`，`sha256=71b6612f6835...`）已重新上传学校服务器下载中心并核对 `MATCH`，待 Windows 真机验证。

- Windows 白板 `814ddd3` 将倒计时字号上限从可用高度的 2/3 调到 2/5。`KC` 隐藏展示后直接返回，避免 `pop()` 再次显示全屏窗口。

- **v3.6.16 五端产物已上传学校服务器并完成热更新**：已将 `server`（`3,919,121 B`）、`receiver` 轻量包（`549,304 B`，含 `14a267d` 倒计时取消后会重新显示遮罩的问题，构建 [49995864484](https://github.com/morpheusyeh/ClassBoard/actions/runs/49995864484)）、`teacher`（`3,338,364 B`）、`ios`（`10,103,643 B`）与 `android`（`839,316 B`，`versionCode 31`，构建 [49983624642](https://github.com/morpheusyeh/ClassBoard/actions/runs/49983624642)）上传至学校服务器下载中心并核对 SHA-256 全部 `MATCH`；服务端 `/version` 已自动切换至 `3.6.16`（7/7 槽位就绪），待各端真机复测。
- 已修复 **iOS 原生端多窗口远程滚动只操作固定窗口的问题**（[BoardPreview.swift](iOS/ClassBoard/Sources/BoardPreview.swift)、[BoardApp.swift](iOS/ClassBoard/Sources/BoardApp.swift)）：`BoardInputChannel` 记录最近一次控屏点击/拖拽落点与可见视口区域，内嵌及全屏「向上滚动 / 向下滚动」优先作用于最近点击/拖拽的目标窗口，平移缩放离开旧落点或未点击时回退到当前可见视口中心。已更新 [tests/ios-control.py](tests/ios-control.py) 回归用例并通过 `tests/ios-source-membership.py` 与 [Actions iOS 构建 49965035558](https://github.com/morpheusyeh/ClassBoard/actions/runs/49965035558)（待 iPhone 真机复测）。
- 已完成 **Android 原生教师端恢复开发与真机问题修复（v3.6.15 / versionCode 31，对齐 iOS 全功能并加入安卓原生信息推送）**：
  - 新增 `BoardSession.java`、`BoardAppearance.java`、`InboxPushManager.java`、`InboxPushService.java`、`InboxPollJobService.java`、`InboxWakeReceiver.java`、`BootReceiver.java`、`LiveSpeechSession.java`、`QrScannerActivity.java`、`PhotoAdjustActivity.java`、`InboxActivity.java`、`SettingsActivity.java`，并重写 `BoardApi.java`、`CallActivity.java`、`MainActivity.java`，更新 `AppearanceActivity.java`、`BoardMedia.java`、`BoardAudioMonitor.java`、`PhotoDrag.java`、`AndroidManifest.xml` 与 `build.gradle`。
  - 初版（versionCode 29，构建 [49706965745](https://github.com/morpheusyeh/ClassBoard/actions/runs/49706965745)）与 7 项体验修复版（versionCode 30，构建 [49965030029](https://github.com/morpheusyeh/ClassBoard/actions/runs/49965030029)）均已通过 Actions 编译并经真机测试；本轮针对「切后台收不到消息推送」完成后台保活与唤醒加固（前台 `onResume` 预启动实时服务、退后台不再调用 `startForegroundService`、新增 `InboxWakeReceiver` 60 秒 Doze 兜底唤醒与 `JobScheduler` 双保底、轮询短持 `PARTIAL_WAKE_LOCK`、同教室连续消息清旧重弹、设置页新增电池优化忽略入口与服务错误诊断），版本号升至 `versionCode 31`，待提交推送并触发 `.github/workflows/build-apk.yml` 编译及真机复测。
- 已完成**网页「关于」修复与三端在线状态展示、跨端文件保存结果回执、iOS 相册闪退修复、看视频布局上移与看白板操控键优化**：
  - 网页 [teacher.html](Linux/teacher.html) 修正 `refreshAboutDialog` 从 `rooms` 数组取教室 ID；网页、Windows 教师端（[Teacher.cs](Windows-Teacher/source/Teacher.cs)）与 iOS（[BoardApp.swift](iOS/ClassBoard/Sources/BoardApp.swift)）在「关于」页同时显示服务端与白板端在线/离线状态。
  - Windows 白板（[cloud_files.h](Windows-Receiver/source/cloud_files.h)、[local_files.h](Windows-Receiver/source/local_files.h)、[server.h](Windows-Receiver/source/server.h)）与 Linux 服务端（[files.c](Linux/native/files.c)）新增 `fileinfo` 与 `fileack` 详情回执；iOS（[MediaPanel.swift](iOS/ClassBoard/Sources/MediaPanel.swift)）、Windows 教师端（[FileDelivery.cs](Windows-Teacher/source/FileDelivery.cs)）与网页自动轮询并展示保存的文件名或失败原因。
  - iOS 修复文件发送页相册首次弹出闪退（[MediaPanel.swift](iOS/ClassBoard/Sources/MediaPanel.swift) 改为行内 `PhotosPicker`）、看视频页上移画面并将选项移至画面下方（[LiveCall.swift](iOS/ClassBoard/Sources/LiveCall.swift)）、看白板「拖拽」改为「向下滚动」且横屏操控展开更多快捷按钮（[BoardPreview.swift](iOS/ClassBoard/Sources/BoardPreview.swift)）。
  - 本地已通过 `make -C Linux/native`、`python3 Windows-Receiver/source/build.py`、`python3 tests/ios-source-membership.py`、`bash tests/regression.sh` 与 `teacher.html` JS 语法检查；尚未触发 Actions 构建、上传或真机验收。
- 已完成**控制端「关于」多端版本展示、Windows 教师端独立「设置」页面及服务器下载中心「上架时间」**：
  - 白板端（[cloud.h](Windows-Receiver/source/cloud.h)、[server.h](Windows-Receiver/source/server.h)）与服务端（[board.h](Linux/native/board.h)、[main.c](Linux/native/main.c)、[relay.c](Linux/native/relay.c)）新增 `X-Board-Version` 轮询上报及 `POST /b/<id>/api/boardversion`（局域网同步支持 `GET /version` 与鉴权 `POST /api/boardversion`）；服务端 `/downloads/list` 新增 `updated` 上架时间戳（[release.h](Linux/native/release.h)、[downloads.html](Linux/downloads.html)）。
  - Windows 教师端（[Teacher.cs](Windows-Teacher/source/Teacher.cs)、[Workspace.cs](Windows-Teacher/source/Workspace.cs)、[Appearance.cs](Windows-Teacher/source/Appearance.cs)）新增独立「设置」页（皮肤/夜间模式、4 档界面字号、菜单字号与「关于课堂白板」）；iOS（[BoardApp.swift](iOS/ClassBoard/Sources/BoardApp.swift)）与网页教师端（[teacher.html](Linux/teacher.html)）同步在「关于」展示服务端与白板端版本。
  - 已通过 Actions 构建（白板 [49354666033](https://github.com/morpheusyeh/ClassBoard/actions/runs/49354666033)、教师端 [49356906060](https://github.com/morpheusyeh/ClassBoard/actions/runs/49356906060)、服务端 [49447193149](https://github.com/morpheusyeh/ClassBoard/actions/runs/49447193149)、iOS [49447197042](https://github.com/morpheusyeh/ClassBoard/actions/runs/49447197042)）并将全部四端受维护产物上传至学校服务器下载中心核对 `MATCH`，待各端实机验收。
- 已实现 Windows 白板端可选 **LocalSystem 模式**（[system_service.h](Windows-Receiver/source/system_service.h)、[EnableSystemMode.cmd](Windows-Receiver/EnableSystemMode.cmd)、[DisableSystemMode.cmd](Windows-Receiver/DisableSystemMode.cmd)）：通过 `ClassBoardInputService`（`LocalSystem`）在活动控制台会话拉起 `SYSTEM` 助手进程，经命名管道仅接受同目录 `ClassBoard.exe` 转发的远程输入与安全桌面采集，支持 Windows 锁屏（Winlogon）、UAC 及管理员窗口操控，同时完整保留主程序原有用户凭据与自动更新。已通过 [Actions 白板构建 49343850624](https://github.com/morpheusyeh/ClassBoard/actions/runs/49343850624) 与 [附件替换 49344344708](https://github.com/morpheusyeh/ClassBoard/actions/runs/49344344708) 替换 `v3.6.15` 白板完整/轻量包与 `SHA256SUMS.txt`，并将新版轻量包（`548,237 B`）上传至学校服务器下载中心核对 `MATCH`，待实机验证。
- 已修复 Windows 白板端远程鼠标点击无响应问题（[remote_input.h](Windows-Receiver/source/remote_input.h)）：通过 `SetCursorPos` 唤醒触摸屏隐藏光标并改用分步延时 `SendInput`（点击/双击/拖拽/滚轮均补齐 `MOUSEEVENTF_MOVE|MOUSEEVENTF_ABSOLUTE` 与落点核对）。已通过 [Actions 白板构建 49322286865](https://github.com/morpheusyeh/ClassBoard/actions/runs/49322286865) 与 [附件替换 49323431003](https://github.com/morpheusyeh/ClassBoard/actions/runs/49323431003) 替换 `v3.6.15` 白板完整/轻量包与 `SHA256SUMS.txt`，并将新版轻量包（`543,483 B`）上传至学校服务器下载中心核对 `MATCH`，待实机验证；若目标为管理员权限窗口（如希沃管家等高权限浮窗），受 Windows UIPI 限制仍需以管理员权限运行白板端或检查安全软件拦截。

[GitHub Actions](https://github.com/morpheusyeh/ClassBoard/actions/runs/49292141619) 回归、四端构建和验包全部通过。[v3.6.15](https://github.com/morpheusyeh/ClassBoard/releases/tag/v3.6.15) 已发布，源码 `2f09e2f`，iOS 构建号 29。已核对五个包的 GitHub SHA-256 摘要与发行清单一致，四项受维护产物（Linux 服务端、Windows 白板轻量包、Windows 教师端、iOS IPA）已上传学校服务器下载中心且 SHA-256 全部匹配（7/7 槽位就绪，四槽位 `ver=3.6.15`；上传后即时查询 `/version` 为 `3.6.14`，待服务端自动更新切换）。

## 摄像头及 iOS 交互（v3.6.15）

已完成摄像头速率调整、视频通道选择、滑动导航和文件确认。模拟驱动覆盖降档、重连和并发启动。本机 WebRTC 回环解码 30 帧，未测真实教室端到端帧率。待 Windows 摄像头和 iPhone 联调。

## iOS 操控与双指手势（v3.6.15）

实现操控时双指平移缩放、单指映射及独立回执。已用 Linux Swift 工具链模拟触点和无回调请求，并用临时中转测试二进制点击和拒绝回执。尚未复现用户设备上有蓝圈但白板无响应的现场条件，Xcode 构建已通过，待 iPhone、Windows 真机验证。

## 2026-12-14 跨端操控与白板更新（v3.6.14 附件）

已实现局域网连接复用、托盘直接隐藏及跨端操控恢复。Windows 教师端交叉编译、Chromium 断线重试、Linux 回归与 Swift 语法检查通过。[全端编译](https://github.com/morpheusyeh/ClassBoard/actions/runs/49250889627)和[附件替换](https://github.com/morpheusyeh/ClassBoard/actions/runs/49251597393)通过。五个程序包的 SHA-256 与清单一致。版本仍为 v3.6.14，iOS 构建号 28。Git 标签保留首次发布的源码；替换后的四项受维护产物（Linux 服务端、Windows 白板轻量包、Windows 教师端、iOS IPA）已上传学校服务器下载中心并核对 SHA-256 全部匹配，学校服务端运行版本为 `3.6.14`（7/7 槽位就绪）。Windows x64 交叉编译、本机 TCP 测试和模拟托盘操作通过。待 Windows 实机验证图标恢复、重启状态和多设备无线传输。

## 2026-12-14 五阶段优化（v3.6.14）

1. 会话隔离、归档重试和部分清理后的恢复已通过模拟回归。实体断电恢复及旧提示清理仍待现场核对。
2. 首屏分页、教师端分批补收、Bark 并发、百班十万条消息备份恢复和五分钟并发轮询已在本地验证。512 MiB 中转校验通过，2048 MiB 已验证接收逻辑，跨机传输待测。
3. 已加入局部帧、质量分档和连续耗时统计。WebRTC H.264 软件回退通过回环测试，显卡编码仍待实测。
4. 磁盘预检、早退回滚、手动升级、服务器监测和数据库备份恢复已实现。待 Windows 实机验证升级与回滚。
5. iOS 共八份 Swift 源文件，工程成员检查通过。Windows 两端交叉编译通过。待 Xcode 构建和 iPhone、Windows 实机联调。发布进度见 GitHub Actions。
6. 已核对 [v3.6.14 正式附件](https://github.com/morpheusyeh/ClassBoard/releases/tag/v3.6.14)（5 包 SHA-256 全部匹配，iOS IPA `3.6.14 (28)` 通过 `tests/ios-ipa.py` 校验）；四项受维护产物（Linux 服务端、Windows 白板轻量包、Windows 教师端、iOS IPA）已上传学校服务器下载中心且 SHA-256 全部匹配，学校服务端已自动热更新至 `3.6.14`（7/7 槽位就绪），待各端实机验收。

- 已完成白板端推送自动更新与状态保留重启：Linux 服务端（[release.h](Linux/native/release.h)、[relay.c](Linux/native/relay.c)）在 `/b/{room}/board/poll` 响应头推送 `X-Board-Release` 哈希；Windows 白板端（[cloud.h](Windows-Receiver/source/cloud.h)、[receiver_update.h](Windows-Receiver/source/receiver_update.h)、[board.c](Windows-Receiver/source/board.c)）收到新哈希后在空闲时自动静默下载安装并重启，保留全部本地设置与更新前主窗口显示/托盘状态。已完成 Linux 编译与 Windows 白板 x64 交叉编译（均 0 警告），待实机联调验收。
- 已完成跨端网络传输效率与非必要资源占用优化：Linux 服务端（[main.c](Linux/native/main.c)）合并小响应单次 TLS 写出并按负载延长 Keep-Alive 至 30s；Windows 白板端（[lessonpreview.h](Windows-Receiver/source/lessonpreview.h)、[cloud.h](Windows-Receiver/source/cloud.h)）静止帧跳过 GDI+ JPEG 编码、复用 2 MiB 回执缓冲、断线指数退避；Windows 教师端（[Desktop.cs](Windows-Teacher/source/Desktop.cs)）、网页（[teacher.html](Linux/teacher.html)）与 iOS（[BoardApp.swift](iOS/ClassBoard/Sources/BoardApp.swift)）看白板画面静止帧自适应降频且 Windows 最小化自动停帧。已完成 Linux 编译、Windows 白板交叉编译、Windows 教师端 net48 编译（均 0 警告）及 `tests/inbox-poll.cjs`、`tests/web-preview.cjs` 回归，待 macOS Xcode 构建与真机验收。
- 控制端已支持自动同步网页后台新添加并授权的班级（iOS [BoardApp.swift](iOS/ClassBoard/Sources/BoardApp.swift)、Windows 教师端 [Teacher.cs](Windows-Teacher/source/Teacher.cs) / [Connections.cs](Windows-Teacher/source/Connections.cs)、网页 [teacher.html](Linux/teacher.html)）：复用 `/account/inbox-heads` 轮询并在检测到新教室时增量拉取 `/account/rooms`，不打断当前预览/监听、不恢复本机手动隐藏的班级。已通过 Windows 教师端 net48 编译（0 警告）与 `tests/inbox-poll.cjs` 新增教室回归，待 macOS Xcode 构建与三端真机验收。
- 已完成 Windows 白板端七项修复与调整：点击任务栏/状态栏图标不关闭到托盘、点击托盘图标弹出密码框直接获焦可输入（[board.c](Windows-Receiver/source/board.c)、[traylock.h](Windows-Receiver/source/traylock.h)）、输入初始教师管理密码或白板账号登录后稳定弹出并置前主程序窗口（[tray.h](Windows-Receiver/source/tray.h)、[board_login.h](Windows-Receiver/source/board_login.h)）、系统 Microsoft 音色仅保留 `Huihui Desktop`（[speech.h](Windows-Receiver/source/speech.h)）、播报音色下拉框补齐 `WS_VSCROLL` 恢复滚轮滑动、登录窗口接入 `IsDialogMessageW` 支持 `Tab`/`Enter`/`Esc`、以及改进 `StartCall.cmd` 自动探测 Python 3.9–3.13/国内镜像/可选 `aiortc`/写日志。已完成 Windows 白板 x64 交叉编译（0 警告），待实机验收。
- 控制端「白板消息」页面已支持按最新收到白板来信时间将对应班级置顶（iOS、Windows 教师端、网页教师端），无来信班级保持原序。已完成 Windows 教师端 net48 编译、`tests/inbox-poll.cjs` 及网页双班级排序模拟验证，待 macOS Xcode 构建与真机验收。
- 已修复视频通话麦克风不可用问题：iOS 延迟/暂停 `AVAudioEngine` 后再挂载 `inputNode` tap 并兼容 8 kHz 蓝牙 HFP；Windows 教师端外层 `callMic` 同步至内嵌 WebView2 WebRTC；网页 `Linux/call.html` 修复 WebRTC 回退 HTTPS 时复用麦克风流未挂载 `AudioWorkletNode` 的缺陷。已完成 Windows 教师端 net48 编译与网页脚本校验，待 macOS Xcode 构建及真机验收。
- 已按 `c39396d` 核对受维护模块的关键路径并补充注释。可从[源码索引](docs/development.md#按功能查找源码注释)按功能定位实现和回归测试。版本仍为 `3.6.13`。
- [Actions 构建 49131200741](https://github.com/morpheusyeh/ClassBoard/actions/runs/49131200741)（提交 `7102710`，`publish_release=false`）四端编译全部通过，iOS IPA `3.6.13 (27)` 通过 `tests/ios-ipa.py` 及 `Info.plist`（后台刷新与系统分享字段）校验。Linux 服务端、Windows 白板轻量包、Windows 教师端与 iOS IPA 已上传学校服务器下载中心并完成 SHA-256 核对，学校服务端已自动热更新至 `3.6.13`（7/7 槽位就绪）。以下三项新功能仍待 iPhone、Windows 教师端与实体白板真机验收：
  - **iOS 系统「分享 / 打开方式」**：`CFBundleDocumentTypes` + `.onOpenURL`（兼容 SideStore 免费签名），照片/音频导入对应媒体页，其他文件暂存「媒体 → 文件」确认后发送。
  - **全端本地与白板图片旋转**：控制端拍照/选图后发送前可左旋/右旋 90°，白板展示时可远程发送 `scene` `L`/`R` 旋转（覆盖 Linux、Windows 白板、Windows 教师端、iOS、网页 `phone.html`）。
  - **iOS 后台刷新与本地通知**：`BGAppRefreshTask` + `UNUserNotificationCenter`（默认关闭、与 Bark 并存，钥匙串迁移至 `AfterFirstUnlockThisDeviceOnly`）。
- 已核对 [v3.6.13 正式附件](https://github.com/morpheusyeh/ClassBoard/releases/tag/v3.6.13)。[构建 49047400517](https://github.com/morpheusyeh/ClassBoard/actions/runs/49047400517) 对应提交 `661e42e`。五包 SHA-256 均匹配，白板两包主程序相同，IPA 3.6.13（27）名称、标识与 arm64 架构通过检查。尚未实机验收。

播放记录分批展示已实现，两个网页面板的边界测试和白板交叉编译通过。[四端构建](https://github.com/morpheusyeh/ClassBoard/actions/runs/49006036703)和五包校验通过，待实机验收。

## v3.6.13 · 记录保留与手动清理

- 已实现各端消息翻页、未读保留、回执变化检测、白板播放归档和清空。旧版自动删除的记录无法恢复。
- 本地 Linux 构建、Windows 白板 x64 交叉编译、双班级 HTTPS 和网页逻辑测试通过。已验证 438 条对话、211 条未读、14 个附件、207 条播放记录及旧库升级。详见[验证方法](docs/verification.md)。
- Xcode 和 Windows 教师端已构建通过，待实体设备验证。学校服务器升级另行安排。

## v3.6.12 范围

| 工作 | 已验证 | 仍需确认 |
| --- | --- | --- |
| 教师端多班级收件 | 本地 HTTPS 双账号双班级验证了权限、删除和清空。网页轮询覆盖空闲、增量、失败及旧版回退 | iPhone 与 Windows 前台长时间使用、学校网络后台 Bark 通知 |
| 图片讲解 | Linux 中转可同时排队语音与调图，模拟设备延迟确认通过 | 真实白板扬声器、手机麦克风中断与 Wi-Fi 切换 |
| 白板文件接收 | 原偏移重读、最大次数、权限失效和会话切换通过模拟测试 | Windows 实机断网恢复、磁盘空间不足 |
| 构建与发布 | [Actions 全部通过](https://github.com/morpheusyeh/ClassBoard/actions/runs/48995051218)，[v3.6.12 已发布](https://github.com/morpheusyeh/ClassBoard/releases/tag/v3.6.12)。下载五包后校验通过，iOS 构建号 26 | 学校服务器与实际设备升级另行安排 |

## 当前源码与验证

- iOS 图片页和语音页共用实时讲话，已完成本地语音 600 秒限制。待真机验证同网和异地连续拖图时的音频、麦克风中断与大字号布局。

- iOS 已调整反馈区、回应开关、消息菜单和回复栏，外观预览可展开。Swift 语法检查通过，待真机验证。Windows 教师端已增加独立菜单字号、逐行缓冲绘制及悬停区域刷新。
- 教师账号和教室白板分别记录清空位置。已在临时 HTTPS 服务和 Chromium 双班级会话验证取消、确认、权限隔离及新消息保留。
- Linux 和 Windows 两端本地编译通过，Swift 通过语法解析。512 MiB 中转上传与下载逐块一致，超过 1 字节被拒绝。模拟白板写入验证 2048 MiB 最后一块和结束偏移。
- 待验收项包括实体 iPhone 和 Windows 操作、高 DPI 菜单滚动及真实局域网 2 GiB 文件落盘。发布附件不代表学校已部署。

## 历史验证与旧版本待办

以下记录对应当时的版本和环境，保留作历史参考。当前部署、构建和验收以文首说明和 docs 目录为准。

<details>
<summary>展开历史记录</summary>

## 之前的工作

上一轮完成学校会话退出、剪贴板操作和消息网址识别。本地 HTTPS 测试确认退出后旧令牌被拒绝，另一会话仍有效。Chromium 已验证多网址、中文标点和 HTML 纯文本显示。iPhone 和 Windows 真机仍需验证触控、键盘焦点及默认浏览器切换。

Windows 白板的时序对话和已读回执已接入，iOS、Windows 和网页教师端会刷新班级对话的回执。本地 HTTPS 联调验证了班级隔离、重复回执、服务重启与网页自动刷新。实体白板仍需验收字号、滚动可读性及前后台切换。

iOS 全屏白板预览的工具栏及展开的快捷键已统一跟随横屏画面。Swift 语法检查通过，方向锁定下的展开和触控仍待 iPhone 验收。

iOS 和 Windows 教师端已将班级对话的回复移入底部输入栏。Windows 教师端交叉编译和 iOS Swift 语法检查通过。真机仍需核对键盘、听写、切换班级与两种送达方式。

Windows 白板的通话状态及账号重连已改为静默后台处理，Windows x64 交叉编译通过。实体白板上的前台焦点和通话联动待验收。

AppCraft Pro 界面调整已覆盖 Windows 教师工作台、白板主页与常用弹窗底座、iOS 主页与共用控件。通话状态机、原生字体资源和 Windows 两端构建均在本地核对，iOS 已过语法和字体资源检查。Windows、iPhone 真机视觉及通话联调待完成。

白板账号已接入 Linux 后台与 Windows 接收端。临时 HTTPS 环境已验证旧 INI 迁移、账号隔离和密码重置撤销。Windows 真机的登录后重启、DPAPI 与通话待联调。

iOS 相册文件入口、原生教师端局域网文件投递和白板内嵌网页直传已接入，单文件上限 2048 MiB。Windows 两端交叉编译及 Chromium 分块、原始字节和状态配色验证通过。iOS 相册导出、实体白板下载目录和学校网络待真机联调。

服务端更新页可自动提取 Actions 外层 ZIP 中的部署包。临时 HTTPS 后台及 Chromium 已验证实际 Actions 产物、直接上传、损坏处理和旧浏览器解包提示。处理范围见 [部署与发布](docs/deployment.md#服务端更新包上传失败)。

即时图片和语音的续传协议及控制端接入已完成。白板上传状态机、Linux 中转、Chromium 丢中间和最终回执、Windows 双端交叉编译及 Swift 语法检查通过。iOS 与实体白板的 Wi-Fi／蜂窝切换待实测。


学校账号局域网选路已接入 iOS 和 Windows 教师端。iOS、Windows 和网页教师端的异地拖图均支持到学校服务端的 WebSocket。Linux 协议联调、Chromium 同源 WebSocket 握手、Windows 两端交叉编译及 Swift 语法检查通过。iOS 真机、实体白板和学校反向代理待联调。

本页记录源码、构建、发布和学校部署状态。[v3.6.11](https://github.com/morpheusyeh/ClassBoard/releases/tag/v3.6.11) 提供四个完整版和 SHA-256 清单。Windows 白板端已更新至含每日自动更新和托盘入口的构建，其余附件沿用上一轮。新版 iOS 3.6.11（25）已编译、验包，以 Actions 产物提供。[白板端附件替换记录](https://github.com/morpheusyeh/ClassBoard/actions/runs/48763613073) · [iOS 构建](https://github.com/morpheusyeh/ClassBoard/actions/runs/48762891004)

Android 原生端暂停维护，iOS Scriptable 停止维护，历史文件保留在 v3.6.10。

| 范围 | 已完成 | 待完成或待验证 |
| --- | --- | --- |
| 班级历史对话（未发布） | 三端消息中心以班级为入口，按时间合并白板消息、定时反馈和教师回复。Chromium 双班 HTTPS 测试覆盖左右位置、班内排序、原图、回复目标、草稿保护和窄屏。Windows 交叉编译及 ZIP 校验通过，iOS 通过 Swift 语法检查。 | 待原生端实机验证。 |
| iOS 界面语言（未发布） | 设置新增跟随系统、简体中文和 English，并保存选择。主要页面、操作提示、帮助和英文系统权限说明已接入本地化资源。iOS 3.6.11（25）通过 [Xcode 构建](https://github.com/morpheusyeh/ClassBoard/actions/runs/48830752086) 和 IPA 验包，核对英文资源、中文显示名、Bundle ID、arm64 和 WebRTC。 | 待 iPhone 实机切换语言及覆盖安装。 |
| iOS 设置与图片调整（未发布） | 设置集中在班级菜单，支持分别调整界面色系与正文颜色。首页大字号布局、整行按压和白板图片调整已实现。Swift 语法及浅色、夜间配色对比度检查通过，HTTPS 验证连续拖图、缩放与版本冲突。 | 已随语言版通过 Xcode 构建。待 iPhone 验证首页窄屏、最大辅助字号、触感和拖图手感。 |
| 最近播放记录（未发布） | 白板持久化最近 20 条展示与播放记录，三端展示详情，兼容旧摘要。Linux 和 Windows 两端本地构建通过。接收端测试覆盖旧库迁移、插播与原播放独立结算、写盘失败和重启后状态。HTTPS 测过超过 100 KB 的列表，Chromium 验证学校与局域网页及旧版回退。iOS 通过 Swift 语法检查。 | 待 iPhone 和 Windows 真机验证。通过学校访问完整记录需升级 Linux 服务端与白板接收端。 |
| 教师回复记录（未发布） | 三端消息中心可查看授权教室的回复记录。普通回复沿用已有数据，新全屏回复在白板确认后写入服务端。 Linux 本地构建与 HTTPS 回归通过，覆盖旧库迁移、跨班隔离、重复提交、白板确认、离线失败和重启回读。Chromium 双班顺序及发送后刷新通过。Windows 教师端交叉编译和 ZIP 校验通过，iOS 通过 Swift 语法检查。 | 待原生端实机验证，待发布新版学校服务端和教师端。 |
| 收件图片缩放（未发布） | iOS、Windows 和网页接入原图预览缩放与平移。Chromium 模拟双教室验证消息归属和顺序、滚轮、按钮、拖动及触屏捏合，下载与输入原图的字节一致。Windows 通过交叉编译和 ZIP 校验，iOS 通过 Swift 语法检查。 | 待 iPhone 和 Windows 实机验证原生手势、滚轮与保存。 |
| 教师端续用设置（未发布） | iOS、Windows、学校网页和局域网网页实现本机偏好保存。Chromium 模拟两账号复测了重新登录、教室权限撤销和学校及局域网页恢复，未触发发送或通话。Windows 教师端与嵌入局域网页的白板端交叉编译通过，iOS 通过 Swift 语法检查。 | 待 Windows 和 iPhone 实机退出后重开，核对教室、栏目和设置复原。 |
| 文件投递、收件和媒体交互（未发布） | 三端教师端添加文件投递。iOS 加入收件预览、相册、删除、底部发送栏，Windows 视频默认铺满内框。Linux 与 Windows 两端本地编译及完整 ZIP 校验通过，Linux 包内二进制通过文件投递与收件删除的 HTTPS 回归。网页内框逻辑通过。iOS IPA 已通过 Xcode 构建及包内名称、相册权限校验。 | 待真机验证权限、上传、视频布局和大字号。 |
| 白板自动更新与发行范围（v3.6.11 白板端） | 白板每日检查学校后台更新，空闲时安装，并提供托盘入口。后续 GitHub Release 仅含完整程序包和 SHA-256 清单。附件替换与失败回退模拟测试通过。 | 待 Windows 实机验证静默重启和课堂期间延后。 |
| Windows 白板离线预览（v3.6.11 最新附件） | 大窗打开前异步检查在线状态。离线时显示提示，内嵌预览可取消并在恢复连接后继续。 | 待 Windows 实机验证。 |
| 白板窗口状态与可选全屏回复（v3.6.11 最新附件） | iOS、Windows 和网页教师端打开回复后刷新窗口状态，默认回复进入窗口，可显式选择原有全屏文字。Linux、Windows 两端已本地编译，双教室 HTTPS、网页逻辑测试和 iOS Xcode 构建通过。 | 待实体白板联调。 |
| 上传包版本自动识别（v3.6.11 最新附件） | 所有上传入口只需选择文件。服务端识别 iOS IPA、Android APK、Scriptable 和 ZIP 版本元数据。七个发布槽位通过本地 HTTPS 测试，包含正式 IPA 与历史 APK。 | 待学校服务器部署。 |
| 白板消息回复与教师听写（v3.6.11 附件更新） | iOS、Windows、网页教师端可在弹窗和消息历史回复原教室，白板发件窗口轮询回复。iOS 听写成功后直接填入输入框。服务端和 Windows 两端本地编译通过。HTTPS 测试覆盖教室隔离、重试去重、禁止发件时回复、重启回读和最近 12 条。网页脚本检查及 iOS Xcode 构建通过。 | 待 iPhone 真机验证，待 Windows 和浏览器实测麦克风、识别权限及弹窗交互。 |
| 白板待发图片编辑（v3.6.11 附件更新） | 原生编辑窗口支持裁剪、画笔、文字、重置与取消。原图直接发送不重新编码，编辑结果保留裁剪区域像素。Windows x64 交叉编译及裁剪坐标测试通过。 | 待 Windows 实机检查图片方向、拖动、中文输入和上传上限。 |
| iOS 文字快捷操作（v3.6.11 附件更新） | 发送栏加入退出展示，编辑器可一键清空草稿。Swift 语法检查通过。 | 待 iPhone 检查键盘打开、横屏和大字号布局。 |
| 白板发件开关（v3.6.11 附件更新） | 教师端按教室切换发件权限。接收端同步后锁定发件窗口。已通过 Linux 和 Windows 编译及 HTTPS 测试，覆盖权限、文本和原图拒绝、重新开放、定时反馈与轮询响应头。 | 待学校环境和 Windows 实机测试禁止提示及恢复输入。 |
| 录音列表、试听状态与通话全屏（v3.6.11） | iOS 和 Windows 教师端保留本次会话最近八条录音，可再次选择、试听和保存。该发行版的视频通话默认铺满工作区，开发版已调整为只在视频内框展开。Windows 已通过本地编译，iOS 已通过语法检查。 | 待实机验证录音、试听自动复位和 WebRTC/HTTPS 全屏返回。 |
| 白板发件原图（v3.6.11） | 发件窗口可发送一张原图和文字。本地 HTTPS 验证 PNG 和 JPEG 下载字节一致、重试去重、越权拒绝及附件过期。Windows 两端和 Linux 已编译，Android 通过 Java 类型检查，iOS 通过 Swift 语法检查。 | 待各端实机测试选图、保存和较慢网络。 |
| iOS 全屏白板横屏工具栏（v3.6.11） | 全屏预览请求系统横屏，收起后的按钮放在横屏内容右上角。Swift 语法检查通过。 | 待 iPhone 验证竖屏进入、方向锁定下的回退及退出后的方向。 |
| Windows 教师端原分辨率预览（v3.6.11） | 内嵌与独立窗口接入原分辨率协商和旧版高清回退，短暂通信故障自动重连。已通过本地交叉编译、ZIP 校验和模拟协议测试。 | 待学校环境和实体白板验证离线提示、4K 清晰度及断网恢复。 |
| Windows 白板消息菜单（v3.6.11） | 左侧菜单提供白板消息专页，自动读取各授权教室，支持手动刷新。已通过本地交叉编译和 ZIP 校验。 | 待 Windows 实机验证菜单导航和多班级收件。 |
| iOS 文字页预览与底部导航（v3.6.11） | 文字页复用原生白板预览，底部标签增强对比度，增加栏目切换过渡。 | 待真机检查键盘、栏目标记及动态效果设置。 |
| 后台上传包 3.6.10（未发布） | Linux 服务端、Windows 教师端和 Windows 白板端在本地打包。三个 ZIP 均通过测试后台分块上传、发布、下载中心版本显示和下载校验。 | 待学校环境上传与升级验收。 |
| iOS 与 Windows 整体界面（v3.6.11） | iOS 主要页面与弹窗使用共用外观。WinForms 主窗口与应用内独立窗口同步主题和字号，Win32 白板的管理、展示、发件和更新窗口使用共用配色。Windows 两端本地交叉编译通过，iOS 3.6.10（23）已通过 [Xcode 构建和 IPA 校验](https://github.com/morpheusyeh/ClassBoard/actions/runs/48675023974)。 | 待实体设备逐个场景检查，包括窄屏、大字号、夜间对比度、全屏返回和更新状态。 |
| 白板原分辨率预览（v3.6.11） | 接收端、Linux 中转、iOS 和 Android 已接入原尺寸协商及回退。已通过模拟 4K 转发测试并校验白板包、服务端包和 [iOS IPA](https://github.com/morpheusyeh/ClassBoard/actions/runs/48580948515)。 | 待 4K 白板实测清晰度、延迟和内存。 |
| ZIP 上传自动识别版本（v3.6.11） | 后台去掉 Linux 服务端、Windows 教师端和 Windows 白板端的版本输入。三种新包已生成并通过本地 HTTPS 上传和下载校验，已核对旧包及非法版本文件。 | 待学校后台部署和验收。 |
| 白板轻量更新包（v3.6.11） | 已发布约 242 KiB 的 ZIP，包含白板程序和运行脚本，复用已安装的语音模型。通过本地后台上传、版本显示与下载校验。 | 待 Windows 白板实机验证更新与离线语音。 |
| 白板图标与手机操控（v3.6.11） | Windows 全尺寸图标已验包，Linux 服务端已编译，Android Java 已通过类型检查，iOS 已通过 [Actions 构建](https://github.com/morpheusyeh/ClassBoard/actions/runs/48574118173) 并核对 IPA。 | 待 Windows 验证旧快捷方式迁移及锁屏提示，待手机验证缩放后点击、拖拽和工具栏布局。 |
| Android 快捷操作与音频（暂停维护） | 服务端网页、桌面快捷操作、系统语音输入及监听缓冲已接入。[Android Actions](https://github.com/morpheusyeh/ClassBoard/actions/runs/48556175540) 构建通过，已核对 APK 版本、校验值和四项快捷方式。 | 待安卓真机测试语音输入、浏览器跳转及听音连续性。 |
| 文字通知默认朗读（v3.6.11） | iOS、Android、Windows 和网页发送界面默认开启同时朗读。 | 待各端验证默认朗读及取消勾选。 |
| 白板听写与 iOS Siri（v3.6.11） | Windows 白板通过交叉编译及 GitHub Actions，发送窗口移至屏幕中间偏下。iOS 四条快捷指令已随 IPA 通过 Actions 编译。 | 白板真机测试麦克风和离线模型。iOS 待真机验证 Siri 短语注册、冷启动、班级匹配、取消发送及白板接收确认。 |
| iOS 服务端网页入口（v3.6.11） | 连接页和班级菜单提供教师工作台与管理后台入口，已随 IPA 编译。 | 待 iPhone 验证浏览器跳转及非默认端口。 |
| 应用图标（v3.6.11） | 已接入 iOS、Android、Windows 教师端、Windows 白板端和网页安装入口，并核对 PNG 像素及 ICO 尺寸。 | 待打包后检查各系统实际显示。 |
| iOS 视频音量与看白板监听（v3.6.11） | 只看视频时启用媒体播放会话。监听改为实际 PCM 预缓冲。已模拟协商仅视频和常规音视频、解码视频帧及回退。[iOS 构建](https://github.com/morpheusyeh/ClassBoard/actions/runs/48535298027) 已通过，已核验 IPA 元数据、本地化和 WebRTC 框架。 | 待 iPhone 实测音量归零、麦克风切换，以及弱网下声音的连续性和延迟。 |
| 教师端收件箱与外观（v3.6.11） | 四端汇总授权教室消息，提供更大弹窗、系统或手动主题和三级字号。网页双班场景通过浏览器验证，Windows 教师端已通过本地 .NET Framework 4.8 交叉编译、GitHub Actions 与验包，原生源文件通过语法检查。 | 各原生端真机外观与大字号布局验收。 |
| 下载中心（3.6.10） | 上传表单独立提交安装包版本。 | 待部署后验证卡片显示。 |
| iOS 班级通知（3.6.10） | 前台弹窗与 Bark 标题带班级名称。 | 待真机验证前后台通知。 |
| iOS 原生操作 | 发送文字页可收起键盘。新收件消息可在前台弹窗。白板预览和全屏共享操控与音源选择，可选电脑音频、麦克风或混音。 | Release IPA 已构建并核对包内版本、默认名称和中文本地化。仍需在 iPhone 验证横屏、全屏切换、音源切换和停止监听。 |
| iOS 播放音量（3.6.10） | 本地试听使用媒体播放会话，通话页和全屏页提供手机播放静音。 | 真机核对录音后试听、媒体音量键、通话静音与恢复，以及静音期间的协议切换和麦克风上行。 |
| 白板桌面入口修复（3.6.10） | 启动失败重试、桌面刷新通知和手动创建按钮已实现。 | 待 Windows 实机验证。 |
| 白板面板密码（3.6.10） | 桌面发件与管理入口分离，主程序和托盘打开面板时共用教师密码。 | 待 Windows 实机验收。 |
| 跨端收件提醒（3.6.10） | Windows 教师端与 Android 主界面轮询各班收件箱，Bark 提交事件正文。 | 待真机端到端验证。 |
| Windows 白板发件 | 桌面快捷方式、托盘和主界面均可打开独立「发给教师」窗口。离线消息复用本地发件队列。接收端已通过 Windows x64 交叉编译。 | 在 Windows 实机验证快捷方式冷启动、已有实例唤起、离线发送及重连后的收件结果。 |
| 预览传输 | 已实现二进制 JPEG、相同帧复用和旧协议回退。现有网页预览逻辑测试已通过。 | 对新旧接收端与原生 iOS 进行弱网联调，核对带宽、延迟和恢复表现。 |
| 定时反馈与提醒 | 定时任务支持反馈，白板可回传结果。学校服务已接入 Bark，iOS 可配置设备键。 | 学校服务器的相关更新包尚未确认部署。实际设备的 Bark 到达情况仍待验证。 |
| 开发文档 | 已整理架构、通信协议、开发构建、部署发布和验收入口，并建立变更记录。 | 随后续实现、验证与发布同步维护。 |

验收步骤见[测试与验收](docs/verification.md)。逐项变更见[变更记录](CHANGELOG.md)。

</details>
  - 同步完成 **Android 指定窗口滚动、远程输文字防键盘遮挡、自适应无白边桌面图标，以及全端倒计时「取消」与白板大字号显示**：Android（[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java)、[CallActivity.java](Android/app/src/main/java/school/classboard/teacher/CallActivity.java)、[AndroidManifest.xml](Android/app/src/main/AndroidManifest.xml) 及 `res/mipmap*`）、Windows 白板（[countdown.h](Windows-Receiver/source/countdown.h)、[board.c](Windows-Receiver/source/board.c)）、iOS（[BoardApp.swift](iOS/ClassBoard/Sources/BoardApp.swift)）、Windows 教师端（[Workspace.cs](Windows-Teacher/source/Workspace.cs)）及单教室网页（`phone.html`）均已更新；全端 `v3.6.16` Release（[49983112726](https://github.com/morpheusyeh/ClassBoard/actions/runs/49983112726)）与 Android `versionCode 31` APK（[49983624642](https://github.com/morpheusyeh/ClassBoard/actions/runs/49983624642)）均已通过 Actions 编译，待真机复测。
