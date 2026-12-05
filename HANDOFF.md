# ClassBoard 交接记录

基线为 2026-12-05 的多端高清版。Windows 教师端 3.2、安卓 2.5、白板接收端原生更新、Linux 教师端发布入口及高清桌面预览均已合并进源码目录。聊天中间曾输出多个分支压缩包，以此项目目录和 Git 初始提交为继续开发的起点。

## 入口与协议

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
- Windows 教师端的常规开发用 `source/build.ps1`。 `launcher/` 保留当前发行启动器及其打包脚本，打包脚本依赖 LLVM 19 和 Windows x64 PE 链接工具。当前交接不含上一环境特有的中间链接文件。
- 旧白板如果点击更新就闪退，首次需手动退出并覆盖新版白板，再检查程序内更新是否正常。随后重点测试断网、旧版本、WinForms 首次启动及托盘模式下重启。
- 生产服务器地址、账号和签名配置需来自部署者。使用旧版 Windows 白板发布包内的 `Voices/` 复用语音模型与运行库，程序仍有 Windows 中文语音路径。

## 已发布的构建产物

- [Linux x86_64 服务端](https://chatgpt.com/library?file_id=libfile_6b21198491dc8191a60c8996a2db605c&account_id=personal)
- [Windows 白板接收端和语音资源](https://chatgpt.com/library?file_id=libfile_bbb5c4c785508191b34ebfed786ce645&account_id=personal)
- [Windows 教师端 3.2](https://chatgpt.com/library?file_id=libfile_b97d1625c73c8191aa56e61000f56493&account_id=personal)
- [安卓 2.5 APK](https://chatgpt.com/library?file_id=libfile_045cdde427388191be13a05b4722154f&account_id=personal)
