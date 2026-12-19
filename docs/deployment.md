# 部署、升级与发布

### v3.6.17 发布记录

- [全端构建 50478434801](https://github.com/morpheusyeh/ClassBoard/actions/runs/50478434801) 通过，标签对应 `36cb9db`。首轮 Android 安装已下架的 SDK tools 包失败，改用运行器预装的 sdkmanager 后重建成功。
- [GitHub Release](https://github.com/morpheusyeh/ClassBoard/releases/tag/v3.6.17) 的六个程序包摘要均与清单一致。另下载 Linux ZIP，大小 3,930,529 字节，CRC 和内部 VERSION 校验通过。GitHub 发布不会自动改写学校下载中心，线上升级后应另核对 /version。

v3.6.17 发布四个 ZIP、iOS IPA（构建 31）、Android APK（versionCode 32）及 SHA256SUMS.txt。学校服务端升级前备份数据库，重启后核对原有每日免打扰时段及教师授权，再更新控制端。

`build-apk.yml` 与 `package-all.yml` 都使用固定签名构建 Android Release。缺少密钥或密码时停止构建，不发布临时签名包。升级前核对新旧包证书指纹。

[GitHub Actions](https://github.com/morpheusyeh/ClassBoard/actions/runs/49292141619) 回归、四端构建和验包全部通过。[v3.6.15](https://github.com/morpheusyeh/ClassBoard/releases/tag/v3.6.15) 已发布，源码 `2f09e2f`，iOS 构建号 29。已核对五个包的 GitHub SHA-256 摘要与发行清单一致。未部署到学校服务器。

v3.6.15 摄像头与通话界面改动涉及 Windows 白板和 iOS。发布时核对白板完整版和轻量包中通话组件均已更新。无需更改服务端配置或迁移数据。

v3.6.15 操控手势和回执提示改动只需更新 iOS 原生端。现有 v3.6.14 白板和中转已支持所用输入及回执格式。

## v3.6.14 同版本附件更新范围

[全端编译](https://github.com/morpheusyeh/ClassBoard/actions/runs/49250889627)和[附件替换](https://github.com/morpheusyeh/ClassBoard/actions/runs/49251597393)通过。五个程序包的 SHA-256 与清单一致。版本仍为 v3.6.14，iOS 构建号 28。Git 标签保留首次发布的源码，本次只更新 GitHub 附件，未部署到学校服务器。

连接复用和托盘直接隐藏由 Windows 白板提供。要同时启用操控超时和恢复改动，先更新 Linux 中转与网页，再更新白板、Windows 教师端和 iOS。已有教师管理密码仍有效。未设置管理密码或本机无法写入时仅本次运行隐藏图标。正常保存后重启仍会隐藏，再次打开白板主程序可验证密码并恢复。

## 局部帧上线顺序

先备份并更新 Linux 中转，再更新 Windows 白板和教师端。用测试班级验证首次全图、局部书写、切换分辨率和重新连接。主窗口或托盘右键均可手动检查白板更新。发布前核对完整包、轻量包和校验清单。

## 数据库备份与恢复

在安装目录用服务账号操作。名字只允许 1 至 64 个英文字母、数字、下划线或短横线，不能带扩展名、路径或复用现有文件名。在线备份示例：

```bash
cd /opt/classboard-relay
sudo -u classboard-relay ./classboard backup-db before-upgrade
```

输出为 `state/db/backups/before-upgrade.db`。快照包括账号、密码摘要、教室凭据、网络配置、消息、库内图片和推送设置。文件权限为 0600。定期将快照复制到加密的异机存储并妥善管理保留期限。另行备份证书、外部文件、安装包和白板电脑上的配置与播放归档。备份期间 WAL 可能增长，恢复还需临时库及救援快照的空间。

**恢复会替换现有账号、内容及网络配置。** 仅使用可信的本校快照。要求现有数据库可读、可备份且与快照表列匹配。禁止在恢复时部署、执行数据库脚本或让第三方写库。先停服并确认 Bark 任务已停止：

```bash
cd /opt/classboard-relay
sudo systemctl stop classboard-bark.timer classboard-bark.service
sudo systemctl stop classboard-relay.service
sudo -u classboard-relay ./classboard restore-db before-upgrade rescue-01
```

命令会先验证输入，另存当前库到 `state/db/backups/rescue-01.db`，之后再恢复。失败时不要删除任何快照，先检查日志、名称、锁及可用空间。成功后检查监听地址，必要时先调整网络配置，再启动服务：

```bash
sudo -u classboard-relay ./classboard show-network
sudo systemctl start classboard-relay.service
sudo systemctl start classboard-bark.timer
```

如原来没有启用 Bark，略过相应的停止和启动命令。恢复后账号需要重新登录，旧的待执行指令和未投递推送不会重放。若要撤销恢复，按相同停服步骤执行 `restore-db rescue-01 rescue-02`。此流程不负责修复已损坏或缺失的目标库。

## 白板更新异常处理

在白板主窗口或托盘右键点「检查并安装更新」。手动升级会重新核对包，建议先结束课堂展示。若自动更新启动失败，安装目录下的 `ClassBoard-failed.sha256` 记录最近一次失败摘要。相同摘要暂停自动重试，手动检查成功后清除对应标记，新摘要仍会自动检查。

更新器最多观察约 20 秒。若无法确认新进程就绪，保留 `ClassBoard-stage-*` 目录。请先确认主程序运行状态，保留备份再排查。学校管理后台展开「服务器运行状态」时采样，数据库分区可用空间低于 1 GiB 或 10% 会在网页提示。

本轮按当前版本配套部署，保留数据库和教室凭据。升级后在后台展开「服务器运行状态」并刷新。白板下载更新前尝试查询安装盘，低于两倍包长加 8 MiB 时拒绝下载。实际解包和回滚仍可能需要更多空间。

## 升级记录保留功能（v3.6.13）

备份数据库和白板配置目录后，先更新 Linux，再更新白板与教师端。首次启动会建立时间索引、已读计数表和触发器。旧白板不会读取归档页，旧服务器仍可能淘汰历史，请避免混用。监测数据库、WAL 和白板用户目录的可用空间，尤其注意大量原图。清空后 SQLite 可以复用空闲页，文件大小可能不立即下降。

## 升级后核对消息和图片讲解

1. 先备份并更新 Linux 服务和配套网页。代理需转发 `POST /account/inbox-heads` 的两个 `X-Board-*` 鉴权头，禁用共享缓存。仅此项优化不需要新表或新端口。
2. 用获授权的测试账号登录，在网页前台关闭对话框。网络面板应看到汇总请求返回 200。若始终是 404，检查服务二进制、代理路由以及客户端 5 分钟的回退期。403 时检查会话与请求头，切勿将令牌贴入日志。
3. 更新 Windows 白板以启用文件分块重试。更新 iOS、Windows 教师端并刷新网页以启用汇总查询。只安装新版 IPA 时仍可连接旧服务器，但异地讲解与拖图的并发改进依赖新版 Linux。
4. 用测试图片边讲边拖，确认学生端仍显示图片并能听见讲话。回退 Linux 服务时一并还原同版网页，客户端在收到 404 后会恢复逐班查询。

## 升级对话和文件服务

1. 备份学校数据库并更新 Linux 服务。首次启动自动创建 `chat_limits` 表和账号清理触发器。保留原有消息和附件。检查代理允许两个 `chatclear` 接口以及单块 1 MiB 加 32 字节传输编号的请求体。
2. 更新 Windows 白板，确认下载目录可写且空间足够。更新 iOS 和 Windows 教师端，刷新学校网页与白板局域网页。仅更新发送端无法提高接收上限。
3. 用测试班级核对双端清空互不影响。中转总暂存限额保持 1 GiB，两个满额中转文件可能占满配额。若收到 `file-capacity`，等其他教室完成下载后再试。

iOS 退出登录支持本机离线清除。要同步撤销服务端会话，请先升级 Linux，确保代理转发 POST `/account/logout` 及两个 X-Board 请求头。无需更改数据库结构。

## 环境与上线顺序

1. 准备 Debian 或 Ubuntu、systemd、固定公网 IPv4，以及可访问的 HTTPS 端口。TCP 80 用于公网 IP 证书签发和续期。若部署 Nginx，确认公网端口由 Nginx 监听，上游绑定到回环地址。
2. 从已校验的 Linux 服务端 ZIP 解压运行 `Linux/deploy.sh`。已部署服务器使用原公网 IP。随机初始管理密码仅在首次创建管理员时输出。
3. 访问 `/admin` 建立测试教室和教师账号。为测试教室设置「白板登录密码」，在 Windows 白板接收端输入学校 HTTPS 地址、教室编号和密码。
4. 确认白板显示已连接，再用教师账号从 `/teacher` 或原生端登录。先完成测试教室验收，再分发给其他教室。
5. 需要低延迟跨网通话时可运行 `setup-turn.sh` 配置 coturn。参考 [README 的安装部分](../README.md) 确认防火墙端口。

## 发布包与后台槽位

| 组件 | 后台位置 | 验证方式 |
| --- | --- | --- |
| Linux 服务端 ZIP | 服务端更新 | `/downloads/server`，部署后检查 `/health`、`/version` |
| Windows 白板完整 ZIP | 白板更新 | `/downloads/receiver`，白板界面内手动检查并安装 |
| Windows 教师端 ZIP | 教师端更新 | `/downloads/teacher`，教师端「播放设置」检查更新 |
| Android APK | 移动端与脚本 | `/downloads/android`，通过 `.github/workflows/build-apk.yml` 构建并核对 manifest 版本号 |
| iOS IPA | 移动端与脚本 | `/downloads/ios`，解包检查 Bundle ID、名称和 WebRTC |
| Scriptable（历史 v3.6.10） | 移动端与脚本 | `/downloads/scriptable`，导入后核对脚本版本 |
| SenseVoice 模型包 | 语音转文字模型 | `/downloads/asr`，从白板端一键下载安装 |

GitHub Actions 在用户明确要求时执行。只需要编译时，按组件运行 `package-all.yml`（`publish_release=false`）或对应单端工作流。iOS 个人包也可运行 `personal.yml`。产物验收通过后，按用户要求决定是否打标签、发 GitHub Release 或上传学校服务器。Tag `v*` 会触发全端发布工作流。发布前核对根目录 `VERSION`、客户端版本、文件名与 `SHA256SUMS.txt`。

如需替换现有附件，使用 `refresh-release.yml`，指定原标签、成功的构建 ID、五个程序包的 SHA256SUMS.txt 文件摘要及说明。选择 `component=receiver` 同时更新两个白板包，保留其他三个包。旧版缺少轻量包时自动补齐。

## v3.6.14 升级步骤

1. 从 [GitHub Release](https://github.com/morpheusyeh/ClassBoard/releases/tag/v3.6.14) 下载新版 Linux、Windows 和 iOS 产物。使用 `sha256sum -c SHA256SUMS.txt --ignore-missing` 核对已下载的文件。
2. 在学校后台的「服务端更新」上传 `ClassBoard-Linux-Server.zip`。已有自动更新定时器时，等待检查或执行 `sudo systemctl start classboard-auto-update.service`。检查服务日志，并重新打开后台，确认「移动端与脚本」不再显示版本输入框。检查 `/version` 已返回 3.6.14。
3. 发布 Windows 两端 ZIP，分别从白板和教师端检查并安装更新。已装白板可用轻量 ZIP，保留原教室配置与语音资源。iOS 从更新后的 IPA 重新侧载，核对版本 3.6.14、构建号 28。
4. 在测试教室关闭、打开白板「发给教师」窗口，核对教师端状态。分别发送默认回复与全屏回复，再断开白板测试 Windows 教师端的离线提示。

GitHub 上的附件替换与学校服务器的上传、安装是独立操作。已上传的移动端历史包保留原发布记录，重新上传可按包内元数据刷新卡片。

## 白板每日自动更新

新版白板空闲时每 24 小时检查一次学校后台的白板更新槽位。服务器发布后，接收端校验下载包，按现有备份和回退流程安装。正在展示、通话、接收文件或打开白板发件窗口时，自动安装会延后。托盘右键「检查并安装更新」仍可手动操作。后续 GitHub Release 只提供三种完整 ZIP、白板轻量 ZIP、iOS IPA 和 SHA-256 清单。

## 服务端更新包上传失败

Linux 服务端 Action 的运行摘要会列出上传说明。新版学校后台可接受下载的外层 ZIP，浏览器会取出并校验其中的 `ClassBoard-Linux-Server.zip`。使用旧版后台或浏览器提示无法自动解包时，请先解开外层，再上传里面的 `ClassBoard-Linux-Server.zip`。GitHub Release 的同名附件已是内层包，可以直接上传。内层 ZIP 包含 `Linux/deploy.sh` 和 `Linux/VERSION`，请保留原始包结构。

如果后台提示重新登录，请从学校原 HTTPS 地址进入管理后台。若使用正确的 ZIP 后仍失败，在浏览器「网络」面板查看 `server-begin`、`server-chunk` 或 `server-publish` 哪一步失败，记录 HTTP 状态和响应短码。分块或校验失败不会替换此前已发布的包。

## 自动识别上传版本

所有上传入口只需要选择文件。缺少可选版本信息的旧包仍可上传，下载中心显示「版本未知」。详细字段和异常处理见[接口与兼容性](protocol.md#发布接口与版本识别)。

## 更新与 Bark 首次安装

- 网页后台上传服务端包后，`classboard-auto-update.timer` 大约每五分钟检查。更新程序会替换中转二进制、网页和受支持的脚本，重启服务并做 HTTPS 健康检查。失败时回退更新过的文件。
- 新增或修改 systemd 服务时，运行新版包内 `Linux/deploy.sh`。首次接入 Bark 或更新 classboard-bark 脚本时均需执行此步骤。部署脚本会停用旧 Apple 推送定时服务并启用 `classboard-bark.timer`。
- Bark 工作节点从续用的 SQLite 收件箱读取待发事件，需要服务器可出站访问 `https://api.day.app`。安装新版 iOS App 后在「白板消息 → Bark 通知」保存地址，再从白板发送一条新消息验证。地址视同密码，不要放入截图、日志或版本控制。
- 白板发件和定时任务反馈需要带相关功能的 Windows 接收端。升级接收端后要确认 INI 保留、白板重新上线以及本地定时任务仍在。
- 白板发件开关需要新版服务端和接收端。先升级白板，再启用禁止发件，使定时任务反馈可以走独立入口。旧白板无法显示禁止提示，其旧发件接口仍会在禁用时被服务端拦截。
- 弹窗回复需要新版 Linux 服务端和 Windows 白板接收端。更新对应 iOS 或 Windows 教师端。网页随服务端更新。应在试验教室核对回复只进入原班级，白板重连后可再次查看。回复表随现有 SQLite 自动初始化。
- 已安装白板可使用轻量更新 ZIP。它只替换接收端程序和随包脚本，使用原来的教室配置和语音资源。若上传到「发布白板完整版」，下载中心也会分发这个轻量包。新机器仍使用带语音资源的完整版。

## 运行状态与故障定位

```bash
systemctl status classboard-relay --no-pager
systemctl list-timers classboard-renew.timer classboard-auto-update.timer classboard-bark.timer
sudo journalctl -u classboard-relay -u classboard-auto-update.service -n 60 --no-pager
sudo journalctl -u classboard-bark.service -n 30 --no-pager
```

- 管理页能打开但客户端失败时，分开核对公网证书、端口与账号教室权限。Nginx 场景在服务端同时确认本机上游的监听地址。
- 白板连不上时，先核对该教室的配置来源、接收端连接状态和服务器日志。避免使用同一教室配置同时连两台白板。
- 收件箱有新消息但未收到 Bark，检查 timer 和 service、Bark App 的通知权限与服务端出站。日志只需提供状态和错误码。
- 如需查看服务器当前监听配置，在安装目录运行 `sudo -u classboard-relay ./classboard show-network`。改端口前核对反代和防火墙，使用测试入口确认新端口可用。

## 数据备份与回退

备份 `/opt/classboard-relay/state/db`（含登录、权限、收件箱、Bark 配置和发布暂存数据）、`state/boards`、`tls`，以及环境启用的 `state/turn.conf` 与 Nginx 配置。停止服务后备份 SQLite 目录，或使用 SQLite 在线备份。文件和签名材料都应限定读取权限。接收端本地任务、音频素材及白板发件队列需另在对应 Windows 用户下备份。

在线更新回退只复原被替换文件。做跨版本回退时还要确认旧程序兼容升级后的数据库和白板任务格式。优先在测试环境恢复一次备份，再对生产环境执行已确认的回退。

## 升级直连与媒体续传

1. 学校模式先更新 Linux 中转服务，保留现有教室配置、SQLite 数据和证书，再更新 Windows 白板接收端。
2. 更新 iOS 和 Windows 教师端。学校网页随 Linux 服务端更新。使用白板内嵌网页时，页面随接收端更新。
3. 前置 Nginx 时，应用新版 `Linux/setup-nginx.sh` 生成的 `/b/<room>/api/photo-ws` 转发规则，保留 WebSocket Upgrade 请求头。Linux 自带 HTTPS 监听直接提供该入口。
4. 用测试班级核对同网与异网拖图、Wi-Fi 和蜂窝网络切换，以及升级前后旧客户端的发送。旧版链路由教师端探测后沿用原发送入口。[验收步骤](verification.md#自动直连与异地拖图验收)

三端 `package-all.yml` 构建生成 iOS、Windows 教师端和 Windows 白板端产物；Android APK 由 `.github/workflows/build-apk.yml` 独立构建，并复用仓库 Secrets 中的固定 PKCS#12 签名（`ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`）以支持后续直接覆盖安装。部署学校模式时需另准备 Linux 服务端 ZIP。构建产物与 GitHub Release、学校服务器下载中心分别管理。

## 启用局域网文件投递

更新 Windows 白板接收端及 iOS、Windows 教师端后，可从现有学校账号连接探测局域网直传能力。使用浏览器直传时，在同网打开白板局域网页面并输入配对码，再选择「发送文件到白板」。需要配对地址和配对码时，可在白板的本地连接界面查看。学校网页的异地文件投递沿用学校后台。Windows 接收端应有系统「下载」目录的写入权限。局域网单文件上限为 2048 MiB，学校中转上限为 512 MiB。


## 将白板迁移到账号登录

1. 升级 Linux 服务端与 Windows 白板完整版。完整版包含读取新凭据的实时通话组件。
2. 在管理后台「教室」选中目标教室，打开「白板登录密码」。教室编号作为登录名。保存密码会撤销该教室之前的设备凭据，正在上课的教室可在课后迁移。
3. 在白板接收端选择「白板账号登录」，输入学校后台使用的 HTTPS 地址、教室编号和白板密码。白板重新启动并显示已连接后，由教师端发一条测试消息。开启自启时使用上课用的 Windows 用户。
4. 未设置白板密码的旧教室可继续使用原 `ClassBoard-server.ini`。迁移后的教室通过白板账号登录。重置密码后，在对应白板重新登录。
