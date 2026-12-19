# ClassBoard 交接记录

- 复测时先确认学校账号是否取得同网直连授权，再按[性能说明](docs/network-performance.md)分别测量白板画面和视频通话。Android 的预览毫秒数与 iOS 统计范围不同，跨端对比使用相同的外部计时方法。

- Android 和 iOS 同网白板主预览按取帧及解码耗时调速，静止时降低频率。Windows 白板提高原画 JPEG 质量及 WebRTC 视频分辨率、桌面帧率目标。Android 直连输入回执丢失时不跨通道重发，通话网页仅可申请当前通话的麦克风。本地 Android 3.6.17（33）Debug APK、AAB、Lint、预览节奏测试、MinGW x64 白板编译和跨端回归通过。待 Xcode 编译与同网真机测量，未发布。

- **Android 底部操作栏重复按钮修复与 13 类 Lint 全量清理（未发布，已编译并复查 Lint，待真机验收）**：[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java) 在 `renderMediaSubContent` / `renderClassSubContent` 切换子页前先清空 `bottomActionBar` 并同步显隐；[CallActivity.java](Android/app/src/main/java/school/classboard/teacher/CallActivity.java) WebRTC 仅同源授权按需媒体权限并拦截外跳；新增 `data_extraction_rules.xml` / `backup_rules.xml`、`ic_stat_classboard.xml`、`ic_launcher_monochrome.xml`、`xml-v25/teacher_shortcuts.xml`，将 `teacher_icon.png` 移至 `drawable-nodpi` 并删除未使用的 `teacher_icon_bg.xml`；完成 12 处触摸无障碍、录音波形零分配、电池优化说明弹窗、8 处冗余 `SDK_INT` 清理及 `SetTextI18n` 格式化。本地已运行 `gradle :app:assembleDebug :app:lintDebug`。待真机重点验收媒体子页切换底部栏、WebRTC 麦克风开关权限、白板拖拽/缩放无误触、状态栏通知白标及 Android 13 主题图标。

- Android 本地调试包与线上正式包同为 3.6.17（33），仅本地含录音权限与文件打开修复。后续正式发版须递增构建号。

- **Android 更换外观/语言设置卡死修复（v3.6.17 构建 33 已发布）**：[SettingsActivity.java](Android/app/src/main/java/school/classboard/teacher/SettingsActivity.java) 外观/语言 `Spinner` 改为对比当前生效值后才触发重建，并通过 `scheduleAppearanceRecreate()` 防重入且延迟到下一帧执行，同时持久化 `result_changed` 确保退出设置后 [MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java)（亦改为 `handler.post` 异步重建）能正确刷新外观；[AppearanceActivity.java](Android/app/src/main/java/school/classboard/teacher/AppearanceActivity.java) 对字号档位做 `[0, 2]` 钳制。交接后重点在真机连续切换显示模式、字号、色系、正文颜色、语言与恢复默认，核对无卡死且返回主页立即生效。

- v3.6.17 学校服务已升级，下载中心使用 Windows 白板完整版。轻量版保留在 GitHub，语音模型和 Scriptable 未替换。重点复测跨午夜免打扰与旧账号授权。

- **免打扰模式支持即时开启（未发布，待编译与真机验收）**：Linux 服务端（[storage.c](Linux/native/storage.c)）为 `quiet` 表增量迁移 `manual` 列，`/b/{room}/api/quiet` 支持 `now`（立即开启并保留每日时段）、`now|0`（仅关即时）与 `0|0|0`（全关），查询在即时开启时返回 `start|end|tz|1`；iOS、Android、Windows 教师端与两份 `phone.html` 均已新增「立即开启」并兼容 4 段解析。交接后重点验收：立即开启后普通投递立即返回 `409 quiet`、插播仍可用、关闭后立即恢复以及原有每日时段不被覆盖。

- Android 离线听写已补充生命周期取消和模型回滚。新增 AsrModelStore.java、OfflineAsrManager.java 和 tests/AsrModelStoreTest.java 需一并纳入版本控制。待真机核对退后台后麦克风释放、取消后草稿不变、模型加载与删除。

- iOS 白板画面底栏变更仅涉及 BoardApp.swift 与 LiveCall.swift。全屏预览沿用原监听按钮。真机重点检查横屏切换时监听连续性和工具栏显隐。

- **Android 应用内离线语音转文字（未发布，待 CI `assembleRelease` 与真机验收）**：新增 [OfflineAsrManager.java](Android/app/src/main/java/school/classboard/teacher/OfflineAsrManager.java)，通过 `sherpa-onnx-2.0.4.aar`（`.github/workflows/build-apk.yml` 与 `.github/workflows/package-all.yml` 构建前自动下载并校验 SHA-256；本地如需编译请先将 `sherpa-onnx-2.0.4.aar` 放入 `Android/app/libs/`）替代系统 `RecognizerIntent`，按需从学校服务器 `/downloads/asr` 下载或从本机导入 `ClassBoard-ASR-Model.zip`（兼容 SenseVoice / Paraformer），并在「设置 → 离线语音识别」提供模型管理。交接后重点在无 GMS 国产安卓机验收首次下载、断网离线转写、最长 60 秒录音与 R8 混淆包原生库加载。

- 交接重点为两校同编号教室、零教室注册和登录、iOS 旧会话迁移与切换账号时的迟到响应。Android 两个发布工作流均要求固定签名，未触发 CI。

- **服务端管理员防破解、控制端账户管理同步与 Android R8 加固（源码已就绪，待 CI/原生编译与真机验收）**：
  - Linux 服务端（[routes.c](Linux/native/routes.c)、[main.c](Linux/native/main.c)）新增 `/admin/login` 单 IP 5 分钟 5 次独立限流与全局连续失败指数退避锁定（5 次起锁 60 秒翻倍至 30 分钟，锁定期直接返回 `429 wait` 不跑 PBKDF2），并修复 IPv6 本地回环反代（`::1` / `::ffff:127.0.0.1`）下 `X-Real-IP` 透传。
  - iOS（[BoardApp.swift](iOS/ClassBoard/Sources/BoardApp.swift)）、Android（[BoardApi.java](Android/app/src/main/java/school/classboard/teacher/BoardApi.java)、[SettingsActivity.java](Android/app/src/main/java/school/classboard/teacher/SettingsActivity.java)、[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java)）与 Windows 教师端（[Teacher.cs](Windows-Teacher/source/Teacher.cs)）均在「设置」顶部新增「账户管理」，展示已登录账号/服务器与「退出登录」，集成新增学校教室（账号+密码）与添加局域网教室，本人教室的重命名/重置白板密码/删除直连同步服务端，退出设置维持原选中班级；Windows 教师端同步移除顶部栏「退出账号」并改 `top.Dock = DockStyle.Fill` 修复右上角拥挤；iOS/Android 左上角菜单精简为管理中班级、「教师管理台」与「设置」，登录默认选首班并记住退出前选班，未登录直接显示登录页。
  - Android（[build.gradle](Android/app/build.gradle)、[proguard-rules.pro](Android/app/proguard-rules.pro)、[IntegrityGuard.java](Android/app/src/main/java/school/classboard/teacher/IntegrityGuard.java)、[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java)）已启用发布版 R8 混淆与签名/包名/防调试校验（CI 切换 `assembleRelease`），并将「媒体」（图片/语音/文件）与「课堂」（播放设置/任务队列/课堂工具）切换改为仅局部子内容区定向滑入淡入动画。
- **教师自助注册、教师工作台名下教室管理与控制端入口收口（四端已上传学校服务器，待真机验收）**：Linux 服务端（[board.h](Linux/native/board.h)、[storage.c](Linux/native/storage.c)、[routes.c](Linux/native/routes.c)）为 `rooms` 增加 `owner` 增量迁移，新增 `/account/register` 以及 `/account/owned-rooms`、`/account/create-room`、`/account/rename-room`、`/account/board-password`、`/account/delete-room`（均要求 `X-Board-Client: 1` 且仅允许操作归属当前教师的教室）；Web 教师工作台（[Linux/teacher.html](Linux/teacher.html)）新增教师注册与登录后「注册与管理我的教室」面板；iOS、Android 与 Windows 教师端均新增教师注册流程，并彻底移除 `/admin`（服务器管理后台）入口，只保留 `/teacher`（教师管理台）入口。本轮已修复 `BoardApi.java` 异常引用与 `tests/database-backup.py` 4 列插入；学校服务器下载中心已更新 `receiver`（`552,276 B`）、`teacher`（`3,341,389 B`）、`server`（Actions [50364850093](https://github.com/morpheusyeh/ClassBoard/actions/runs/50364850093)，`3,928,321 B`）与 `ios`（Actions [50364860792](https://github.com/morpheusyeh/ClassBoard/actions/runs/50364860792)，`10,120,037 B`，通过 `tests/ios-ipa.py`）并核对 SHA-256 全部 `MATCH`；Android 调试包已 `adb` 安装至测试机（线上固定签名 Android 槽位暂保留未覆盖）。
- **iOS/Android 全屏操控去重、全端倒计时默认收起与 Android 动效升级（待本机/CI 编译与真机验收）**：iOS（[BoardPreview.swift](iOS/ClassBoard/Sources/BoardPreview.swift)）与 Android（[CallActivity.java](Android/app/src/main/java/school/classboard/teacher/CallActivity.java)）全屏横屏操控条改为直接平铺不重复辅助键并去掉多余折叠面板/「更多键」弹窗；iOS（[BoardApp.swift](iOS/ClassBoard/Sources/BoardApp.swift)）、Android（[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java)）、Windows 教师端（[Workspace.cs](Windows-Teacher/source/Workspace.cs)）与网页端（[Linux/phone.html](Linux/phone.html)、[Windows-Receiver/source/phone.html](Windows-Receiver/source/phone.html)）倒计时默认收起、点击标题展开；Android（[BoardAppearance.java](Android/app/src/main/java/school/classboard/teacher/BoardAppearance.java)、[AppearanceActivity.java](Android/app/src/main/java/school/classboard/teacher/AppearanceActivity.java)、[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java)、[CallActivity.java](Android/app/src/main/java/school/classboard/teacher/CallActivity.java) 与 `res/anim/cb_slide_*.xml`）新增应用内页面转场、Tab/子页定向切换、局部展开收起过渡及按钮按压物理压缩/弹性回弹反馈。
- **全端倒计时支持自定义时长（1 秒至 24 小时，三列滚轮拨动，待 iOS CI 构建与真机验收）**：白板端 [countdown.h](Windows-Receiver/source/countdown.h) 将 `K<0|1><秒数>` 上限扩至 `86400` 秒并支持满 1 小时按 `HH:MM:SS` 显示（旧白板仍兼容 ≤1 小时，超 1 小时需升级白板端）；iOS、Android、Windows 教师端、学校网页与白板局域网页均保留 1/3/5/10/15 分钟、1 小时、24 小时快捷选项，并改为「时 / 分 / 秒」三列滚轮拨动、范围校验与本机偏好记忆。本地已通过 Windows 白板 MinGW-w64 编译（`Windows-Receiver/source/build.py`）、Windows 教师端 Roslyn 编译及自更新启动器打包、Android `gradle --no-daemon :app:assembleDebug` 编译与 `adb` 安装、网页 JS 语法与 `.cjs` 回归测试及 `tests/ios-source-membership.py`；已将 Windows 白板轻量包（`552,089 B`）与 Windows 教师端完整包（`3,339,906 B`）上传至学校服务器下载中心并核对 SHA-256 `MATCH`（保留线上固定签名 Android APK 未覆盖）；iOS 已通过 [Actions 构建 50052026489](https://github.com/morpheusyeh/ClassBoard/actions/runs/50052026489) 编译并通过 `tests/ios-ipa.py` 校验（`3.6.16 (30)`，`10,117,429 B`，`sha256=fe32669e4ae5...`），已替换 [v3.6.16 Release](https://github.com/morpheusyeh/ClassBoard/releases/tag/v3.6.16) 中的 `ClassBoardTeacher-ios.ipa` 与 `SHA256SUMS.txt`，并已上传学校服务器下载中心 `ios` 槽位核对 SHA-256 `MATCH`。待后续按需触发 CI 构建 Android 固定签名包与 Linux 服务端并做真机复测。

- Windows 白板 `814ddd3` 将倒计时字号上限从可用高度的 2/3 调到 2/5。`KC` 隐藏展示后直接返回，避免 `pop()` 再次显示全屏窗口。构建 `50005997130` 的白板轻量包（`549,305 B`，`sha256=71b6612f6835...`）已重新上传学校服务器下载中心并核对 `MATCH`，在线白板空闲时将自动更新，待 Windows 真机验证。

- **v3.6.16 五端已上传学校服务器下载中心（`/version` 已热更新至 `3.6.16`）**：已上传 `server`（`3,919,121 B`）、`receiver` 轻量包（`549,304 B`，含 `14a267d` `KC` 倒计时取消后会重新显示遮罩的问题，构建 [49995864484](https://github.com/morpheusyeh/ClassBoard/actions/runs/49995864484)）、`teacher`（`3,338,364 B`）、`ios`（`10,103,643 B`）与 `android`（`839,316 B`，`versionCode 31`，构建 [49983624642](https://github.com/morpheusyeh/ClassBoard/actions/runs/49983624642)），`/downloads/list` 五槽位 SHA-256 全部 `MATCH` 且 `ver=3.6.16`（`asr` 与 `scriptable` 保持原样）。交接后按 [docs/verification.md](docs/verification.md) 在真机复测 Android 推送/滚动/图标、iOS 多窗口滚动/看视频/相册及各端倒计时取消与文件回执。
- **iOS 多窗口远程滚动定位修复（已通过 [Actions iOS 构建 49965035558](https://github.com/morpheusyeh/ClassBoard/actions/runs/49965035558)，待真机复测）**：修复 [BoardPreview.swift](iOS/ClassBoard/Sources/BoardPreview.swift) 与 [BoardApp.swift](iOS/ClassBoard/Sources/BoardApp.swift) 中「向上滚动 / 向下滚动」固定发往屏幕正中 `(32768, 32768)` 导致多窗口时只滚动固定窗口的问题；现由 `BoardInputChannel` 跟踪最近点击/拖拽落点与当前可见视口，优先滚动当前操作窗口，缩放平移离开后回退至当前可见画面中心。已更新 [tests/ios-control.py](tests/ios-control.py) 并通过 `tests/ios-source-membership.py`。
- **Android 原生教师端恢复开发与后台推送加固（v3.6.15 / versionCode 31，待提交推送并触发 CI 构建 APK 及真机复测）**：
  - 按 iOS v3.6.15 全部功能（不含 iOS 推送）完成 Android 原生端重写与补齐，并接入 Android 原生信息推送（实时前台服务 + 省电 `JobScheduler` + 开机恢复，不依赖外部推送服务）。
  - 初版（versionCode 29，构建 [49706965745](https://github.com/morpheusyeh/ClassBoard/actions/runs/49706965745)）与 7 项体验修复版（versionCode 30，构建 [49965030029](https://github.com/morpheusyeh/ClassBoard/actions/runs/49965030029)）均已通过 Actions 编译并经真机实测。本轮针对「切到后台后收不到消息推送」完成专项修复（versionCode 31）：`MainActivity` 改为在 `onResume()` 提前拉起实时前台服务、`onStop()` 仅刷新低功耗唤醒兜底避免 Android 12+ 后台限制；新增 [InboxWakeReceiver.java](Android/app/src/main/java/school/classboard/teacher/InboxWakeReceiver.java) 提供 60 秒 `AlarmManager.setAndAllowWhileIdle` 唤醒并保留 `JobScheduler` 双重保底；前台服务与唤醒轮询均短持 `PARTIAL_WAKE_LOCK`；通知渠道升级为 `IMPORTANCE_LOW`（常驻服务）+ 同教室新消息先清旧再发防折叠静音；设置页新增电池优化状态检测、服务错误诊断及一键「关闭省电/电池优化限制」按钮。
  - 本机无 JDK / Android SDK，待用户确认提交推送并触发 `build-apk.yml` 编译后，在真机开启「关闭省电/电池优化限制」并复测切后台/锁屏推送到达。
- **控制端在线状态、文件保存回执与 iOS 三项交互优化（源码已完成，待打包与真机验收）**：
  - 修复网页教师端（[teacher.html](Linux/teacher.html)）「关于」读取白板版本失败（原复选框未设置 `value`），并在网页、Windows 教师端（[Teacher.cs](Windows-Teacher/source/Teacher.cs)）和 iOS（[BoardApp.swift](iOS/ClassBoard/Sources/BoardApp.swift)）的「关于」页同时展示服务端与白板端各自的在线/离线状态。
  - 跨端文件发送新增 `fileinfo` / `fileack` 详情协议（见 [docs/protocol.md](docs/protocol.md)），覆盖 Linux 服务端（[files.c](Linux/native/files.c)）、Windows 白板（[cloud_files.h](Windows-Receiver/source/cloud_files.h)、[local_files.h](Windows-Receiver/source/local_files.h)、[server.h](Windows-Receiver/source/server.h)）及三端控制端，上传后自动回执「已保存到白板：下载\\<文件名>」或具体失败原因。
  - iOS 原生端：修复发送页相册首次点击闪退（[MediaPanel.swift](iOS/ClassBoard/Sources/MediaPanel.swift)）；看视频页视频上移且选项全放画面下方（[LiveCall.swift](iOS/ClassBoard/Sources/LiveCall.swift)）；看白板「拖拽」改为「向下滚动」且横屏操控展开更多快捷按钮（[BoardPreview.swift](iOS/ClassBoard/Sources/BoardPreview.swift)）。
  - Android 按 iOS 标准完整复刻已确认延至下一阶段单独规划。本地编译与全量回归已通过，待用户确认后定向构建四端并上传学校服务器，再做真机验收。
- **控制端「关于」版本展示、Windows 教师端「设置」页与下载中心「上架时间」（学校服务器四端已更新）**：源码 `e6c3a0d` / `24c8e43` / `f685d56`。已通过 Actions 定向构建（白板 [49354666033](https://github.com/morpheusyeh/ClassBoard/actions/runs/49354666033)、教师端 [49356906060](https://github.com/morpheusyeh/ClassBoard/actions/runs/49356906060)、服务端 [49447193149](https://github.com/morpheusyeh/ClassBoard/actions/runs/49447193149)、iOS [49447197042](https://github.com/morpheusyeh/ClassBoard/actions/runs/49447197042)）并将全部四端受维护产物上传至学校服务器下载中心核对 `MATCH`（`server` `3,917,560 B`、`receiver` `548,484 B`、`teacher` `3,336,425 B`、`ios` `10,084,994 B`）。交接后待实机验收：① Windows 教师端「设置」页切换跟随系统/浅色/夜间皮肤与 4 档界面字号及「关于课堂白板」版本刷新；② iOS「设置 → 关于课堂白板」与网页教师端顶栏「关于」弹窗显示服务端与白板端版本；③ 下载中心各卡片显示本地时区「上架时间」。
- **Windows 白板 LocalSystem 模式（v3.6.15 附件更新）**：新增 [system_service.h](Windows-Receiver/source/system_service.h) 与管理员脚本 [EnableSystemMode.cmd](Windows-Receiver/EnableSystemMode.cmd) / [DisableSystemMode.cmd](Windows-Receiver/DisableSystemMode.cmd)。已通过 [Actions 白板构建 49343850624](https://github.com/morpheusyeh/ClassBoard/actions/runs/49343850624) 与 [附件替换 49344344708](https://github.com/morpheusyeh/ClassBoard/actions/runs/49344344708) 替换 `v3.6.15` 白板完整/轻量包与 `SHA256SUMS.txt`，并将新版轻量包（`548,237 B`）上传至学校服务器下载中心核对 `MATCH`。管理员右键运行 `EnableSystemMode.cmd` 后注册 `ClassBoardInputService`（`ClassBoardSystem.exe --input-service`），支持查看和操作 Windows 锁屏界面（Winlogon）及希沃等管理员权限窗口，不改变主程序用户凭据也不阻塞自动更新。
- **白板远程点击无响应修复（v3.6.15 附件更新）**：针对 iOS 操控显示「白板已确认」但 Windows 桌面/触摸一体机未触发点击的问题，[remote_input.h](Windows-Receiver/source/remote_input.h) 改为 `SetCursorPos` + 分步延时 `SendInput`（带 `MOUSEEVENTF_MOVE|MOUSEEVENTF_ABSOLUTE` 与光标落点校验）。已通过 [Actions 白板构建 49322286865](https://github.com/morpheusyeh/ClassBoard/actions/runs/49322286865) 与 [附件替换 49323431003](https://github.com/morpheusyeh/ClassBoard/actions/runs/49323431003) 替换 `v3.6.15` 白板完整/轻量包和 `SHA256SUMS.txt`，并已上传学校服务器下载中心核对 `MATCH`。现场若仍被管理员窗口（如希沃管家/高权限浮窗）拦截，需核对 Windows UIPI 权限级别或安全软件键鼠保护设置。

[GitHub Actions](https://github.com/morpheusyeh/ClassBoard/actions/runs/49292141619) 回归、四端构建和验包全部通过。[v3.6.15](https://github.com/morpheusyeh/ClassBoard/releases/tag/v3.6.15) 已发布，源码 `2f09e2f`，iOS 构建号 29。已核对五个包的 GitHub SHA-256 摘要与发行清单一致，四项受维护产物（Linux 服务端、Windows 白板轻量包、Windows 教师端、iOS IPA）已上传学校服务器下载中心且 SHA-256 全部匹配（7/7 槽位就绪，四槽位 `ver=3.6.15`；上传后即时查询 `/version` 为 `3.6.14`，待服务端自动更新切换）。

## 摄像头与通话（v3.6.15）

联调使用 v3.6.15 白板和 iOS 构建 29。对照 [验收步骤](docs/verification.md) 分别记录采集、发送和解码帧率。重点检查低照度、拔插摄像头、通话中切换通道和退出后的设备释放。保留 v3.6.14 的原附件。

## iOS 操控（v3.6.15）

现场核对蓝圈之后的回执。若收到确认但目标应用未响应，记录白板当时显示的应用、鼠标是否移动，以及普通窗口能否操作。若未确认，分别核对学校中转与同网路径。不要用真实学生资料做测试。本次未替换已发布的附件。

## 2026-12-14 v3.6.14 附件更新

本次涉及 Windows 白板、Windows 教师端、iOS、Linux 中转与网页。验证短时掉线恢复后仍在同一班级，关闭操控再开启时没有旧点击。[全端编译](https://github.com/morpheusyeh/ClassBoard/actions/runs/49250889627)和[附件替换](https://github.com/morpheusyeh/ClassBoard/actions/runs/49251597393)通过。五个程序包的 SHA-256 与清单一致。版本仍为 v3.6.14，iOS 构建号 28。Git 标签保留首次发布的源码；替换后的四项受维护产物（Linux 服务端、Windows 白板轻量包、Windows 教师端、iOS IPA）已上传学校服务器下载中心并核对 SHA-256 全部匹配，学校服务端运行版本为 `3.6.14`（7/7 槽位就绪）。现场测试时关闭托盘图标，再从主程序入口验证恢复。使用两台教师设备同时传文件和调图，检查空闲后能重新连接。

## 2026-12-14 局部帧与多端验证

[v3.6.14 正式附件](https://github.com/morpheusyeh/ClassBoard/releases/tag/v3.6.14)已通过 SHA-256 与 `tests/ios-ipa.py` 校验；四项受维护产物（Linux 服务端、Windows 白板轻量包、Windows 教师端、iOS IPA `3.6.14 (28)`）已上传学校服务器下载中心且 SHA-256 全部匹配，学校服务端已自动热更新至 `3.6.14`（7/7 槽位就绪）。参见[进度](PROGRESS.md)和[验收记录](docs/verification.md)。现场重点检查连续书写、快速切班、断网恢复、8 kHz 蓝牙音频、显卡编码、跨机大文件和断电恢复。白板主窗口与托盘均保留手动升级，需验证自动重试暂停后仍能手动重试。

## 2026-12-14 数据维护与取帧

已在独立临时目录测试备份恢复及取帧调度。未操作学校数据库，未部署。上线后先按[恢复手册](docs/deployment.md#数据库备份与恢复)制作快照，在隔离副本演练。继续验证慢网、长时间运行与资源占用。

## 2026-12-14 白板升级与服务器监测

基于 `e3e36dd`，已核对主窗口及托盘手动更新路径。下一步在测试白板上验证显示与隐藏状态升级、启动失败恢复以及手动重试。未发布、未部署。

## 2026-12-14 五阶段优化首轮

从 `cfc491d` 开始，未升级版本或部署。按 [进度](PROGRESS.md) 跟进未完项。原生端优先验证 iOS 新文件目标成员关系、会话更换及长对话翻页，以及 Windows 多班同时弹窗和白板连续高清预览。

## 2026-12-14 审核修复

基于 `091c149` 完成三端班级同步、Linux 摘要缓存和白板预览修复。未发版或部署。继续验证时请按[验收清单](docs/verification.md)模拟慢网退出及重新登录。

## 2026-12-13 源码注释复核

基于 `c39396d` 补充模块职责、重试条件、回执和分页边界。此次只改注释和文档，未重新打包或部署。下列构建和实机验收状态沿用原记录。

## 最新进展（2026-12-13 · 未发版提交 `7102710`）

- **白板端推送新更新自动静默更新并重启**：Linux 服务端 `release.h` / `relay.c` 在 `/b/{room}/board/poll` 响应头附带内存缓存的 `X-Board-Release: <64-hex>`（管理员发布新白板包时立即刷新）；白板端 `cloud.h` / `receiver_update.h` / `board.c` 收到新哈希后在空闲时自动静默下载校验并重启（无需等待 24 小时），保留全部教室凭据、管理密码、音色/任务/语音包，并按更新前主窗口是否可见自动选择 `--reconnect` 或 `--autostart` 恢复原状态。
- **跨端网络传输效率与资源占用优化**：Linux `main.c` 合并 ≤16 KiB 小响应为单次 `SSL_write` 并按并发负载动态延长 Keep-Alive 超时至 30s；白板 `lessonpreview.h` 用 `CreateDIBSection` + 像素哈希在静止帧直接跳过 GDI+ JPEG 编码、`cloud.h` 复用 2 MiB 回执缓冲且断线按 3→6→12→20s 退避；Windows 教师端 `Desktop.cs`、网页 `teacher.html` 与 iOS `BoardApp.swift` 在画面静止时自适应放宽拉帧间隔（Windows 教师端最小化时自动停帧），画面变化或操控时立即恢复全速。
- **控制端自动同步新增授权班级**：iOS（`BoardController.syncNewAuthorizedRooms` / `syncAllAuthorizedRooms`）、Windows 教师端（`Teacher.SyncNewRooms` + `Connections.PollInbox`）与网页 `Linux/teacher.html`（`pollInbox` 触发 `load`）复用前台 `/account/inbox-heads` 轮询，在网页后台新添加并授权教室给当前账号后约 5 秒内（或 iOS 回到前台时）自动增量拉取 `/account/rooms` 加入可控班级列表，不增加空闲请求、不中断当前画面预览或声音监听，且尊重本机手动移除/隐藏设置。
- **白板窗口/托盘交互、音色过滤与滚动、登录 Tab 导航与通话启动修复**：`board.c` 改为仅 `WM_CLOSE` 才隐藏到托盘（点击任务栏/状态栏图标或最小化不关闭窗口）；`traylock.h` 通过 `focus_lock_dialog()`（`AttachThreadInput` + `DS_SETFOREGROUND`）让点击托盘图标后密码框直接获焦可输入；`traylock.h` / `tray.h` / `board_login.h` / `board.c` 修复首次设置初始教师管理密码（及 `SET_PASSWORD`）与白板账号登录（`--reconnect` 重启）后主程序窗口稳定弹出置前（不绕过已隐藏锁定的托盘）；`speech.h` 过滤系统 Microsoft 音色仅保留 `Huihui Desktop`（自带语音包与非微软音色不变）；`board.c` 为播报音色下拉框补齐 `WS_VSCROLL`（`0x50210003`）恢复滚轮与滚动条滑动；`board_login.h` / `board.c` 接入 `IsDialogMessageW` 修复登录窗口 `Tab` 切换输入框；`StartCall.cmd` 改为探测 Python 3.9–3.13、修复残缺虚拟环境、pip 回退国内镜像、可选 `aiortc` 预编译包并输出 `call-start.log`。
- **白板消息班级置顶排序**：iOS `NativeInbox`、Windows 教师端 `InboxConversation.cs` 与网页 `Linux/teacher.html` 在加载/刷新「白板消息」时，将最新收到白板来信的班级排到最上方（按来信时间降序、同秒按序号降序，无来信班级保持原序）。
- **视频通话麦克风修复**：修复 iOS 视频通话切开麦克风时 `AVAudioEngine` 已启动导致 `inputNode` 0 Hz 格式失败并支持 8 kHz HFP；Windows 教师端通过 `SyncEmbeddedWebRtcMic` / `window.setNativeMic` 将外层「开启教师端麦克风」复选框同步到内嵌 WebRTC；修复 `Linux/call.html` 在 WebRTC 回退 HTTPS 时复用已有 `s.stream` 却跳过挂载 `AudioWorkletNode` 的缺陷。
- **构建与学校服务器**：[Actions 构建 49131200741](https://github.com/morpheusyeh/ClassBoard/actions/runs/49131200741)（`publish_release=false`）四端全部通过，iOS IPA `3.6.13 (27)` 通过 `tests/ios-ipa.py` 及 `Info.plist` 扩展项校验。四个受维护包（Linux 服务端、Windows 白板轻量包、Windows 教师端、iOS IPA）已上传至学校服务器下载中心且 SHA-256 全部匹配，学校服务端已自动热更新至 `3.6.13`。尚未在真机验收新功能，未发新 GitHub Release。
- **待发图片旋转与远程白板旋转**：`scene` 新增单字节 `L`（逆时针 90°）与 `R`（顺时针 90°），`Linux/native/relay.c` 将其纳入图片调整命令支持与实时讲话并发排队；白板 `scene.h` 调用 GDI+ `GdipImageRotateFlip` 旋转并居中重绘，不递增展示修订号（旧版白板返回 `400`）。iOS、Windows 教师端与网页 `phone.html` 均支持发送前本地旋转和远程控制白板旋转。协议细节见[接口与兼容性](docs/protocol.md)。
- **iOS 后台刷新与本地通知**：`BoardBackgroundRefresh` 注册 `BGAppRefreshTask`（`org.classboard.localremote.inbox-refresh`）并复用 `/account/inbox-heads` 与 `/b/{room}/api/inbox`，**默认关闭**（避免与 Bark 重复提醒），可在「设置 → 通知」按需开启。钥匙串令牌访问级别已改为 `AfterFirstUnlockThisDeviceOnly` 并在前台启动时自动迁移。
- **iOS 系统分享 / 打开方式**：`Info.plist` 注册 `CFBundleDocumentTypes`（`public.image`、`public.audio`、`public.data`、`public.content`、`public.item`）与 `LSSupportsOpeningDocumentsInPlace = false`，主 App 通过 `.onOpenURL` 接管分享文件并按类型导入「媒体」对应页（不新增 Share Extension，不额外占用免费 Apple ID 的 App ID 配额）。

播放列表每次展示最多 30 条，底层 H2 单页仍为 20 条。回归时测试 30、31、60、61 条，以及收起后再次追加。

## v3.6.13 · 历史记录

先更新 Linux，再更新 Windows 白板和教师端。白板和各教师账号保留独立清空位置。旧服务器会忽略翻页参数并继续淘汰历史，不能仅升级客户端。白板语音包和任务不在播放清理范围内。

交接时核对[分页协议](docs/protocol.md#历史翻页与清理)和[升级说明](docs/deployment.md)。关注原图占用的数据库空间、长对话首次打开的耗时和内存峰值。测试清空仅使用临时教室。

## v3.6.12 交接

- [版本进度](PROGRESS.md)区分本地测试、Actions 和设备验收。发布使用 `package-all.yml` 的 `target=all` 与 `publish_release=true`，构建对应的 main 提交。发布后核对五个包的摘要。发布不会自动更新学校服务器。
- 消息漏报时先分清前台轮询、已读回执和后台 Bark 推送。用测试账号核对 `/account/inbox-heads` 授权范围和当前序号，再检查逐班明细。首次登录和清空后的序号回退都不会触发历史消息提醒。
- 拖动图片导致讲话间断时，先区分局域网与学校中转。中转侧用 `tests/classroom-transport.py` 验证双向到达顺序。实机仍需记录声音是否中断及是否误退出图片。
- 文件中转短暂失败时，白板只重读当前分块。用 `tests/file-chunk.c` 验证退避、短读与停止条件。代理必须允许 1 MiB 数据加传输编号。

## iOS 媒体与反馈

iOS 实时讲话由 MediaPanel 持有。调整图片时保持麦克风会话，进入后台或离开媒体页时结束。测试请先在白板展示图片，再开始讲话。

iOS 清除课堂反馈仅隐藏当前页面中的同一条反馈。现有接口只返回文字，不提供事件编号。两次轮询之间若产生完全相同的反馈且没有观察到中间状态，客户端无法区分。

白板发版和替换附件时需同时保留完整、轻量两个 ZIP，校验清单涵盖五个程序包。

## 对话、菜单和文件更新

先升级 Linux，再升级 Windows 白板及两个原生教师端。学校网页随服务端更新，白板局域网页随接收端更新。旧版白板能返回 `file1`，仍可能拒绝超过旧上限的文件。遇到 `file-size` 先核对实际接收端版本和传输路径。

清空使用两个独立序号，按账号和教室保存。验证时给同一班级分配两个教师账号，分别检查教师同步和白板隔离。不要用生产班级做清空测试。清空后没有白板来信时，教师可以通过「文字通知」继续发言。待真机验证事项见 [PROGRESS.md](PROGRESS.md)。

## 过往交接记录

以下记录对应当时的版本和环境，保留作历史参考。当前部署、构建和验收以文首说明和 docs 目录为准。

<details>
<summary>展开历史记录</summary>

## 已有功能

先升级 Linux 以支持 iOS 注销令牌。离线时手机只清除本机会话，原令牌可能仍有效。升级白板后请分别从全屏文字和对话记录测试复制、打开单个网址、多网址选择及取消。

已读回执需要新版 Linux 服务端、Windows 白板和所用教师端。服务端启动时为现有回复记录补充回执字段，旧请求格式可继续使用。白板对话中的前台显示触发普通回复回执，全屏回复仍按白板的展示确认记录。

iOS 全屏看白板的操控快捷键在预览视图内展开，和工具栏共用横屏布局。按 [测试与验收](docs/verification.md) 核对系统实际横屏和锁定方向两种情况。

iOS 和 Windows 教师端在班级对话底部发送回复。默认使用该班最新来信的序号，可从消息菜单引用其他来信。前台新消息弹窗继续提供快捷回复，继续使用已部署的回复、状态及历史接口。

白板通话服务状态由 Python 通话进程在成功注册后报告，接收端轮询 Windows 事件，只更新管理窗口按钮。开机自启、账号重连和发起通话均在后台运行，通话结束时也不弹窗。升级时使用 Windows 白板完整版，确保接收端与通话组件同步。Windows 教师端的网页通话状态还需要新版 Linux 通话页面。

白板账号上线时，先更新 Linux 与 Windows 白板完整版，再在学校后台按教室设置密码。旧 INI 教室在迁移前仍可连接；密码变更会撤销该教室的旧设备凭据。Windows 接收端和通话组件使用同一 Windows 用户保护的凭据。

新增文件直传需更新 Windows 白板、iOS 和 Windows 教师端。局域网单文件上限 2048 MiB，学校中转 512 MiB。学校登录的原生端沿用既有局域网凭据，探测白板的文件功能后再选择传输路径。学校网页工作台继续使用中转文件槽位；浏览器直传从白板的局域网页面配对后进入。

新版管理后台支持直接选择 GitHub Actions 服务端产物 ZIP，并在浏览器内提取部署包。旧版后台或者浏览器无法自动解包时，上传内层的 `ClassBoard-Linux-Server.zip`。Actions 的 Linux 打包摘要也提供这两种入口的说明。

当前开发入口见 [开发与构建](docs/development.md)，本次补丁版为 `v3.6.11`。发布 Linux 服务端、Windows 教师端与白板端，以及 iOS 原生 IPA。Android 原生端暂停维护，历史 APK 保留在 v3.6.10。以下保留历史基线和当前实现摘要。历史版本与生产状态需以对应发布记录和实际部署为准。

[v3.6.11](https://github.com/morpheusyeh/ClassBoard/releases/tag/v3.6.11) 最新附件来自[源码提交](https://github.com/morpheusyeh/ClassBoard/commit/2f0a2b485b3f198fe6f0c5a3c9624d1a28e47590)，包含后台自动识别上传版本、教师回复的白板窗口状态和全屏选项、Windows 教师端离线预览修复。iOS 版本 3.6.11，构建号 25。[Actions 打包](https://github.com/morpheusyeh/ClassBoard/actions/runs/48726028550) · [附件替换记录](https://github.com/morpheusyeh/ClassBoard/actions/runs/48726702441)

学校后台随 Linux 服务端更新。更新后上传程序只需选文件。回复功能的完整状态显示需同时更新 Linux 服务端、Windows 白板及对应教师端。实体白板和教师端界面仍需联调，见[测试与验收](docs/verification.md)。

v3.6.11 的 Windows 白板附件已加入日检自动更新和接收文件。新版 iOS 已打包为 Actions 产物，尚未替换公开 IPA。部署文件投递需一起升级 Linux 和 Windows 白板，并更新对应教师端。

未发布的教师端续用设置由各端本机保存。网页工作台的偏好按教师账号区分，重新登录后显示「继续上次教室」。局域网网页随白板接收端更新，学校网页随 Linux 服务端更新。上线前按验收表核对断开重开、换账号和撤销教室授权。

iOS 和 Windows 教师端可重新选择本次会话的近期录音。新版 Windows 视频默认填满视频内框，退出内框全屏后通话仍继续。

白板发件支持原图。旧教师端可看到图片消息文字，更新后可从「白板消息」保存附件。白板与服务端需要一起更新。

未发布的收件图片预览支持放大、缩小和拖动。iOS 在现有图片预览内捏合或双击，Windows 和网页从收件箱点「查看图片」。学校网页随 Linux 更新，原生端随各自程序包更新，继续使用已有的图片附件接口。

回复记录依赖新版 Linux 服务端。升级时保留现有 SQLite 数据库，旧窗口回复自动显示。新全屏回复需要新版教师端和服务端配合，白板仍使用原有文字展示和回复读取接口。

三端教师消息中心先列出所有授权班级，打开班级后显示历史对话。左侧为白板消息和定时反馈，右侧为教师回复。打开对话时使用该班的收件、原图和回复接口，应用主界面的控制教室仍可单独选择。

详细播放记录由新白板接收端生成。学校连接需要新版 Linux 服务转发，局域直连读取白板内嵌网页。控制端遇到旧版接口会继续读取原摘要，旧记录在保留数据目录的升级中自动迁移。发布时一并更新对应教师端。

iOS 首页的「切换班级 → 设置」集中外观、Bark 通知、帮助和版本信息。图片控制从图片页底部进入独立预览，复用现有图片位移命令，连续拖动沿用白板回执的修订值。

iOS 英文界面来自项目内的语言资源。App 语言保存在本机。新增界面文案时同步更新英文资源，班级名称、服务器消息和白板朗读内容仍使用原始数据。 首个随此调整构建的个人侧载包为 3.6.11（25），来自 `main` 上的 `2b8f949`，已核对英文界面资源和中英文桌面显示名。[Actions 构建](https://github.com/morpheusyeh/ClassBoard/actions/runs/48830752086) · [侧载产物](https://github.com/morpheusyeh/ClassBoard/actions/runs/48830752086/artifacts/16547393633)

待发附件的裁剪、画笔和文字编辑在接收端本机完成。应用时优先输出 PNG，必要时用 JPEG 保持在上传上限内。

iOS 全屏白板预览请求当前场景切到横屏，并把恢复工具栏的按钮放在横屏布局内。系统无法旋转时沿用 App 内横屏布局。

Windows 教师端已接入原分辨率白板预览和短时断线重连。学校环境的白板在线状态和高清画面仍需实测。

Windows 教师端白板消息从左侧工作台菜单打开。消息汇总沿用各教室的现有收件接口。

iOS 文字页已加入可展开的实时白板画面，底部栏增强标签对比度并加入切换过渡。待真机确认窄屏、键盘及减少动态效果。

新版后台从 Linux 服务端、Windows 教师端和 Windows 白板端 ZIP 读取版本。服务器安装新版后，这三个上传入口只需选文件。验收见 [测试与验收](docs/verification.md)。

当前工作区已将共用外观扩展到 iOS 主要页面和弹窗、Windows 教师工作台与独立窗口，以及白板接收端的管理、发件、全屏展示和更新状态。Windows 两端本地交叉编译通过，iOS 3.6.10（23）已生成并校验个人侧载 IPA。构建和实机检查项见 [当前开发进度](PROGRESS.md) 与 [测试与验收](docs/verification.md)。

基线为 2026-12-05 的多端高清版。Windows 教师端 3.2、安卓 2.5、白板接收端原生更新、Linux 教师端发布入口及高清桌面预览均已合并进源码目录。聊天中间曾输出多个分支压缩包，以此项目目录和 Git 初始提交为继续开发的起点。

## 初始基线的入口与协议

- Linux 从 `native/main.c` 启动，`routes.c` 负责账号、管理与下载路由，`relay.c` 排队、转发指令及等待白板回执，`storage.c` 处理 SQLite，`calls.c` 处理现场通话，`release.h` 实现各客户端发布包。
- 教师以教室授权访问 `/b/{room}/api/...`。白板使用 `ClassBoard-server.ini` 的 `[server]` 配置和设备密钥访问 `/b/{room}/board/...`。部署后台独立登录。设备配置由管理后台生成。
- 白板 `source/board.c` 是 Win32 入口。 `cloud.h` 描述 HTTPS 协议，`lessonpreview.h` 处理画面，`gallery.h` 保存本次运行中最近 9 张独立图片，`receiver_update.h` 负责下载、校验、替换、失败回退。白板安装时保留教室配置，包内解压由 `inflate.h` 完成。
- `plan display` 返回课堂展示内容，`plan hdframe` 走学校 HTTPS 服务，返回 `F2|` 加主屏幕 JPEG 的 Base64（长边最高 1920）或 `F2|stopped`。学校服务器连通是新版高清图像入口的前提。白板正发送时有小提示和本机停止入口。
- 图片 JPEG 可发送长边最高约 3840。白板拖动画面走 `scene` 的二进制 `P` 数据，随后是两个小端有符号 16 位位移量，每个单位是显示区域的万分之一。逐张发送后，白板可点数字切换。拼图展示保留为单张合成图。
- Linux 已有白板、教师端、Linux 服务三种独立的发布槽位，分段更新与现有 SHA-256 逻辑由程序自动处理。Linux 已配置的定时任务每 10 分钟检查。白板更新运行本程序的 GUI 副本。教师更新通过已登录账号的 `/account/teacher-release` 和 `/account/teacher-download` 下载。教师发行包中的本机外层启动器会通过环境变量把它的文件路径传给 WinForms 进程。
- 教师端 `source/Desktop.cs` 实现内嵌预览、横向窗口所用帧读取、拖动和程序更新。安卓 `MainActivity.java`、`CallActivity.java`、`PhotoDrag.java` 管理对应交互。iOS 原生入口在 `iOS/ClassBoard/Sources/BoardApp.swift`。Scriptable 的录音、图片等界面仍有部分复用服务器网页。

## 测试范围和后续验证

- 基线通过 Linux 服务端 HTTPS 模拟测试，包括发布、分段下载、权限、高清包和拖动指令。白板更新文件替换与回滚以模拟本机文件操作验证。
- 安卓 2.5 已打包并验证签名，迁移源码未携带签名材料。Windows 白板和教师端的外层启动器曾生成 x64 EXE。WinForms 首次运行编译、白板升级全过程、各端连实体白板、iOS 原生真机签名和画面流畅度尚待实测。
- Windows 教师端的常规开发用 `source/build.ps1`。 `launcher/` 保留当前发行启动器及其打包脚本，打包脚本依赖 LLVM 19 和 Windows x64 PE 链接工具。完整包的外层启动器生成命令见 [开发与构建](docs/development.md#windows-教师端)。
- 旧白板如果点击更新就闪退，首次需手动退出并覆盖新版白板，再检查程序内更新是否正常。随后重点测试断网、旧版本、WinForms 首次启动及托盘模式下重启。
- 生产服务器地址、账号和签名配置需来自部署者。使用旧版 Windows 白板发布包内的 `Voices/` 复用语音模型与运行库，程序仍有 Windows 中文语音路径。

## 历史构建产物

- [Linux x86_64 服务端](https://chatgpt.com/library?file_id=libfile_6b21198491dc8191a60c8996a2db605c&account_id=personal)
- [Windows 白板接收端和语音资源](https://chatgpt.com/library?file_id=libfile_bbb5c4c785508191b34ebfed786ce645&account_id=personal)
- [Windows 教师端 3.2](https://chatgpt.com/library?file_id=libfile_b97d1625c73c8191aa56e61000f56493&account_id=personal)
- [安卓 2.5 APK](https://chatgpt.com/library?file_id=libfile_045cdde427388191be13a05b4722154f&account_id=personal)

## 3.5.0 进展（2026-12-07）

- 统一版本号 `3.5.0`（`VERSION`、README、安卓 `versionCode 10`、Windows 教师端）。已合并到 `main` 并打 tag `v3.5.0`。GitHub Actions 五端构建全部通过。Release 附完整包：https://github.com/morpheusyeh/ClassBoard/releases/tag/v3.5.0 。以后发布 Release 都附完整包。
- 三个完整包（教师端、Linux 服务端、白板接收端）已上传到学校服务器的发布槽位，SHA-256 已校验，服务器 `classboard-update` 定时任务会自动升级。
- **远程桌面控制**：控制端看白板实时画面时可以直接操作白板桌面。协议是 `POST /b/{room}/api/scene`，二进制前缀 `M`，单包上限 1024B，继续用教室授权和 HTTPS `cloudLease` 鉴权。子指令：`L` 单击、`D` 双击、`R` 右键、`G` 拖动（原子操作）、`W` 滚轮、`K` 白名单快捷键、`T` UTF-8 文本。白板在 `remote_input.h` 里用 `SendInput` 执行；`relay.c` 不做 revision 判断，排队转发，并回传 `remote-stopped`（各端对这个 403 不当作登出）。控制端轮询约 280–300ms，有输入时立即唤醒。
- 按用户要求，白板端执行远程控制时**不弹授权、不显示文字提示**，完全由控制端操作（已去掉红色提示条和本机开关）。AGENTS.md 已同步改成这条规则。
- 各端入口：Web 教师工作台 `Linux/teacher.html`（`#boardCtrlBtn`/`#boardDeck`）、单教室页 `Linux/phone.html` 的 `screenPanel()`、Windows 教师端 `Desktop.cs`/`Teacher.cs`（主菜单“看白板画面”页 `AddBoardHomePage()` 和全屏 `LessonView()`）、安卓 `BoardApi.java`/`PhotoDrag.java`/`CallActivity.java`、iOS `BoardApp.swift`（`RemoteDeckBar`、`BoardViewport`）、Scriptable `ClassBoard-iPhone-HD.scriptable` 的 `previewScreen()`。
- 其他改动：“看白板画面”入口移到主菜单；各端界面改成接近 iOS 的风格；实时通话默认不开麦克风；屏幕和摄像头画面放大。
- 验证情况：本地 `make -C Linux/native`（-Wall -Wextra）零告警，白板 `build.py` 构建通过，JS `node --check` 通过，`node tests/web-preview.cjs` 通过，CI 五端构建通过。**尚未做真机联调**：远程点击、拖动、文本输入的坐标精度（尤其是旋转和多显示器）、各端在实体白板上的延迟。

开发中的四端统一收件箱与外观设置详见 [开发进度](PROGRESS.md)，已有 v3.6.10 包的功能以该版本变更记录为准。

iOS 音量与监听连续性的开发版改动涉及原生 App 和 Windows 白板通话脚本。验证进度见 [PROGRESS.md](PROGRESS.md)。

## 当前源码（3.6.10）

v3.6.10 发布后停止维护 Scriptable；后续 iPhone 需求进入原生端。

本版新增跨端班级消息提醒、Bark 正文、白板管理入口密码与下载卡片版本修复。升级 Bark 脚本需运行新版 Linux/deploy.sh。真机验收进度见 [PROGRESS.md](PROGRESS.md)。

- 高清预览支持 `plan hdframe2|<8 位小写十六进制帧标识>`。首次请求用 `00000000`。画面变化时返回 `F3|<新帧标识>|` 加二进制 JPEG，未变化时返回 `F3|same`。旧接口 `plan hdframe` 继续返回 `F2|` 加 Base64 JPEG。维护时可对照接收端 `lessonpreview.h`、服务端 `relay.c` 和网页、Windows、Android 的回退逻辑。
- 白板监听使用 WASAPI 抓取电脑声音和教室麦克风。Android 在横屏预览工具栏提供「电脑声音」和「教室麦」两个开关，拉流播放位于 `CallActivity.java`。Windows 教师端的 WebView2 安装提示和 HTTPS 回退位于 `Media.cs`，运行时检查及应用内安装位于 `WebRtcView.cs`。
- 如已运行 `Linux/setup-nginx.sh`，Nginx 监听公网 HTTPS，ClassBoard 监听回环地址。服务端在线更新由 `classboard-auto-update.timer` 每 5 分钟触发。安装参数和验收步骤见 [README](README.md)。

### iOS 原生预览与通话

- `BoardApp.swift` 的 `BoardListening` 和 `BoardListeningControls` 同时用于教室「白板画面」和全屏 `BoardViewport`。音频轮询独立于视频帧，经教室 HTTPS 接口 `POST /b/{room}/api/plan` 请求 `audmon|<mask>`。位 1 选择 WASAPI 电脑声音，位 2 选择教室麦克风，掩码 3 由白板端混音。白板端实现见 `Windows-Receiver/source/audio_monitor.h`。
- 音频回复为 `A1|` 加 Base64 PCM，格式为 16 kHz、16 位小端单声道。iOS 约每 120 毫秒拉取一次，使用 AVAudioEngine 播放，缓冲不足时预留 250 毫秒，积压超过约 1.2 秒时清空旧音频。最后一路关闭、退出预览、切换教室或 App 退到后台时停止本机播放，并在在途请求结束后发送 `audmon|0`。当前白板协议的监听掩码按教室共享。
- 实时通话全屏与普通界面复用同一个 `NativeCall` 实例，WebRTC 和 HTTPS 都使用同一全屏布局。若视口仍为竖屏，全屏视图旋转 90 度，设备已经横屏时直接铺开。
- 真机验收请分别测试只开电脑声音、只开教室麦克风、同时开启、关闭最后一路和退到后台。再分别用 WebRTC 和 HTTPS 视频，确认竖持与横持 iPhone 均可进入横屏全屏，退出后音视频通话继续。
- GitHub Actions 仅在用户明确要求时触发。日常本地验证与 iPhone 真机验收分别记录。

## 直连和异地拖图

即时媒体续传需要更新 Windows 白板、Linux 中转和对应教师端。状态保存在白板进程内，切网时保留；重启白板或关闭教师端后需重新发送。定时及有效期队列仍使用原有投递协议。


局域网自动选路需要 Linux 服务端和 Windows 白板接收端先升级，随后升级 iOS 和 Windows 教师端。未发现白板时继续走学校服务。网页工作台通过 HTTPS 打开，当前白板局域网入口是 HTTP，因此学校网页保持中转。使用 Nginx 的部署还需要应用新版代理规则。联调应包含两个教室以及手机切网、撤权和旧版回退。

</details>
  - 本轮补充完成 4 项新需求：Android 控屏滚动按最近落点/可见视口指定目标窗口、远程输文字弹窗防键盘遮挡、Android 自适应桌面图标去白边、全端倒计时新增「取消」(`KC`) 且白板倒计时字体放大至屏高 `2/3`；全端 `v3.6.16` Release（[49983112726](https://github.com/morpheusyeh/ClassBoard/actions/runs/49983112726)）与 Android `versionCode 31` APK（[49983624642](https://github.com/morpheusyeh/ClassBoard/actions/runs/49983624642)）均已编译成功，待真机复测。
