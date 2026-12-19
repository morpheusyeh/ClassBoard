# 变更记录

## 未发布

- 补充移动端预览、Windows 白板编码与通话回退的中文注释。订正取帧耗时的统计范围、静止降频条件和直连权限说明，增加有效帧率及操控延迟的实测方法。本次仅更新文档与注释。

- Android 和 iOS 同网白板主预览按取帧及解码耗时调速，静止时降低频率。Windows 白板提高原画 JPEG 质量及 WebRTC 视频分辨率、桌面帧率目标。Android 直连输入回执丢失时不跨通道重发，通话网页仅可申请当前通话的麦克风。本地 Android 3.6.17（33）Debug APK、AAB、Lint、预览节奏测试、MinGW x64 白板编译和跨端回归通过。待 Xcode 编译与同网真机测量，未发布。

- **修复 Android「媒体」子页切换时底部操作栏按钮重复叠加（[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java)）**：将底部操作栏及其分隔线固定挂载到根布局，在 `renderMediaSubContent` / `renderClassSubContent` 原地切换子页前清空 `bottomActionBar.removeAllViews()` 并按按钮数同步显隐，消除 `图片 / 语音 / 文件` 来回切换后底部按钮越堆越多、被挤成单字省略号的问题。
- **集中清理 Android 全部 13 类 Lint 警告（安全、备份、无障碍、性能、图标、国际化与兼容性）**：
  - **P0 WebRTC 权限与来源校验（[CallActivity.java](Android/app/src/main/java/school/classboard/teacher/CallActivity.java)）**：严格比对通话页 `origin`（协议/主机/端口），禁止 WebView 跨源跳转与文件/内容访问；仅按当前通话与麦克风开关状态授权实际所需媒体资源（麦克风关闭时拒绝录音申请），并在结束通话或销毁页面时清理权限与 WebView 资源。
  - **P1 电池优化说明、数据备份排除与 12 处触摸手势无障碍**：[SettingsActivity.java](Android/app/src/main/java/school/classboard/teacher/SettingsActivity.java) 保留后台推送白名单能力并新增说明弹窗、已豁免检测与系统列表引导；[AndroidManifest.xml](Android/app/src/main/AndroidManifest.xml) 接入 [data_extraction_rules.xml](Android/app/src/main/res/xml/data_extraction_rules.xml) 与 [backup_rules.xml](Android/app/src/main/res/xml/backup_rules.xml) 明确排除登录令牌、配对凭据、缓存与离线 ASR 模型；[CallActivity.java](Android/app/src/main/java/school/classboard/teacher/CallActivity.java)、[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java)、[InboxActivity.java](Android/app/src/main/java/school/classboard/teacher/InboxActivity.java)、[PhotoAdjustActivity.java](Android/app/src/main/java/school/classboard/teacher/PhotoAdjustActivity.java) 与 [PhotoDrag.java](Android/app/src/main/java/school/classboard/teacher/PhotoDrag.java) 区分纯点击与拖动/双指缩放，仅在纯点击路径触发 `performClick()` 避免误触远程点击。
  - **P2 录音波形性能与通知/桌面图标**：[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java) 录音波形改为直接坐标绘制 `drawRoundRect`，消除 `onDraw` 内循环分配 `RectF`；新增纯白透明状态栏通知小图标（[ic_stat_classboard.xml](Android/app/src/main/res/drawable/ic_stat_classboard.xml)）替换 [InboxPushManager.java](Android/app/src/main/java/school/classboard/teacher/InboxPushManager.java) / [InboxPushService.java](Android/app/src/main/java/school/classboard/teacher/InboxPushService.java) 彩色图标；新增 Android 13+ 主题单色启动图标（[ic_launcher_monochrome.xml](Android/app/src/main/res/drawable/ic_launcher_monochrome.xml)）并接入 `mipmap-anydpi-v26`；将 `teacher_icon.png` 移至 `drawable-nodpi` 并删除未使用的 `teacher_icon_bg.xml`。
  - **P3 国际化、兼容性与打包配置**：25 处 `setText` 字符串拼接统一改为带占位符的 `String.format(Locale.getDefault(), ...)`；清理 8 处 `minSdk 24` 下冗余的 `SDK_INT >= 23` 判断；将 API 25 桌面快捷方式迁入 [xml-v25/teacher_shortcuts.xml](Android/app/src/main/res/xml-v25/teacher_shortcuts.xml)（`xml/teacher_shortcuts.xml` 保留空定义）；[build.gradle](Android/app/build.gradle) 增加 `bundle.language.enableSplit = false` 支持应用内动态语言切换（已构建并复查 Lint，待真机验收）。
- Android 修复录音、实时讲话和通话的麦克风权限异常处理，明确图片和音频的本地 URI 范围。本地 Debug 构建和 Lint 通过，已在 XT2201-2 覆盖安装。

## v3.6.17

- **修复 Android 端更换外观/语言设置后卡死（[SettingsActivity.java](Android/app/src/main/java/school/classboard/teacher/SettingsActivity.java)、[AppearanceActivity.java](Android/app/src/main/java/school/classboard/teacher/AppearanceActivity.java)、[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java)）**：
  - 将设置页外观与语言 `Spinner` 监听由计数跳过（`readyCount < 4` / `first`）改为与当前已保存值直接比对，避免初始化或布局重建时额外回调导致的无限 `recreate()` 卡死。
  - 增加重入保护并将 `recreate()` 延迟到主线程下一帧（避开下拉弹窗关闭与 `onActivityResult` 同步重建冲突），同时跨 `recreate()` 持久化 `RESULT_OK` 并在后台账号元数据未变化时避免中断下拉交互；对 `appearanceFont` 档位做范围钳制（Android 构建 33 已替换 Release 和学校下载中心 APK，待真机交互验收）。

- 学校 Linux 服务已运行 3.6.17，下载中心五项安装包 SHA-256 均与 GitHub Release 清单一致。

- 全端打包使用运行器预装的 Android 命令行工具，并在上传前验证 APK 签名。

本版增加即时免打扰、教师自助注册和教室管理，更新 Android 离线听写、iOS 操作栏和白板倒计时。请先升级学校服务端。跨端回归通过，设备联调另行记录。

- **全端免打扰模式支持「立即开启」（[storage.c](Linux/native/storage.c)、[BoardApp.swift](iOS/ClassBoard/Sources/BoardApp.swift)、[Localizable.strings](iOS/ClassBoard/Sources/en.lproj/Localizable.strings)、[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java)、[BoardSession.java](Android/app/src/main/java/school/classboard/teacher/BoardSession.java)、[Workspace.cs](Windows-Teacher/source/Workspace.cs)、[Linux/phone.html](Linux/phone.html)、[Windows-Receiver/source/phone.html](Windows-Receiver/source/phone.html)、[docs/protocol.md](docs/protocol.md)）**：
  - Linux 服务端 `quiet` 表自动增量迁移 `manual` 列；`POST /b/{room}/api/quiet` 新增 `now`（立即开启免打扰并保留已配每日时段）与 `now|0`（仅关即时免打扰），`0|0|0` 同时关闭即时免打扰与每日时段；空正文查询在即时开启时返回 `start|end|tz|1`、未开启时保持 3 段兼容旧端。
  - iOS、Android、Windows 教师端及两份网页 `phone.html` 均在「免打扰」区新增「立即开启」按钮并支持同时展示即时免打扰与每日时段状态（待各端编译与真机验收）。

- Android 离线听写在页面暂停时取消并丢弃迟到结果。串行执行识别和模型维护，增加模型加载验证、替换回滚与容量限制。Debug 编译、签名校验及目录回滚测试通过。

- Android 离线语音依赖校验与本地 Debug 编译通过，尚未验证 Release 和真机识别。

- iOS「白板画面」将监听与操控分组，紧凑横屏合并为一行，窄屏按可用宽度简化标签。Swift 源文件归属及差异检查通过，待 Xcode 和真机验证。

- **Android 应用内离线语音转文字（[OfflineAsrManager.java](Android/app/src/main/java/school/classboard/teacher/OfflineAsrManager.java)、[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java)、[InboxActivity.java](Android/app/src/main/java/school/classboard/teacher/InboxActivity.java)、[SettingsActivity.java](Android/app/src/main/java/school/classboard/teacher/SettingsActivity.java)、[build.gradle](Android/app/build.gradle)、[proguard-rules.pro](Android/app/proguard-rules.pro)）**：
  - 集成 `sherpa-onnx`（`v2.0.4` Android AAR，过滤 `arm64-v8a` / `armeabi-v7a` 并补充 R8 JNI 保留规则），替代依赖系统 `RecognizerIntent` / Google 语音服务的旧听写入口，覆盖文字通知、语音选班、桌面快捷方式、快捷回复与白板消息回复全部语音输入场景。
  - 首次使用时按需从学校服务器既有公开地址 `GET <origin>/downloads/asr`（`ClassBoard-ASR-Model.zip`）下载并安全解压至应用私有目录（兼容 SenseVoice 与 Paraformer，下载一次后全程离线可用），并在「设置 → 离线语音识别」提供模型状态查看、更新、纯局域网本机 ZIP 导入与删除清理；`.github/workflows/build-apk.yml` 与 `.github/workflows/package-all.yml` 同步在构建前拉取并校验 AAR 的 SHA-256（待 CI `assembleRelease` 编译与真机验收）。

- Android 和 Windows 教师端允许空教室账号登录后直接创建首班。Android 按学校、会话和教室编号核对管理权限，正式构建缺固定签名即停止。iOS 将学校会话迁入钥匙串，丢弃旧会话的延迟响应。本地 Android Debug、Windows Roslyn 编译和跨端回归通过，iOS 待 Xcode 验证。

- **服务端管理员登录防破解与反代真实 IP 限流修复（[Linux/native/routes.c](Linux/native/routes.c)、[Linux/native/main.c](Linux/native/main.c)、[docs/protocol.md](docs/protocol.md)）**：
  - 管理员登录（`POST /admin/login`）启用独立限流桶（单 IP 每 5 分钟最多 5 次）与全局连续失败指数退避锁定（连续失败达 5 次后锁定 60 秒并逐次翻倍，最高 30 分钟；锁定期内直接返回 `429 wait` 而不执行 PBKDF2，成功登录后清零）。
  - 扩展本地回环反代 `X-Real-IP` 信任判断至 `127.0.0.1`、`::1` 与 `::ffff:127.0.0.1`，确保 IPv6 反代场景下各登录与注册接口按真实来源 IP 独立限流。
- **Android 媒体与课堂子功能区局部切换动效（[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java)）**：将「媒体」页（「图片 / 语音 / 文件」）与「课堂」页（「播放设置 / 任务队列 / 课堂工具」）的三项切换均改为独立子容器（`mediaSubContainer` / `classSubContainer`）原地重建与局部定向滑入淡入动画，保持顶栏、状态条与三项切换按钮不动，不再触发整页重建与整页滑动。
- **全端（iOS / Android / Windows 教师端）控制端「账户管理」设置、教室服务端同步与登录/选班收口**：
  - **账户管理集成到「设置」**：iOS（[BoardApp.swift](iOS/ClassBoard/Sources/BoardApp.swift)、[Localizable.strings](iOS/ClassBoard/Sources/en.lproj/Localizable.strings)）、Android（[BoardApi.java](Android/app/src/main/java/school/classboard/teacher/BoardApi.java)、[SettingsActivity.java](Android/app/src/main/java/school/classboard/teacher/SettingsActivity.java)、[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java)、[BoardSession.java](Android/app/src/main/java/school/classboard/teacher/BoardSession.java)）与 Windows 教师端（[Teacher.cs](Windows-Teacher/source/Teacher.cs)、[Windows-Teacher/使用说明.txt](Windows-Teacher/使用说明.txt)）均在「设置」顶部新增「账户管理」，展示已登录教师账号与学校服务器地址并提供「退出登录」；集成「新增学校教室（编号 + 名称 + 白板密码，直连 `/account/create-room`）」与「添加局域网教室」入口；管理中的本人创建教室直接同步服务端重命名、重置白板登录密码与删除，局域网/非归属教室保留本机别名与移除。
  - **Windows 教师端顶部栏右上角布局修复**：将 `top` 在 `TableLayoutPanel` 中由 `DockStyle.Top` 改为 `DockStyle.Fill` 并将「退出账号」统一收拢至「设置 → 账户管理」，避免右上角按钮与状态标签拥挤溢出。
  - **保持选中班级与菜单精简**：进入/退出设置或增删改非当前教室时保持原有选中班级不变；登录教师账号后默认选中第一个班级并记住退出前选中的班级；iOS/Android 左上角菜单精简为管理中的班级列表、「教师管理台」（`/teacher`）与「设置」；未登录时直接显示登录界面（待原生/CI 编译与真机验收）。
- **Android 发布版 R8 深度混淆与防二次打包加固**：[build.gradle](Android/app/build.gradle) 新增 `release` 构建类型（关闭 `debuggable`、开启 `minifyEnabled` 与 `shrinkResources`，并在编译期通过 `ANDROID_CERT_SHA256` 注入固定签名证书指纹）；新增 [proguard-rules.pro](Android/app/proguard-rules.pro) 启用 `-repackageclasses 'o'`、`-overloadaggressively`、抹除源文件名与调试行号并清理调试日志；新增 [IntegrityGuard.java](Android/app/src/main/java/school/classboard/teacher/IntegrityGuard.java) 并在 [AppearanceActivity.java](Android/app/src/main/java/school/classboard/teacher/AppearanceActivity.java) 与 [BoardApi.java](Android/app/src/main/java/school/classboard/teacher/BoardApi.java) 接入发布版包名、防调试及签名证书 SHA-256 双重校验；[.github/workflows/build-apk.yml](.github/workflows/build-apk.yml) 与 [.github/workflows/package-all.yml](.github/workflows/package-all.yml) 同步切换为 `assembleRelease` 并自动提取固定签名证书 SHA-256 注入（沿用同一签名密钥，支持旧版覆盖升级；待 CI 编译与真机验收）。
- **教师自助注册、教师工作台名下教室管理与控制端移除管理后台入口**：
  - **Linux 服务端（[board.h](Linux/native/board.h)、[storage.c](Linux/native/storage.c)、[routes.c](Linux/native/routes.c)）**：`rooms` 表自动增量迁移新增 `owner` 归属列（兼容既有管理员教室）；新增 `POST /account/register`（支持教师自助注册并直签 30 天令牌，禁止占用 `admin` 或覆盖已有账号，接入 `login_slot` 限流与 PBKDF2 并发保护）；新增教师名下教室管理接口 `POST /account/owned-rooms`、`POST /account/create-room`、`POST /account/rename-room`、`POST /account/board-password`、`POST /account/delete-room`，严格校验归属权（仅允许管理自己创建的教室），创建教室时原子写入归属授权与白板登录密码，改密或删除同步撤销该教室白板会话。
  - **Web 教师工作台（[Linux/teacher.html](Linux/teacher.html)）**：登录表单新增「教师登录 / 注册教师账号」切换（含格式校验与确认密码）；登录后新增「注册与管理我的教室」面板（无教室时自动展开），支持注册新教室（教室编号、名称、白板登录密码）以及对名下教室执行改名、重置白板登录密码和二次确认删除。
  - **全控制端注册支持与入口收口**：iOS（[BoardApp.swift](iOS/ClassBoard/Sources/BoardApp.swift)、[Localizable.strings](iOS/ClassBoard/Sources/en.lproj/Localizable.strings)、[iOS/使用说明.txt](iOS/使用说明.txt)）、Android（[BoardApi.java](Android/app/src/main/java/school/classboard/teacher/BoardApi.java)、[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java)、[BoardSession.java](Android/app/src/main/java/school/classboard/teacher/BoardSession.java)）与 Windows 教师端（[Teacher.cs](Windows-Teacher/source/Teacher.cs)）均新增教师账号注册流程；所有控制端彻底移除服务器管理后台（`/admin`）入口，仅保留进入「教师管理台」（`/teacher`）的入口，并同步更新 [docs/protocol.md](docs/protocol.md)。
  - **构建修复与学校服务器上传**：修复 [BoardApi.java](Android/app/src/main/java/school/classboard/teacher/BoardApi.java) 注册异常处理引用 `ApiException` 为 `Failure`（`rawBody`）及 [tests/database-backup.py](tests/database-backup.py) `rooms` 表 4 列写入语法；已通过本机编译上传 Windows 白板轻量包（`552,276 B`，`sha256=258101673c61...`）、Windows 教师端完整包（`3,341,389 B`，`sha256=129443af0fce...`）及 `adb` 安装 Android 调试包；通过 Actions 编译并上传 Linux 服务端（[50364850093](https://github.com/morpheusyeh/ClassBoard/actions/runs/50364850093)，`3,928,321 B`，`sha256=c579d9d3b96c...`）与 iOS IPA（[50364860792](https://github.com/morpheusyeh/ClassBoard/actions/runs/50364860792)，`10,120,037 B`，`sha256=ed9b41d84730...`，通过 `tests/ios-ipa.py`），学校服务器下载中心四槽位均核对 `MATCH`（保留线上 CI 固定签名 Android APK 未覆盖）。
- **iOS/Android 全屏操控去重、全端倒计时默认收起与 Android 界面/按键动效**：
  - **全屏看白板移除重复折叠键**：iOS（[BoardPreview.swift](iOS/ClassBoard/Sources/BoardPreview.swift)）与 Android（[CallActivity.java](Android/app/src/main/java/school/classboard/teacher/CallActivity.java)）全屏横屏操控条直接平铺不重复的辅助键（iOS 补入「空格 / F5」，Android 补入「空格 / F5 / Tab / 退格」，内嵌条 [MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java) 同步补入「空格 / F5」），移除与屏幕已有按键重叠的折叠键盘面板 / 「更多键」弹窗入口。
  - **全端倒计时默认收起**：iOS（[BoardApp.swift](iOS/ClassBoard/Sources/BoardApp.swift) `DisclosureGroup`）、Android（[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java) 可折叠卡片头，英文词条同步补入 [BoardSession.java](Android/app/src/main/java/school/classboard/teacher/BoardSession.java)）、Windows 教师端（[Workspace.cs](Windows-Teacher/source/Workspace.cs) 折叠面板）及网页端（[Linux/phone.html](Linux/phone.html)、[Windows-Receiver/source/phone.html](Windows-Receiver/source/phone.html) 独立 `<details id="timerFold">` 并在展开时同步滚轮位置）默认收起倒计时滚轮区，仅在标题行显示当前时长，点击后展开。
  - **Android 界面动态效果与按键物理反馈**：[BoardAppearance.java](Android/app/src/main/java/school/classboard/teacher/BoardAppearance.java) 升级按钮按压物理效果（按下压缩下沉 + 轻触觉，抬起/滑出边界欠阻尼弹性回弹）并新增 0.20s 定向切页动画、布局展开/收起过渡与折叠箭头旋转；[AppearanceActivity.java](Android/app/src/main/java/school/classboard/teacher/AppearanceActivity.java) 统一接入应用内 Activity 滑动淡入淡出转场（新增 `res/anim/cb_slide_*.xml`）；[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java) 与 [CallActivity.java](Android/app/src/main/java/school/classboard/teacher/CallActivity.java) 接入主标签/子标签切换、通知条、内嵌/全屏操控栏与倒计时折叠动效（均适配系统「减少动态效果」设置）。已通过 `tests/ios-source-membership.py`、两份 `phone.html` JS 语法与 `.cjs` 回归测试；因受限沙箱环境无法加载本机 Gradle/Android SDK 缓存，Android APK 与 iOS IPA 待本机终端或 CI 编译验收。
- **全端倒计时支持自定义时长（1 秒至 24 小时，三列滚轮拨动）**：白板接收端（[countdown.h](Windows-Receiver/source/countdown.h)）将 `K<0|1><秒数>` 上限从 3600 秒扩展至 86400 秒（24 小时，使用 64 位毫秒计数防止溢出），满 1 小时按 `HH:MM:SS` 显示、不足 1 小时保持 `MM:SS` 显示（旧版白板仍兼容 ≤3600 秒，超过 1 小时需同步升级白板端）；[BoardApp.swift](iOS/ClassBoard/Sources/BoardApp.swift)（原生 `.wheel` 三列滚轮，同步更新 [Localizable.strings](iOS/ClassBoard/Sources/en.lproj/Localizable.strings)）、[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java)（原生 `NumberPicker` 三列滚轮并拦截外层滚动冲突，同步更新 [BoardSession.java](Android/app/src/main/java/school/classboard/teacher/BoardSession.java)）、[Workspace.cs](Windows-Teacher/source/Workspace.cs) / [TeacherPreferences.cs](Windows-Teacher/source/TeacherPreferences.cs)（三列鼠标滚轮/点击拨盘）、[Linux/phone.html](Linux/phone.html) 与 [Windows-Receiver/source/phone.html](Windows-Receiver/source/phone.html)（`scroll-snap` 三列滚轮）均支持「时 / 分 / 秒」滚轮拨动与常用快捷时长（含 1 小时、24 小时），自动校验 1–86400 秒范围并记住本机上次自定义时长。本地已通过 Windows 白板编译（MinGW-w64 `Windows-Receiver/source/build.py`）、Windows 教师端编译（Roslyn 4.11.0 + 原生 x64 自更新启动器）、Android 调试包编译（`gradle --no-daemon :app:assembleDebug`）及真机安装、网页脚本语法检查、`tests/web-preview.cjs`、`tests/inbox-poll.cjs`、`tests/playback-display.cjs` 与 `tests/ios-source-membership.py`；已将本机打包的 Windows 白板轻量包（`552,089 B`）与 Windows 教师端完整包（`3,339,906 B`）上传至学校服务器下载中心并核对 `/downloads/list` SHA-256 全部 `MATCH`（保留线上 CI 固定签名 Android APK 未覆盖）；iOS 已通过 [Actions 构建 50052026489](https://github.com/morpheusyeh/ClassBoard/actions/runs/50052026489) 编译并通过 `tests/ios-ipa.py` 校验（`3.6.16 (30)`，`10,117,429 B`，`sha256=fe32669e4ae5...`），已替换 [v3.6.16 Release](https://github.com/morpheusyeh/ClassBoard/releases/tag/v3.6.16) 中的 `ClassBoardTeacher-ios.ipa` 与 `SHA256SUMS.txt`，并已上传至学校服务器下载中心 `ios` 槽位核对 SHA-256 `MATCH`；Android 固定签名包与 Linux 服务端网页待 CI 构建后上传，各端待真机复测。
- Windows 白板 `814ddd3` 将倒计时字号上限从可用高度的 2/3 调到 2/5。`KC` 隐藏展示后直接返回，避免 `pop()` 再次显示全屏窗口。构建 `50005997130` 的白板轻量包（`549,305 B`，`sha256=71b6612f6835...`）已重新上传至学校服务器下载中心并核对 `MATCH`，待 Windows 真机验证。

## v3.6.16

- **学校服务器下载中心五端已上线**：已将 [v3.6.16](https://github.com/morpheusyeh/ClassBoard/releases/tag/v3.6.16) 全部五项受维护产物上传至学校服务器下载中心并核对 SHA-256 全部 `MATCH`：`server`（`3,919,121 B`）、`receiver` 轻量包（`549,304 B`，含 `14a267d` 倒计时取消后会重新显示遮罩的问题，构建 [49995864484](https://github.com/morpheusyeh/ClassBoard/actions/runs/49995864484)）、`teacher`（`3,338,364 B`）、`ios`（`10,103,643 B`）与 `android`（`839,316 B`，`versionCode 31`，构建 [49983624642](https://github.com/morpheusyeh/ClassBoard/actions/runs/49983624642)）；服务端 `/version` 已自动热更新切换至 `3.6.16`（原有 `asr` 与 `scriptable` 槽位保留），待各端真机复测。
- **iOS 原生端多窗口滚轮定位修复（[BoardPreview.swift](iOS/ClassBoard/Sources/BoardPreview.swift)、[BoardApp.swift](iOS/ClassBoard/Sources/BoardApp.swift)）**：修复白板打开多个窗口时点击「向上滚动 / 向下滚动」始终向屏幕正中 `(32768, 32768)` 发送滚轮事件、只能在固定窗口滚动的问题。改为由 `BoardInputChannel` 记录最近一次点击/拖拽落点与当前可见视口区域：落点仍在当前视口内时优先向该落点发送滚轮，尚未点击或已缩放平移离开旧落点时回退到当前可见画面中心。已同步补充 [tests/ios-control.py](tests/ios-control.py) 用例并通过 `python tests/ios-source-membership.py` 校验，且已通过 [Actions iOS 构建 49965035558](https://github.com/morpheusyeh/ClassBoard/actions/runs/49965035558)（待真机复测）。
- **Android 原生教师端恢复开发与真机体验修复（v3.6.15 / versionCode 31，对齐 iOS 全功能并新增安卓原生信息推送）**：
  - **本轮新增交互、图标与全端倒计时优化（versionCode 31，待提交推送并触发 Actions 编译复测）**：
    - **Android 指定窗口滚动与远程输文字防遮挡**：[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java) 与 [CallActivity.java](Android/app/src/main/java/school/classboard/teacher/CallActivity.java) 对齐 iOS，记录最近一次控屏点击/拖拽落点与当前可见视口区域，「向上滚动 / 向下滚动」优先作用于目标窗口；远程「输入文字」弹窗改用 `ScrollView` + `SOFT_INPUT_ADJUST_RESIZE` + 多行滚动输入，避免文字较多时键盘遮挡「发送」按钮。
    - **Android 桌面图标去白边**：新增 `mipmap-anydpi-v26/ic_launcher.xml`、`ic_launcher_round.xml` 等自适应图标资源并在 [AndroidManifest.xml](Android/app/src/main/AndroidManifest.xml) 启用 `android:icon="@mipmap/ic_launcher"` 与 `android:roundIcon="@mipmap/ic_launcher_round"`，去除系统裁剪导致的白圈。
    - **全端倒计时新增「取消」与白板大字号显示**：Windows 白板（[countdown.h](Windows-Receiver/source/countdown.h)、[board.c](Windows-Receiver/source/board.c)）新增 `KC` 取消倒计时指令，并在倒计时进行中将字体上限放宽至屏幕高度 `2/3` 单行自适应显示；[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java)、[BoardApp.swift](iOS/ClassBoard/Sources/BoardApp.swift)、[Workspace.cs](Windows-Teacher/source/Workspace.cs)、[Windows-Receiver/source/phone.html](Windows-Receiver/source/phone.html) 与 [Linux/phone.html](Linux/phone.html) 同步新增「取消倒计时」按钮（iOS 英文词条同步补入 [Localizable.strings](iOS/ClassBoard/Sources/en.lproj/Localizable.strings)）。
  - **后台切出收不到推送专项修复（versionCode 31，待提交推送并触发 Actions 编译复测）**：
    - 新增低功耗唤醒接收器 [InboxWakeReceiver.java](Android/app/src/main/java/school/classboard/teacher/InboxWakeReceiver.java)，并在 [InboxPushManager.java](Android/app/src/main/java/school/classboard/teacher/InboxPushManager.java) 实时模式下同时保底注册 `AlarmManager.setAndAllowWhileIdle`（60 秒周期）与 `JobScheduler`，防止切后台/锁屏/Doze 休眠后轮询停摆；同教室连续新消息发布前先清除旧通知并设置 `setOnlyAlertOnce(false)`，确保每条新消息均可重新触发横幅与提示音；通知权限检查补齐 `areNotificationsEnabled()`，后台服务通知渠道升级为 `IMPORTANCE_LOW`。
    - [MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java) 改为在 `onResume()`（前台态）提前拉起实时前台服务，`onStop()`（退后台态）仅刷新低功耗唤醒兜底，避免 Android 12+ 后台启动前台服务受限；[InboxPushService.java](Android/app/src/main/java/school/classboard/teacher/InboxPushService.java) 轮询时短暂持有部分唤醒锁并捕获 `startForeground` 异常，在 [AndroidManifest.xml](Android/app/src/main/AndroidManifest.xml) 补充 `WAKE_LOCK`、`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 与 `stopWithTask="false"`。
    - [SettingsActivity.java](Android/app/src/main/java/school/classboard/teacher/SettingsActivity.java) 在「信息推送」卡片展示电池优化状态、后台服务异常详情与一键「关闭省电/电池优化限制」入口，返回设置页时自动刷新状态。
  - **真机反馈 7 项修复（versionCode 30，已通过 [Actions APK 构建 49965030029](https://github.com/morpheusyeh/ClassBoard/actions/runs/49965030029)）**：
    - **固定签名覆盖安装**：配置仓库 Actions Secrets 固定 PKCS#12 签名密钥，[build.gradle](Android/app/build.gradle) 与 [build-apk.yml](.github/workflows/build-apk.yml) 在 CI 中复用固定证书签名并经 `apksigner` 校验（首次从旧临时调试包升级需卸载一次，此后可直接覆盖安装）。
    - **紧凑界面与控件比例**：收紧 [MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java) 顶部栏与教室状态条（去掉重复班级大标题，状态与快捷按钮压缩为紧凑两行），同步调优主界面、白板画面、设置（[SettingsActivity.java](Android/app/src/main/java/school/classboard/teacher/SettingsActivity.java)）、消息中心（[InboxActivity.java](Android/app/src/main/java/school/classboard/teacher/InboxActivity.java)）、图片调整（[PhotoAdjustActivity.java](Android/app/src/main/java/school/classboard/teacher/PhotoAdjustActivity.java)）及通话页的卡片间距、按钮高度与字号。
    - **白板画面原地切换与双指缩放平移**：[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java) 中切换「操控白板」「左键/双击/右键」「原画/高清」「暂停/继续」改为原地更新控件状态，不再重建整页或中断画面与音频监听；预览区主动拦截外层 `ScrollView` 触摸，修复浏览与远程操控下的双指缩放和单/双指平移（[CallActivity.java](Android/app/src/main/java/school/classboard/teacher/CallActivity.java) 同步补齐浏览态双指平移）。
    - **信息推送内外弹窗修复**：[InboxPushManager.java](Android/app/src/main/java/school/classboard/teacher/InboxPushManager.java) 与 [InboxPushService.java](Android/app/src/main/java/school/classboard/teacher/InboxPushService.java) 升级高优先级消息通知渠道（含铃声、震动、锁屏可见与 `PRIORITY_HIGH`/`CATEGORY_MESSAGE`），登录后立即后台初始化收件游标，无系统通知权限时不提前推进游标，并在设置页展示最近检查时间与服务状态；[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java) 解除 `hasWindowFocus()` 阻塞并在获焦时立即轮询，确保应用内弹窗稳定触发。
    - **视频通话横屏视野优化**：[CallActivity.java](Android/app/src/main/java/school/classboard/teacher/CallActivity.java) 在横屏下将底部线路/麦克风/静音/通话按钮合并为紧凑单行并响应 `onConfigurationChanged`，同时支持点击视频画面或点「隐藏」按钮收起全部工具栏。
  - **多来源连接与外观重构**：新增 [BoardSession.java](Android/app/src/main/java/school/classboard/teacher/BoardSession.java)、[BoardAppearance.java](Android/app/src/main/java/school/classboard/teacher/BoardAppearance.java)、[QrScannerActivity.java](Android/app/src/main/java/school/classboard/teacher/QrScannerActivity.java) 与 [SettingsActivity.java](Android/app/src/main/java/school/classboard/teacher/SettingsActivity.java)，支持学校 HTTPS（含 `/b/<room>` 深链）与局域网 HTTP `:18765` / Tailscale 混合管理、扫码配对（兼容 `?pin=` 与 `#pin`）、本机别名/移除、中英文切换、4 套界面色系与 4 种正文色调、主题/字号及服务端与白板端在线版本查询。
  - **协议与全功能对齐 iOS**：重写 [BoardApi.java](Android/app/src/main/java/school/classboard/teacher/BoardApi.java)、[MainActivity.java](Android/app/src/main/java/school/classboard/teacher/MainActivity.java)、[CallActivity.java](Android/app/src/main/java/school/classboard/teacher/CallActivity.java) 并新增 [InboxActivity.java](Android/app/src/main/java/school/classboard/teacher/InboxActivity.java)、[PhotoAdjustActivity.java](Android/app/src/main/java/school/classboard/teacher/PhotoAdjustActivity.java)、[LiveSpeechSession.java](Android/app/src/main/java/school/classboard/teacher/LiveSpeechSession.java)，覆盖同网 HMAC-SHA256 签名直连（`lan1`）、`hdframe5/hdframe4` 差分预览与单指操控/双指缩放并存、双路音频监听、单向实时讲话（`scene B0/C/E`）、图片旋转/9 图拼图/白板调整、120 秒录音/10 分钟本地音频/配图讲解、大文件分块投递与 `fileinfo` 保存回执、8 类定时任务队列与重排、详细播放记录分页与清除、倒计时/免打扰/音频诊断、白板消息中心双向对话与原图缩放保存、分享接收与桌面快捷方式。
  - **Android 原生信息推送**：新增 [InboxPushManager.java](Android/app/src/main/java/school/classboard/teacher/InboxPushManager.java)、[InboxPushService.java](Android/app/src/main/java/school/classboard/teacher/InboxPushService.java)、[InboxPollJobService.java](Android/app/src/main/java/school/classboard/teacher/InboxPollJobService.java) 与 [BootReceiver.java](Android/app/src/main/java/school/classboard/teacher/BootReceiver.java)，支持实时前台服务（12 秒轮询 `/account/inbox-heads`）与省电定时（15 分钟 `JobScheduler`）双模式、开机自恢复、与前台弹窗共用同步锁与游标、点击通知直达对应班级对话及测试推送。
  - **验证情况**：初版（versionCode 29，构建 [49706965745](https://github.com/morpheusyeh/ClassBoard/actions/runs/49706965745)）、7 项修复版（versionCode 30，构建 [49965030029](https://github.com/morpheusyeh/ClassBoard/actions/runs/49965030029)）及本轮后台推送加固与交互优化版（`v3.6.16` / `versionCode 31`，构建 [49983624642](https://github.com/morpheusyeh/ClassBoard/actions/runs/49983624642)）均已通过 Actions 编译；全端 `v3.6.16` 已通过 [package-all.yml 49983112726](https://github.com/morpheusyeh/ClassBoard/actions/runs/49983112726) 编译并发布 Release，待真机复测。
- 控制端体验与跨端回执改进（待定向构建及真机验收）：
  - **网页「关于」修复与三端在线状态**：修复网页教师端（[teacher.html](Linux/teacher.html)）`refreshAboutDialog` 从无 `value` 属性的复选框取值导致白板版本查询失败的问题；网页、Windows 教师端（[Teacher.cs](Windows-Teacher/source/Teacher.cs)）与 iOS 原生端（[BoardApp.swift](iOS/ClassBoard/Sources/BoardApp.swift)）在「关于」中同时展示服务端与当前教室白板端的在线/离线状态及版本号（旧服务端自动回退 `status` 判定在线）。
  - **文件保存结果自动回执**：Windows 白板（[cloud_files.h](Windows-Receiver/source/cloud_files.h)、[local_files.h](Windows-Receiver/source/local_files.h)、[server.h](Windows-Receiver/source/server.h)）与 Linux 服务端（[files.c](Linux/native/files.c)）扩展 `fileack` 详情与 `fileinfo` 接口（兼容旧版回退）；iOS（[MediaPanel.swift](iOS/ClassBoard/Sources/MediaPanel.swift)）、Windows 教师端（[FileDelivery.cs](Windows-Teacher/source/FileDelivery.cs)）与网页教师端上传完成后自动轮询并反馈「已保存到白板：下载\\<文件名>」或具体失败原因（磁盘不足 / 权限受限 / 文件名无效 / 写入错误）。
  - **iOS 相册闪退修复**：将文件发送页（[MediaPanel.swift](iOS/ClassBoard/Sources/MediaPanel.swift)）改为 `PhotosPicker` 原生行内直接呈现，避免 `Form` 中多弹窗修饰符重叠导致相册首次弹出即收回的问题。
  - **iOS「看视频」页面重排**：将通话模式与画面通道选项移至视频画面下方并改为顶部对齐（[LiveCall.swift](iOS/ClassBoard/Sources/LiveCall.swift)），视频上方仅保留白板端信息，使画面上移更易观看。
  - **iOS「看白板」控制键优化**：将操控条分段中的「拖拽」替换为即点即滚的「向下滚动」按钮（左键单指拖动仍支持拖拽）；横屏进入操控模式时直接在底部操控条展开向上/向下滚动、上一页/下一页、回车、Esc、输入文字与键盘按钮（[BoardPreview.swift](iOS/ClassBoard/Sources/BoardPreview.swift)）。
- 以上未发布改动已通过 Actions 定向构建（白板 [49354666033](https://github.com/morpheusyeh/ClassBoard/actions/runs/49354666033)、教师端 [49356906060](https://github.com/morpheusyeh/ClassBoard/actions/runs/49356906060)、服务端 [49447193149](https://github.com/morpheusyeh/ClassBoard/actions/runs/49447193149)、iOS [49447197042](https://github.com/morpheusyeh/ClassBoard/actions/runs/49447197042)），全部四端受维护产物已上传学校服务器下载中心并核对 SHA-256 `MATCH`（`server` `3,917,560 B`、`receiver` `548,484 B`、`teacher` `3,336,425 B`、`ios` `10,084,994 B`），待各端实机验收。
- 服务器下载中心新增**新版本上架时间**展示（[release.h](Linux/native/release.h)、[downloads.html](Linux/downloads.html)）：`/downloads/list` 新增每个槽位文件的最近上架时间戳 `updated`（Unix 秒），下载卡片按浏览器本地时区显示 `上架时间：YYYY-MM-DD HH:MM`。
- 控制端（Windows 教师端、iOS 原生端、网页教师端）在「关于」页面支持展示**控制端版本、服务端版本与当前教室白板端版本**：
  - Windows 白板端在云端轮询头附带 `X-Board-Version`（[cloud.h](Windows-Receiver/source/cloud.h)），局域网模式新增 `GET /version` 与鉴权 `POST /api/boardversion`（[server.h](Windows-Receiver/source/server.h)）。
  - Linux 服务端解析并按教室缓存 `X-Board-Version`（[board.h](Linux/native/board.h)、[main.c](Linux/native/main.c)、[relay.c](Linux/native/relay.c)），提供鉴权 `POST /b/<id>/api/boardversion`（在线返回版本号，旧版返回 `unknown`，离线返回 `offline`）。
  - Windows 教师端新增独立**「设置」**页面（[Teacher.cs](Windows-Teacher/source/Teacher.cs)、[Workspace.cs](Windows-Teacher/source/Workspace.cs)、[Appearance.cs](Windows-Teacher/source/Appearance.cs)），集中提供界面皮肤（跟随系统 / 浅色 / 夜间）、界面字号（标准 / 大 / 更大 / 特大）、菜单字号及「关于课堂白板」版本查询与更新入口。
  - iOS 原生端（[BoardApp.swift](iOS/ClassBoard/Sources/BoardApp.swift)）与网页教师端（[teacher.html](Linux/teacher.html)）同步在「关于」中展示服务端与白板端版本并支持手动刷新。待 Windows / iOS 实机验收。

## v3.6.15

### 同版本白板附件更新（构建 49343850624）

- 已通过 [Actions 白板构建 49343850624](https://github.com/morpheusyeh/ClassBoard/actions/runs/49343850624)（`target=receiver`，含 `tests/regression.sh`）与 [附件替换 49344344708](https://github.com/morpheusyeh/ClassBoard/actions/runs/49344344708)，替换 [v3.6.15](https://github.com/morpheusyeh/ClassBoard/releases/tag/v3.6.15) 中的 Windows 白板完整版、轻量版与 `SHA256SUMS.txt`（五包摘要一致，源码 `4747eac`），并将新版白板轻量包（`548,237 B`）上传至学校服务器下载中心核对 `MATCH`。
- Windows 白板端新增可选 **LocalSystem 模式**（[system_service.h](Windows-Receiver/source/system_service.h)、[remote_input.h](Windows-Receiver/source/remote_input.h)、[lessonpreview.h](Windows-Receiver/source/lessonpreview.h)、[EnableSystemMode.cmd](Windows-Receiver/EnableSystemMode.cmd)、[DisableSystemMode.cmd](Windows-Receiver/DisableSystemMode.cmd)），支持远程查看与操控 **Windows 锁屏界面（Winlogon 安全桌面）**、UAC 弹窗及管理员权限窗口（如希沃管家等）：
  - 主程序 `ClassBoard.exe` 保持原普通用户身份运行，不改变教室账号 DPAPI 凭据、下载目录和托盘；管理员右键运行 `EnableSystemMode.cmd` 注册 `ClassBoardInputService`（运行独立副本 `ClassBoardSystem.exe`，不阻塞 `ClassBoard.exe` 自动更新）。
  - 服务在当前活动控制台会话拉起 `SYSTEM` 助手进程，经本机命名管道 `\\.\pipe\ClassBoardSystemInput` 仅放行同目录 `ClassBoard.exe` 的请求，自动切换至活动输入桌面（`Default` / `Winlogon`）执行键鼠注入及锁屏画面采集；未启用时透明回退普通模式。待 Windows 实机验收。

### 同版本白板附件更新（构建 49322286865）

- 已通过 [Actions 白板构建 49322286865](https://github.com/morpheusyeh/ClassBoard/actions/runs/49322286865)（含 `tests/regression.sh`）与 [附件替换 49323431003](https://github.com/morpheusyeh/ClassBoard/actions/runs/49323431003)，替换 [v3.6.15](https://github.com/morpheusyeh/ClassBoard/releases/tag/v3.6.15) 中的 Windows 白板完整版、轻量版与 `SHA256SUMS.txt`（五包摘要一致，源码 `288a2e6`），并将新版白板轻量包（`543,483 B`）上传至学校服务器下载中心核对 `MATCH`。
- 修复 Windows 白板端远程鼠标点击偶发无响应（回执显示「白板已确认」但桌面未触发右键/单击/双击）的问题（[remote_input.h](Windows-Receiver/source/remote_input.h)）：改用 `SetCursorPos` 唤醒触摸屏隐藏光标并精确定位，随后分步发送带 `MOUSEEVENTF_MOVE|MOUSEEVENTF_ABSOLUTE` 的移动、按下与抬起事件（保留短间隔避免 0 ms 批量注入被桌面/触摸驱动/双击判定忽略），并核对光标实际落点以避免被 UIPI 或安全防护静默拦截时误报确认。待实机验证。

### 首次发布记录

[GitHub Actions](https://github.com/morpheusyeh/ClassBoard/actions/runs/49292141619) 回归、四端构建和验包全部通过。[v3.6.15](https://github.com/morpheusyeh/ClassBoard/releases/tag/v3.6.15) 已发布，源码 `2f09e2f`，iOS 构建号 29。已核对五个包的 GitHub SHA-256 摘要与发行清单一致，四项受维护产物（Linux 服务端、Windows 白板轻量包、Windows 教师端、iOS IPA）已上传学校服务器下载中心且 SHA-256 全部匹配（槽位均显示 `ver=3.6.15`，上传后即时查询 `/version` 为 `3.6.14`，待服务端自动更新切换）。

- Windows 白板摄像头按实测帧率降档，修复双通道并发打开时误判不可用的问题。WebRTC 摄像头目标提升到 30 fps，HTTPS 分档提速，iOS 同步调整取帧间隔。
- iOS 视频通话增加手动选择通道、居中布局与右滑返回。白板消息支持右滑，底栏可滑动切换。发送文件支持整行点击和发送前确认。Linux 回归、Swift 解析与本机 H.264 解码通过，待真机验收。
- iOS 内嵌与全屏「看白板」支持操控时双指缩放、平移和单指点击。操控与取帧使用独立连接池，超时后释放队列。白板确认及拒绝原因独立显示，收起工具栏或监听声音时仍可见。

## v3.6.14

### 同版本附件更新

[全端编译](https://github.com/morpheusyeh/ClassBoard/actions/runs/49250889627)和[附件替换](https://github.com/morpheusyeh/ClassBoard/actions/runs/49251597393)通过。五个程序包的 SHA-256 与清单一致。版本仍为 v3.6.14，iOS 构建号 28。Git 标签保留首次发布的源码；替换后的四项受维护产物（Linux 服务端、Windows 白板轻量包、Windows 教师端、iOS IPA）已上传学校服务器下载中心并核对 SHA-256 全部匹配，学校服务端运行版本为 `3.6.14`（仍待实机验收）。

- iOS 和 Windows 教师端操控时优先使用有效直连，缺少缓存时直接使用学校通道。缩短交互超时，白板移出授权锁内的大块摘要计算。Windows 教师端重新取得画面后恢复同班级的操控选择，iOS 取消旧输入队列，网页端短时断线后重新获取整帧。

- Windows 白板局域网 HTTP/1.1 支持短时连接复用、合并短响应及上传前的 `100 Continue` 应答。点击「隐藏托盘图标」立即隐藏，恢复管理窗口与退出仍受教师密码保护。

### 首次发布记录

- 已核对 [v3.6.14 正式附件](https://github.com/morpheusyeh/ClassBoard/releases/tag/v3.6.14)（5 包 SHA-256 全部匹配，iOS IPA `3.6.14 (28)` 通过 `tests/ios-ipa.py` 校验），并将四项受维护产物（Linux 服务端、Windows 白板轻量包、Windows 教师端、iOS IPA）上传至学校服务器下载中心且 SHA-256 全部匹配，学校服务端已自动热更新至 `3.6.14`（仍待各端真机验收）。

### 本版重点

- 看白板时可只传输变化区域，显示当前取帧耗时和平滑均值。实时通话尝试 H.264 硬件编码，失败时退回软件编码。
- 优化多班级收件、对话分页、语音输入和断线恢复。白板保留手动升级入口，增加启动失败回滚。
- Linux 服务端增加在线备份、停服恢复和资源监测。请先备份数据库，再依次更新服务端、白板与教师端。
- iOS 版本为 3.6.14（28）。显卡硬编、实体设备断电恢复及 iPhone 和 Windows 实机联调仍待验证。

### 开发与测试记录

- 白板高清预览增加局部 JPEG、整帧恢复和跨端合成。iOS、Windows 教师端与网页显示当前及平滑取帧耗时。Windows 白板通话增加 H.264 硬件编码尝试和软件回退。
- 拆分 iOS 音频、视频、通话、媒体、外观和预览模块，修正 8 kHz 输入采样边界。补充 Xcode 源文件检查、局部帧、浏览器、WebRTC、并发轮询和大文件测试。

- Linux 新增在线数据库备份、停服恢复、恢复前救援快照和维护锁。三端显示取帧耗时，iOS 与网页端调整轮询等待时间。Linux 本地回归及百班十万条短消息测试通过，原生端仅做语法解析。

- Windows 白板保留主窗口和托盘手动更新。新增启动就绪检查、早退回滚和按包暂停自动重试。Linux 管理后台新增运行时间、进程平均 CPU、常驻内存与磁盘告警。Linux 编译、本地模拟回归及白板交叉编译通过，Windows 实机更新待验。

- iOS 将连接、语言与钥匙串迁至 BoardSession.swift，隔离会话通知游标并按需展开对话。网页教师端按班读取首页，Windows 教师端分批并发补收，Bark 按教师分组投递。
- Windows 白板增加归档结算重试、清理中断恢复、高清编码质量调节和更新空间预检。Linux 管理后台增加运行状态。本地回归和白板交叉编译通过，iOS 与 Windows 教师端待原生构建。

- 修复 iOS、Windows 教师端和网页端自动同步时旧会话回写班级的问题，移除 iOS 同步中未定义的 `active` 引用。Linux 白板更新摘要独立加锁，Windows 白板读取预览像素前刷新 GDI。会话切换、摘要锁及传输回归通过，原生设备验收见[验证记录](docs/verification.md)。

- 白板端支持服务端推送新更新后自动静默更新并重启，完整保留原有设置与窗口状态：
  - **Linux 服务端**（[board.h](Linux/native/board.h)、[release.h](Linux/native/release.h)、[relay.c](Linux/native/relay.c)）：内存缓存当前白板更新包 SHA-256（管理员上传发布新白板包时立即刷新），并在 `/b/{room}/board/poll` 的 200/204 响应头附带 `X-Board-Release: <64-hex>`（首次加载后从内存读取，旧版白板自动忽略）。
  - **Windows 白板接收端**（[cloud.h](Windows-Receiver/source/cloud.h)、[receiver_update.h](Windows-Receiver/source/receiver_update.h)、[board.c](Windows-Receiver/source/board.c)）：收到与本地 `ClassBoard-update.sha256` 不同的 `X-Board-Release` 后无需等待 24 小时，白板一进入空闲状态（无展示、无播报、无通话、无下载）即自动静默下载校验、仅替换变更文件并重启，完整保留服务器账号、教师管理密码、音色/语速、定时任务、待发消息、语音与 ASR 模型；重启时按更新前主窗口可见状态自动选择 `--reconnect`（恢复主窗）或 `--autostart`（保持托盘/隐藏锁定）。
  - 已通过 Linux 服务端编译与 Windows 白板 x64 交叉编译（均 0 警告）；待服务器升级与 Windows 白板实机联调验收。
- 跨端优化网络传输效率与非必要资源占用（保持协议 100% 兼容）：
  - **Linux 服务端**（[main.c](Linux/native/main.c)）：合并 ≤ 16 KiB 的 HTTP 响应头与正文为单次 `SSL_write` 写出，减少 `TCP_NODELAY` 下的 TLS 记录帧与 TCP 小包数量；并发连接未紧张（`< 256`）时将 `Keep-Alive` 空闲超时从 `10s` 动态延长至 `30s`，覆盖控制端 5–15 秒级轮询并减少重复 TLS 握手。
  - **Windows 白板接收端**（[lessonpreview.h](Windows-Receiver/source/lessonpreview.h)、[cloud.h](Windows-Receiver/source/cloud.h)）：预览抓屏改用 `CreateDIBSection` 并在编码前对缩放像素做快速哈希比对，静止画面命中上次哈希时直接返回 `F3|same`、完全跳过 GDI+ JPEG 编码；云端工作线程复用单块 2 MiB 回执缓冲（避免每条指令/预览帧反复分配释放），断线重连改为 `3s → 6s → 12s → 20s` 指数退避。
  - **Windows 教师端**（[Desktop.cs](Windows-Teacher/source/Desktop.cs)）：桌面实时预览与内嵌预览在连续收到 `F3|same` 静止帧且未操控时自动放宽拉帧间隔（`650/700ms → 1000ms → 1400ms`），并在窗口最小化时暂停拉帧，画面变化或恢复窗口立即切回全速。
  - **网页教师端与 iOS 原生端**（[teacher.html](Linux/teacher.html)、[BoardApp.swift](iOS/ClassBoard/Sources/BoardApp.swift)）：看白板画面静止帧平滑退避（网页 `650ms → 1000ms → 1400ms`，iOS `450ms → 750ms → 1200ms`），变化或操控时立即恢复全速。
  - 已通过 Linux 服务端编译、Windows 白板 x64 交叉编译、Windows 教师端 `.NET 4.8` 编译（均 0 警告）及 [inbox-poll.cjs](tests/inbox-poll.cjs)、[web-preview.cjs](tests/web-preview.cjs) 回归；待 macOS Xcode 构建及实机验收。
- 控制端自动同步网页后台新添加并授权的班级（无需退出重新登录或手动刷新）：
  - 复用前台已有 `/account/inbox-heads` 轮询（无变化时不增加额外请求），一旦检测到当前账号新增授权教室，自动调用 `/account/rooms` 增量拉取并加入可控班级列表：
    - **iOS 原生端**（[BoardApp.swift](iOS/ClassBoard/Sources/BoardApp.swift)）：`BoardController` 新增 `hasNewAuthorizedRooms` / `syncNewAuthorizedRooms` / `syncAllAuthorizedRooms`，回到前台及前台轮询时自动增量追加新班级并持久化（保留本地已手动移除的班级与当前选中班级）。
    - **Windows 教师端**（[Teacher.cs](Windows-Teacher/source/Teacher.cs)、[Connections.cs](Windows-Teacher/source/Connections.cs)）：`PollInbox()` 检测到新教室后调用 `SyncNewRooms()` 增量追加到下拉框与群发列表，不清空当前选项、不中断画面预览或声音监听。
    - **网页教师端**（[teacher.html](Linux/teacher.html)）：`pollInbox()` 检测到新教室且非忙碌状态时自动调用 `load()` 刷新教室列表、文件发送下拉框与在线状态，并保留现有勾选状态。
  - 已通过 Windows 教师端 `.NET 4.8` 编译（0 警告）与 [inbox-poll.cjs](tests/inbox-poll.cjs) 新增教室自动同步回归测试；待 macOS Xcode 构建及三端真机验收。
- 修复与调整 Windows 白板端七项使用问题：
  - **点击任务栏/状态栏图标不关闭窗口、点击托盘图标直接输入密码**：[board.c](Windows-Receiver/source/board.c) 改为仅 `WM_CLOSE`（点击关闭按钮）才收起到托盘，点击状态栏/任务栏图标或最小化不再关闭到托盘；[traylock.h](Windows-Receiver/source/traylock.h) 新增 `focus_lock_dialog()`（结合 `AttachThreadInput`、`DS_SETFOREGROUND` 与置前激活），点击托盘图标弹出密码框后直接将光标聚焦到密码输入框，无需再手动点击弹窗即可输入。
  - **输入初始密码后弹出主程序窗口**：在 [traylock.h](Windows-Receiver/source/traylock.h)、[tray.h](Windows-Receiver/source/tray.h)、[board_login.h](Windows-Receiver/source/board_login.h) 与 [board.c](Windows-Receiver/source/board.c) 修复首次设置初始教师管理密码（及 `SET_PASSWORD`）与白板账号登录（`--reconnect` 重启）后的窗口恢复与前台置顶逻辑，模态框关闭前先显示主窗并通过短置顶/取消置顶与 `BringWindowToTop` 确保主程序窗口稳定弹出到最前（不绕过已隐藏锁定的托盘状态）。
  - **精简系统 Microsoft 音色**：在 [speech.h](Windows-Receiver/source/speech.h) 过滤系统 SAPI/OneCore 音色，Microsoft 系列仅保留 `Huihui Desktop`（自带离线语音包与其他非微软音色保持不变，本机下拉框与各控制端远端音色列表同步生效）。
  - **播报音色下拉框鼠标滚轮/滚动条失效**：为 [board.c](Windows-Receiver/source/board.c) 中 `voiceBox`（及 `rateBox`）`COMBOBOX` 补齐 `WS_VSCROLL`（`0x50210003`）并加高下拉区至 `280 dp`，支持滚动条拖动与鼠标滚轮滑动选择音色。
  - **登录窗口键盘 Tab 切换**：在 [board_login.h](Windows-Receiver/source/board_login.h) 与 [board.c](Windows-Receiver/source/board.c) 接入 `IsDialogMessageW`（`login_keyboard`），支持 `Tab` / `Shift+Tab` 切换输入框、`Enter` 提交与 `Esc` 关闭。
  - **实时通话服务启动失败**：改进 [StartCall.cmd](Windows-Receiver/StartCall.cmd)，改为自动探测本机 Python 3.9–3.13（不再写死 `py -3.12`）、自动清理重建损坏的 `.call-env`、pip 安装失败自动回退清华镜像、`aiortc` 改为仅装预编译 wheel 且失败不阻断（`ClassBoardCall.py` 自动回退 HTTPS 双通道），并将排障日志写入同目录 `call-start.log`。
  - 已通过 Windows 白板 x64 交叉编译（0 警告）；待 Windows 实机验收。
- 控制端「白板消息」班级列表按最新收到的白板来信时间降序置顶（覆盖 iOS 原生端 `NativeInbox`、Windows 教师端 `InboxConversation.cs` 与网页教师端 `Linux/teacher.html`），无来信班级保持原有授权顺序排在后面。已通过 Windows 教师端 `.NET 4.8` 编译、`tests/inbox-poll.cjs` 及双班级排序模拟测试；待 macOS Xcode 构建及真机验收。
- 修复视频通话多个场景下麦克风不可用的问题：
  - **iOS 视频通话**：修复从媒体播放模式切换开启麦克风时 `AVAudioEngine` 已先启动导致 `inputNode` 返回 `0 Hz` / 无法采集的问题（改为先停止/延迟启动引擎、挂载输入 tap 后再启动），同时支持 8 kHz 蓝牙 HFP 麦克风重采样。
  - **Windows 教师端内置 WebRTC 视频通话**：将外层工具栏「开启教师端麦克风」复选框通过 `window.setNativeMic` 实时同步到内嵌 WebView2 通话页，解决全屏铺满画面时勾选外层麦克风无效的问题。
  - **网页端与内嵌页 WebRTC 回退 HTTPS**：修复 `Linux/call.html` 的 `enableMic` 在已有麦克风流时直接返回导致 WebRTC 降级回 HTTPS 后未挂载 `AudioWorkletNode`、麦克风静音的问题。
  - 已通过 Windows 教师端 .NET 4.8 编译与 `Linux/call.html` 脚本语法检查；待 macOS Xcode 构建及各端真机验收。
- 为 Linux 服务端、网页端、Windows 白板与教师端、iOS 原生端及构建和测试脚本补充注释，增加跨端源码索引。原有代码行保持不变。Linux 编译、白板交叉编译及消息、播放历史、媒体和传输回归通过。
- 已通过 [Actions 四端构建 49131200741](https://github.com/morpheusyeh/ClassBoard/actions/runs/49131200741)（提交 `7102710`，`publish_release=false`）及 `tests/ios-ipa.py` 验包，四项受维护产物已上传学校服务器下载中心并完成 SHA-256 校验，学校服务端已自动热更新至 `3.6.13`（仍待各端真机验收）。
- iOS 原生端支持从系统「分享 / 打开方式」直接选择「课堂白板」接收照片、音频与任意文件（[Info.plist](iOS/ClassBoard/Sources/Info.plist) 注册 `CFBundleDocumentTypes` 与 `LSSupportsOpeningDocumentsInPlace=false`，不额外占用免费 Apple ID 的 App ID 配额）：图片自动导入「媒体 → 图片」（可旋转后发送），音频导入「媒体 → 语音」（可试听或发送），其他文件暂存到「媒体 → 文件」待确认教室后发送。
- 支持待发图片本地旋转与远程控制白板旋转图片：
  - 协议与服务端：[Linux/native/relay.c](Linux/native/relay.c) 将 `scene` 单字节 `L`（左旋 90°）、`R`（右旋 90°）纳入图片调整命令（支持与实时讲话并发排队）；Windows 白板接收端（`scene.h`、`photo_render.h`）调用 GDI+ 旋转当前展示图片并居中刷新，不递增展示版本。
  - 控制端拍照/选图后发送前旋转：iOS 原生端「图片」预览区、Windows 教师端「图片展示」页、网页控制端（`Linux/phone.html` 与白板内置 `phone.html`）均新增「左旋 / 右旋」按钮，旋转后再发送或加入并排展示组。
  - 远程控制白板旋转：iOS「调整白板图片」、Windows 教师端「左旋白板 / 右旋白板」、网页控制端「左旋白板图片 / 右旋白板图片」均接入 `L` / `R` 指令。
- iOS 原生端新增「后台刷新与本地通知」（`BGAppRefreshTask` + `UNUserNotificationCenter`，**默认关闭**，可在「设置 → 通知」按需开启）：开启后进入后台由 iOS 定期拉取学校账号授权教室的 `/account/inbox-heads` 与白板消息并弹出本地系统通知（点击直达「白板消息」），同时将钥匙串教室令牌的访问级别调整为 `AfterFirstUnlockThisDeviceOnly` 以支持锁屏后台读取；「设置 → 通知」保留「Bark 通知」供秒级实时推送。
- 已核对 [v3.6.13 正式附件](https://github.com/morpheusyeh/ClassBoard/releases/tag/v3.6.13)。[构建 49047400517](https://github.com/morpheusyeh/ClassBoard/actions/runs/49047400517) 对应提交 `661e42e`。五包 SHA-256 均匹配，白板两包主程序相同，IPA 3.6.13（27）名称、标识与 arm64 架构通过检查。尚未实机验收。

## v3.6.13

建议先备份并升级 Linux 服务端，再更新 Windows 白板与教师端和 iOS。旧版已自动淘汰的内容无法恢复。

- iOS、Windows 教师端和网页刷新播放记录时最多显示 30 条。点底部「…」继续追加，点「收起」返回首批记录。网页展开期间暂停定时刷新。
- 白板分页保存播放记录，不再只保留 20 条。教师可确认清空共享播放记录，期间若有新记录写入，需刷新后重新确认。
- 对话、原图、教师回复和未读状态不再按条数淘汰。断线后按上次提示位置补读，白板发件窗口可翻阅历史对话。
- 教师账号和白板可分别清空对话。仅回收各方共同清除的记录，待推送消息继续保留。请关注实际可用磁盘空间。
- iOS 版本为 3.6.13（27）。已通过网页分批显示、旧数据库升级、438 条对话与 207 条播放归档回归。实体设备体验仍待验收。

## v3.6.12

建议先升级学校 Linux 服务端，再升级白板和教师端。首次安装白板请选择完整版，已有语音资源的白板可下载轻量包。

### 图片讲解与课堂通知

- iOS 在选图区域右侧加入「开始实时讲话」。讲解时可以拖动、缩放图片，结束后保留图片。语音页的讲话图标移到录音键右侧，本地语音最长 10 分钟。
- 修复学校中转时拖动图片和讲话包同时到达可能被拒绝的问题。保留图片版本检查，避免旧操作影响新画面。
- iOS 课堂反馈移到字数统计下方，支持清除。「请学生回应」与语音转文字同排。横屏看白板时，展开的操控快捷键跟随画面方向。

### 白板消息与班级对话

- iOS、Windows 和网页教师端按班级组织对话，显示图片、回复和已读状态。前台空闲时每个学校会话每轮只查询一次各班最新序号，有新消息才读取该班内容，旧服务器自动兼容。
- iOS 和 Windows 教师端可在对话底部直接回复、听写或引用来信。默认回复到白板发件窗口，可查看窗口状态并选择全屏回复。白板用左右气泡和时间显示记录。
- 教师与白板可分别清空本班对话，教师操作按账号同步。支持复制文字、粘贴草稿和打开网页链接。iOS 可缩放来图、保存到相册，发送后更快收起输入栏。

### 连接、文件与界面

- iOS 与 Windows 教师端登录学校账号后可自动识别同网白板。异地拖图支持 WebSocket，即时图片和语音支持短暂断线后续传。
- 文件直传上限提高到 2048 MiB，学校中转上限提高到 512 MiB。iOS 可从相册选照片和视频。白板将文件保存到系统「下载」，中转遇到短暂网络故障时可重试当前分块。
- 白板支持教室编号和专用密码登录，后台可重置凭据。通话状态变化不主动弹出管理窗口。Windows 教师端支持独立菜单字号，减少悬停闪烁，视频默认铺满内框。
- iOS 3.6.12（26）支持在设置中退出学校账号、选择中英文、调整字号和配色、展开通知预览。各教师端保留常用操作偏好。
- 学校后台自动识别更新包版本，支持从 Actions 外层 ZIP 提取服务端包。白板完整版与轻量包共享同一程序版本。

### 验证范围

Linux 服务与 Windows 两端本地编译通过。测试覆盖双班级权限、语音与拖图并发、网页轮询、文件分块重试、512 MiB HTTPS 中转和 2048 MiB 模拟写入。真实教室中的音频连续性、Windows 高分屏及 2 GiB 文件实际落盘仍需设备验收。

## v3.6.11

### 附件更新 · Windows 白板端

- Windows 白板端空闲时每日自动检查并安装学校后台发布的更新。托盘可手动更新，也可清空本次收到的图片。已具备把收到的文件保存到 Windows「下载」的能力，投递仍需新版 Linux 服务端及教师端配合。
- 本次只替换 Windows 白板完整版，Release 收敛为四个完整程序包与 SHA-256 清单。[白板端打包](https://github.com/morpheusyeh/ClassBoard/actions/runs/48763206955) · [附件替换记录](https://github.com/morpheusyeh/ClassBoard/actions/runs/48763613073)

### 附件更新 · 上传版本识别与白板预览

- 替换 Linux 服务端、Windows 教师端和白板端、iOS IPA 及 SHA-256 清单。iOS 保留版本 3.6.11、构建号 25。[附件源码](https://github.com/morpheusyeh/ClassBoard/commit/2f0a2b485b3f198fe6f0c5a3c9624d1a28e47590) · [Actions 打包](https://github.com/morpheusyeh/ClassBoard/actions/runs/48726028550) · [附件替换记录](https://github.com/morpheusyeh/ClassBoard/actions/runs/48726702441)

- 修复 Windows 教师端在白板离线时打开预览后停留在黑屏窗口的问题。打开大窗前检查在线状态，关闭预览或切换教室会取消请求。

- iOS、Windows 和网页教师端在回复时显示白板发消息窗口状态，默认回复进入发消息窗口。可主动选择全屏展示，复用白板文字通知。

- 管理后台所有上传入口省去手填版本。服务端读取 iOS IPA、Android APK、Scriptable 和 ZIP 包内元数据，缺少可选版本的旧包显示「版本未知」。

- 受维护的 GitHub Actions 工作流将源码检出、上传及下载构建产物组件迁移到 Node.js 24。

### 附件更新 · iOS 构建 25

- 在同一 Release 替换 Linux 服务端、Windows 教师端与白板端及 iOS IPA，更新 SHA-256 清单。原始 Git 标签保留。[更新源码](https://github.com/morpheusyeh/ClassBoard/commit/d141cf025f40a1fcb689e7725a8c8fe3bb1d99ed) · [Actions 构建](https://github.com/morpheusyeh/ClassBoard/actions/runs/48721400850)

- iOS、Windows 和网页教师端可在新消息弹窗或白板消息历史里直接回复原教室。回复会出现在白板「发给教师」窗口。三端的回复和文字通知均可听写，识别内容可编辑后发送。iOS 听写成功后直接填入文字，省去成功提示。Linux 和 Windows 两端已本地编译，双教室 HTTPS 测试通过。

- 白板端发件窗口支持在发送前裁剪图片、画笔涂抹和添加文字。取消保留原附件，应用后按裁剪范围的实际像素导出。

- iOS 文字页在发送键旁加入退出展示键，并可一键清空当前通知草稿。
- 网页、Windows 和 iOS 教师端可按教室允许或禁止白板发件。禁止时，白板发件窗口显示「禁止发信息」，并禁用输入、听写和原图发送。新版白板的定时任务反馈继续单独回传。

### 首次发布

- Linux 服务端、Windows 两端和 iOS 发布 3.6.11，iOS 构建号更新为 24。Android 原生端暂停维护，现有 APK 保留在 v3.6.10。

- iOS 和 Windows 教师端的语音页列出本次会话的录音、日期时间和时长，试听键在播放时显示停止操作。应用按钮加入按压反馈。Windows 的 WebRTC 和 HTTPS 视频通话默认在程序内全屏。

- 白板发件支持单张 JPEG 或 PNG 原图和可选文字说明，每张最多 8 MB。升级后的网页、Windows 和 iOS 教师端可保存原图，普通文字发件仍支持断网排队。

- iOS 全屏白板预览向当前窗口请求横屏。收起工具栏后，「显示工具栏」按钮固定在横屏画面右上角。

- Windows 教师端白板预览支持原分辨率协商，兼容旧版高清帧。预览短暂断线后自动重连，内嵌窗口显示断线原因并保留上一帧。

- Windows 教师端新增左侧菜单「白板消息」，打开即汇总各授权教室的消息与定时反馈，支持手动刷新。

- iOS 文字页可展开白板实时画面，收起或离开文字页时停止拉帧。底部标签栏使用不透明底色和高对比度文字，切换栏目时新页面短暂淡入，兼容系统减少动态效果。

- iOS 统一连接、班级、文字、图片与语音、定时任务、通话、预览、收件箱和消息弹窗的配色、表面与操作栏，保留系统主题、动态字号、降低透明度和减少动态效果。Windows 教师工作台、独立预览、摄像头和发送确认窗口共用主题与字号。Windows 白板的管理、发件、课堂反馈和更新窗口共用配色。Windows 两端本地交叉编译通过，iOS 个人侧载 IPA 已编译并校验应用名称、Bundle Identifier、本地化和 WebRTC。

- iOS 的学校服务器白板预览优先请求主屏原始像素尺寸，支持 4K。超过采集或 JPEG 上限时回退到高清预览。

- 网页后台上传 Linux 服务端、Windows 教师端和 Windows 白板端 ZIP 时自动读取包内版本。旧包仍可上传，缺少版本记录时下载中心显示版本未知。

- iOS 看白板区分浏览与操控。浏览支持双指缩放、拖动画面和一键适应，操控区分鼠标模式与键盘菜单。白板发件快捷方式迁移到新应用图标，Windows 输入被拒绝时回传失败，服务端优先处理排在预览帧后的操控请求。

- 教师端文字通知默认勾选「同时朗读」。iOS Siri 发送确认默认提供「发送并朗读」，也可选择「仅发送文字」。

- 白板发件窗口打开时放在鼠标所在屏幕的工作区中间偏下。

- iOS Siri 新增按班级名称或编号切换班级，以及确认后向当前班级发送纯文字。

- Windows 白板学生发件窗口支持离线语音转文字，可修改识别结果再发送。iOS 新增打开白板消息和查看白板画面的 Siri 快捷指令。

- iOS 原生端新增「服务端网页」菜单，可在系统浏览器打开学校教师工作台或管理后台。

- 更新 iOS、Windows 教师端、Windows 白板端和网页安装入口的应用图标。

- iOS 看白板改为先缓冲实际音频，播放耗尽时再缓冲；实时视频默认使用媒体音量。白板与 iOS 可协商 WebRTC 仅承载视频，声音沿 HTTPS 通道播放。

- iOS、Windows 和网页教师端统一显示授权班级最近消息、来源和时间，扩大消息弹窗，支持夜间主题、跟随系统和字号设置。

- 停止维护 iOS Scriptable 脚本端，后续构建及 Release 仅打包原生 iOS IPA。最后一个脚本包保存在 v3.6.10。

## v3.6.10

- 补丁版本统一为 3.6.10，Android 与 iOS 构建号为 23。更新各端使用说明、验收步骤及文档同步规则。

- Windows 教师端和 Android 主界面为已登录账号的班级显示新消息与任务反馈。Bark 推送包含班级名称和具体正文。

- Windows 白板桌面发件快捷方式只显示消息输入窗口，重新打开管理面板使用隐藏托盘图标的同一教师密码。

- Windows 白板启动时提前创建桌面消息快捷方式，失败后重试，并提供手动创建入口。

- iOS 前台消息标题显示班级，多班级消息逐条标明来源。Bark 后台提醒标题显示事件所属班级。

- 管理后台按上传时填写的安装包版本发布下载卡片，修复服务端升级期间卡片沿用旧版号的问题。

- iOS 本机语音试听使用系统媒体音量。视频与语音通话新增独立的手机播放静音按钮，覆盖 WebRTC、HTTPS 和全屏界面。已检查 Swift 语法，待真机验证。

## v3.6.9

- 全平台版本统一至 3.6.9，Android 与 iOS 构建号更新至 22。全平台构建通过，8 个发行文件与 SHA-256 清单已发布，已核验 IPA 名称、本地化与版本。

- Windows 白板增加独立「发给教师」窗口及桌面快捷方式，可从主界面和托盘进入，支持离线排队。接收端已通过 x64 交叉编译。
- iOS 优化原生白板预览、全屏布局与操作切换，保留监听音源及鼠标状态，支持单独监听电脑或麦克风。已检查 Swift 语法，待真机联调。
- 白板桌面预览增加二进制 JPEG 和相同帧响应，保留旧帧格式回退。现有网页预览测试已通过。
- 更新 README 和各端手册，补充构建、部署、协议、验收与网络性能文档。建立根目录架构说明、进度表和变更记录，并在开发规则中明确维护时机。

### 本版包含的相关开发提交

| 提交 | 变更 |
| --- | --- |
| `311a5df` | iOS 扩展通话视频显示并增加前台收件弹窗。 |
| `d012791` | iOS 发送文字页增加收起键盘的操作。 |
| `95fe332` | 后台通知从 Apple 推送改为 Bark。 |
| `de06a36`、`54ca586`、`adaba1a` | 完善原生 WebRTC 视频显示、信令解析和通话启动时的麦克风处理，调整定时反馈标记。 |
| `b334d00`、`f970128` | 新增原生 iOS 操作、教室反馈、白板发件保留及定时媒体反馈。 |

## 已发布产物

- **v3.6.8 的 iOS IPA**。SideStore 安装修复将包内默认名称设为 `ClassroomWhiteboard`，简体中文显示名由本地化文件提供。对应源码提交为 `eb8f1e5`。

当前平台验证和部署状态见[开发进度](PROGRESS.md)。更早的逐次修改可通过 Git 历史查询。
