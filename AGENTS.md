# ClassBoard 开发说明

- 今后所有页面设计和交互改动先读并应用 App Craft Pro 的 `agents/skill/app-craft-pro/SKILL.md`。本地缺失时运行 `git clone https://github.com/GitUser-Ov/app-craft-pro.git agents/skill/app-craft-pro`。原生界面按平台组件实现，检查按压反馈、手势冲突、大字体和减少动态效果。

- 修改白板托盘或局域网接收逻辑时，分别核对隐藏、恢复与退出的权限，以及复用连接中每条请求的身份验证。相关回归已纳入 `tests/regression.sh`。

- 拆分 iOS 文件时同步维护 Xcode 的 Sources 构建阶段。用 `python3 tests/ios-source-membership.py` 核对每份 Swift 源码只编入一次，另用 Xcode 验证类型和链接。

- 白板端必须保留主窗口与托盘右键菜单的手动升级入口。限制自动重试时须单独测试手动重试路径。

- 修改实现时在同一提交中补充或订正中文注释，写明关键约束、异步失效条件和失败恢复方式。涉及跨端逻辑时运行 `bash tests/regression.sh`，记录未覆盖的平台与测试。

- 开始前阅读 [README](README.md) 和 [交接记录](HANDOFF.md)。构建参考 [开发与构建](docs/development.md)。修改能跨端生效的功能时，按 [接口与兼容性](docs/protocol.md) 核对 Linux、Windows 接收端及各控制端。
- 部署默认使用原生 Linux + systemd。Windows 白板的更新由自身组件执行。保留现有教室配置、节目和凭据。
- 不提交真实班级配置、设备密钥、教师或管理员密码、证书私钥、签名材料和部署数据库。
- 先用测试账号和本地环境验证。共享桌面和远程桌面控制需要有效的教室权限（学校账号授权 + HTTPS 设备租约）。白板端被远程控制时不弹授权、不显示文字提示，完全由控制端操作和停止。麦克风和摄像头仍走现场通话流程。
- 按 [测试与验收](docs/verification.md) 写清验证的平台和版本。构建、验包、模拟测试和真机联调分别记录。
- 仅在用户明确要求时触发 GitHub Actions。日常提交沿用当前版本，不打 `v*` 标签。用户要求发版或升级时，按 [部署与发布](docs/deployment.md) 核对范围、产物和线上目标。

- GitHub Release 必须同时发布 Windows 白板完整版和轻量更新 ZIP，另附 Linux 和 Windows 教师端完整 ZIP、iOS IPA、Android APK 和 SHA-256 清单。独立 EXE 仅供 Actions 调试。

iOS Scriptable 脚本端已于 v3.6.10 停止维护。后续功能、缺陷修复、版本号更新、测试与发行打包仅针对受维护的客户端。iOS 与 Android 均使用原生 App（Android 原生端已恢复维护，APK 构建工作流见 `.github/workflows/build-apk.yml`）。

- 教师端「白板消息」按当前学校账号的授权教室汇总。修改收件箱时用两个班级核对消息来源和顺序；修改界面外观时核对跟随系统、手动夜间和较大字号。

## 项目文档维护

**每次修改代码、构建验包或完成部署时，必须自动在同一轮改动中同步更新代码文件内的相关注释与项目文档，无需等待用户提醒。** 新增或修改的模块、协议指令与关键逻辑须保持注释准确简洁，同时更新 [CHANGELOG.md](CHANGELOG.md) 的「未发布」部分，写明涉及的平台、行为变化和验证情况。相关小改动可以合并成一条可核对的记录。

| 文件 | 更新时机 |
| --- | --- |
| AGENTS.md | 用户明确调整开发、验证、构建或发布规则时更新，保留仍然适用的要求。 |
| [ARCHITECTURE.md](ARCHITECTURE.md) | 增减模块、改变通信路径、数据归属或兼容策略时更新，并同步涉及的协议细节。 |
| [PROGRESS.md](PROGRESS.md) | 功能完成、验证结果变化或待办关闭时更新，区分源码实现、平台验证与实际部署。 |
| [CHANGELOG.md](CHANGELOG.md) | 每次修改时追加或补充记录。正式发布时才把对应条目归入实际发布的版本，仍在开发的条目保留在「未发布」。 |

每次更新程序、验包或部署时，自动在同一批改动中核对并同步代码内注释、以上四份文档、README、HANDOFF、相关平台使用说明和 docs 下涉及的开发、协议、部署与验收说明，在提交或打包前完成同步。

交接前检查以上文档与实际改动一致，并检查本次新增或修改的相对链接。
