# 接口、数据格式与兼容性

## 前台收件序号

`POST /account/inbox-heads` 使用教师会话。请求头为 `X-Board-Client: 1` 和 `X-Board-Key: <会话令牌>`，请求体为空。成功返回 HTTP 200，按教室编号排序，每行是 `教室编号<TAB>十进制序号<LF>`。例如下列响应中，a1 最新可见收件的序号是 81，b2 暂无可见收件。

```text
a1	81
b2	0
```

- 只包含该账号获授权的教室。没有任何授权时返回空正文。过滤已清空及单独删除的消息。序号不表示未读数，回复和已读回执不计入。
- HTTP 400 表示请求体非空，403 表示会话或客户端标记无效，500 表示存储错误。旧服务返回 404 时，客户端回退至逐班读取，5 分钟后再次尝试汇总。超时和服务错误不推进本地序号。
- 首次读取建立基线。清空或删除导致序号下降时只更新基线。序号上升后，从 `/b/{room}/api/inbox` 每页读取该班最多 30 条可见消息，按实际读取结果更新。两次查询之间可能发生删除或新增。超过一页时继续补取，直到覆盖上次已提示的位置。

## 单向讲话与图片调整

说明适用于教师到白板的单向讲解。桌面监听和双向通话各自使用独立接口。

学校中转允许 `scene` 的讲话数据 `C`、结束 `E` 与五字节平移 `P` 或单字节缩放、复位、旋转 `+`、`-`、`=`、`L`、`R` 同时排队。讲话包可越过排队的画面预览。图片调整仍须匹配当前展示版本，过期返回 `409 changed`。重新发送图片等展示替换仍按原有互斥规则处理。白板收到 `L`（逆时针 90°）或 `R`（顺时针 90°）时旋转当前展示图片并居中重绘，不递增展示修订号；旧版白板返回 `400`。

iOS「媒体」的单向讲话沿用 scene 的 B0、C、E 指令，结束时保留图片。图片调整走独立的拖动和缩放命令。发送端排队最多三个语音块，临时拥堵时优先发送近期声音。预录图片讲解使用 V0。

## 历史翻页与清理

控制端显示批次为 30 条，按需组合多个 H2 页。下一次请求的序号以最后读取的存档行为准，已缓存但尚未展示的行优先显示。

- 教师 `inbox` 和 `replyhistory` 沿用原有请求体。首页不传 `X-Board-Revision`，后续页在此头部传上页最小序号，只查更小的可见序号。服务端先过滤权限和清空范围。旧服务器忽略游标时，客户端识别重复页并停止。
- 教师向 `replyhistory` 发送 `stamp` 获取 `本班最大回复序号:回执变更计数:本账号已清空回复序号`。仅在值变化时刷新打开的对话回复。首次已读增加计数，重复回执不增加。旧服务器返回 400 时回退。
- 白板 `conversation` 以 `P` 请求最新页，向前翻页使用 `P时间戳:方向:序号`，取上页最早一行的三个字段。响应比空请求多一行 `收件最大序号:回复最大序号`，用作清空快照。每页 24 行，翻页不自动标已读。
- 播放历史通过 `plan` 请求 `receipts2|N`，N 为上一页最小序号减一。返回 H2 页，只有表头代表已到末尾。确认清空后发送 `clearlogs|N`，此时 N 为最新页最大序号。白板发现新记录时返回 409，成功返回 B1 快照。共享清空不停止播放或删除定时任务。

## 按班级清空对话

| 请求 | 凭据 | 影响范围 |
| --- | --- | --- |
| `POST /b/{room}/api/chatclear` | 教师会话、客户端标头及教室权限 | 当前账号在本班的收件与回复，包括全屏回复记录 |
| `POST /b/{room}/board/chatclear` | 设备密钥、当前有效租约 | 本班白板对话和旧版回复列表 |

正文为纯文本 `白板发件最大序号:教师回复最大序号`，如 `125:48`。两项均取确认前的列表快照，某方向为空时填 `0`。每项限 1 至 19 位十进制数字。服务端将每项限制在本教室对应的现有最大序号以内，只允许前移。重复请求不会清除更晚的记录。成功返回 `200 cleared`，格式错误返回 `400 cursor`，无权访问返回 403，白板租约失效返回 410，写入失败返回 503。客户端收到成功确认后再刷新。旧服务端不支持此请求。

## 原生客户端退出登录

POST `/account/logout`，带 `X-Board-Client: 1` 和 `X-Board-Key: <32 位十六进制令牌>`，正文为空。撤销指定会话，返回 200 和 `ok`。令牌格式错误返回 403。其他登录会话保持有效。旧服务端或断网时，iOS 仍完成本机退出。消息正文中的链接无需新增协议字段。

本页列出开发时需要跨端对齐的主要协议。实际请求校验以 [routes.c](../Linux/native/routes.c)、[relay.c](../Linux/native/relay.c) 和 [calls.c](../Linux/native/calls.c) 为准。

## 连接与鉴权

| 用途 | 路径与请求 | 凭据及用途 |
| --- | --- | --- |
| 教师登录 | `POST /account/login`，表单字段 `user`、`password` | `X-Board-Client: 1`，成功返回十六进制会话令牌 |
| 账号与教室列表 | `POST /account/who`、`POST /account/rooms` | `X-Board-Client: 1` 与 `X-Board-Key`，教室列表为编号与名称组成的 TSV |
| 教室操作 | `POST /b/{room}/api/{action}` | 教师令牌和当前教室授权，普通媒体命令使用 `X-Board-Revision` 防止覆盖已变化的状态 |
| 白板设备 | `POST /b/{room}/board/connect`、`poll`、`ack`、`bye` | `X-Device-Key` 取自本教室 INI。注册后使用 `X-Device-Session` 维持本次设备连接 |
| 管理后台 | `/admin` 与 `POST /admin/{action}` | 独立管理员登录和安全 Cookie。管理请求还带 `X-ClassBoard-Admin: 1` |
| 局域网直连 | 白板 HTTP `/api/{action}` | 使用白板配对码换取直连会话。云端预览、监听、收件箱与 Bark 使用学校 HTTPS |

设备轮询正文是白板状态，例如 `idle|1`。服务器下发 `jobID|action|revision|ttl毫秒`、换行和二进制正文。白板执行后返回 `jobID|HTTP状态|结果`。没有命令时可返回 204。设备会话无效时重新连接，教师请求被拒时根据错误区分权限失效、白板离线和并发修改。当服务器已发布白板更新包时，`poll` 的 200/204 响应头可附带 `X-Board-Release: <64位小写十六进制SHA-256>`（内存缓存，不增加磁盘 I/O）；新版白板收到与本地 `ClassBoard-update.sha256` 不同的哈希后，会在空闲时自动静默下载校验并重启（保留更新前的设置与主窗口显示/托盘状态），旧版白板忽略该响应头。

## 画面、输入与声音

| 操作 | 请求正文 | 回复 |
| --- | --- | --- |
| 白板内展示内容 | `plan: display` | `F1|` 加 Base64 JPEG，空闲时为 `F1|idle` |
| 高清主屏幕 | `plan: hdframe` | `F2|` 加 Base64 JPEG，停止时为 `F2|stopped` |
| 主屏幕二进制帧 | `plan: hdframe2|00000000` 或带上之前的 8 位小写十六进制帧标识 | `F3|<帧标识>|` 加二进制 JPEG，相同帧返回 `F3|same`，协议接受的停止回执为 `F3|stopped` |
| 双路音频监听 | `plan: audmon|0` 至 `audmon|3` | `A1|` 加 Base64 PCM。掩码为 0 时返回 `A1|stopped` |
| 远程输入 | `scene` 二进制正文以 `M` 开头，含操作码和参数 | 成功返回白板状态。`403 remote-stopped` 表示本次操作停止 |

- iOS、Android 和 Windows 教师端通过 `POST /b/{room}/api/previewquality` 确认服务端返回 `original1` 后，可请求 `hdframe3|<帧标识>`。帧格式沿用 F3。原尺寸上限为单边 8192 像素、900 万像素总面积及 1.5 MiB JPEG。超出字节预算先提高 JPEG 压缩程度，再回退到最长边 1920 的帧。旧端回退到 `hdframe2` 或 `hdframe`。
- 远程输入坐标以实际视频内容区域归一化至 0–65535，音频掩码 1 为电脑声音、2 为教室麦克风、3 为两路混音。浏览手势只改变手机上的画面。操控请求按变换后的画面坐标发送，Windows 拒绝输入时回传 `503 input-blocked`。音频为 16 kHz、16 位小端 PCM 单声道，音频轮询与图像轮询独立。
- 监听掩码目前由白板按教室维护。关闭发送掩码 0，另一个控制端继续轮询时可再次设置掩码。客户端不要把停止监听或桌面操控当作教师账号登出。
- 白板执行远程操控时，教师端以已有教室授权操作。白板现场无需确认。

## 实时通话

`POST /b/{room}/call/start` 用 `A` 发起语音、`V` 发起视频。后续请求携带返回的会话 ID。白板侧使用 `/b/{room}/station/{action}`。

- `audio` 与 `video` 分通道传输，`media` 为兼容通道。教师发出的音频数据以两字节大端长度开头，后接 16 kHz 单声道 16 位小端 PCM。接收音频以一字节状态和两字节大端长度开头。合并通道可在音频后附 JPEG。
- `signal` 交换 SDP offer、answer 和 fallback 消息，`ice` 返回 ICE 服务器配置。启用 TURN 时服务端按会话签发短期凭据。WebRTC 自动协商，失败时可继续 HTTPS 通话。
- iOS 视频 offer 只提供视频轨道时，白板保持 HTTPS PCM 双向音频交换，WebRTC 传输图像。旧版协商失败时沿用 HTTPS 图像。常规音视频 offer 保持原来的媒体路径。
- `end` 结束会话。全屏界面只调整视频布局，仍应使用原有 call session 和播放器状态。

## 定时任务、反馈与白板发件

- `plan` 的 `list4` 读取当前任务版本、播放设置和任务列表。发起 `addtask` 时正文首行为 `版本|任务ID|Unix开始秒|展示秒数|类型`，换行后是媒体或文本。重复任务使用 `~` 前缀，并增加一行逗号分隔的后续发生时间。
- `POST /b/{room}/api/receiptdetails` 使用当前教室授权，正文为空。服务转发为 `plan` 的 `receipts2`，局域直连也使用 `plan: receipts2`。首行 `H2|脏标志`，每行依次为 `序号|开始Unix秒|结束Unix秒|状态|类型|任务ID|方式|设定次数|单遍毫秒|失败原因|旧摘要标记|Base64 UTF-8文字`。每页最多 20 条，按序号倒序，响应上限 112000 字节。
- 状态 1 至 5 分别为进行中、完成、中断、结束未知、失败。类型为 `read`、`audio`、`text` 或 `photo`；后两种记录展示时刻。方式 0 至 3 为普通、保留画面朗读、配图讲解、插播。失败原因 0 至 3 为无细分原因、语音合成失败、音频输出失败、音频解码失败。结束和时长为 0 时表示无该数据，脏标志为 1 时表示未能写盘。旧客户端继续读取 `plan: receipts` 的 `H1|...`，新版遇到不支持详细读取的 400 或 404 时回退到 H1。
- 普通类型为 `read`、`text`、`photo`、`audio`。反馈类型为 `readfeedback`、`feedback`、`photofeedback`、`audiofeedback`。定时任务由 Windows 白板本地持久化和执行。学生可点「已收到」或「需要讲解」，未作答结束也有反馈。
- `POST /b/{room}/board/event` 的正文由 32 位十六进制事件 ID、换行及 UTF-8 消息组成。白板重试保持事件 ID，服务端按教室和事件 ID 去重。
- `POST /b/{room}/api/messagepolicy` 复用学校教师身份和教室授权。空正文读取状态，正文 `allow` 或 `block` 更新状态。返回 `allowed` 或 `blocked`，默认允许。
- 白板的成功 `poll` 响应含 `X-Board-Messaging: allowed|blocked`。禁止时，手动文字和原图发件返回 HTTP 423 和 `message-blocked`。新版白板使用 `POST /b/{room}/board/taskfeedback` 回传定时任务反馈，保持原事件格式和教室设备鉴权。
- `POST /b/{room}/board/eventimage` 的请求体为 32 位十六进制事件 ID、换行、最多 1200 字节的 UTF-8 说明、换行及 JPEG 或 PNG 原文件。说明可以为空，图片上限 8 MiB。身份校验沿用教室设备密钥，复用事件去重。
- 教师从 `POST /b/{room}/api/inbox` 每页读取最多 30 项。每行包含 `序号<TAB>Unix秒<TAB>正文`，按新到旧排列。统一收件箱复用账号教室列表和逐教室接口，按教室 ID 打开独立对话，把每班可见收件和回复历史按时间合并；同一秒内先显示收件，再显示回复，同方向沿用各自序号。单项读取失败时在该班内提示。iOS 以各教室最高已提示序号避免重复弹窗，首次读取时建立基线。
- 收件箱请求体为 `images` 时，可下载的图片消息行追加 `<TAB>image`。下载使用 `POST /b/{room}/api/inboximage`，正文为消息序号，响应为原文件字节。服务端同时核对教室授权和该消息的教室归属。原图跟随来信保留。
- `POST /b/{room}/api/reply` 需要教师会话与教室授权。正文为 `原消息序号<LF>32 位小写十六进制重试 ID<LF>UTF-8 回复`，回复以单行为限，最多 1200 字节。服务器确认原消息属于请求教室，成功返回 `reply-saved`。同一教室内对相同 ID、原消息及正文的重试幂等。ID 已绑定其他内容返回 409 和 `reply-conflict`，原消息不存在返回 404 和 `source-missing`。
- `POST /b/{room}/board/replies` 使用该教室设备密钥，正文为空。每行包含 `原消息序号<TAB>UTC 日期时间<TAB>回复正文`，最近 12 条窗口回复从旧到新排列。SQLite 不按数量淘汰窗口回复和全屏回复，接收端发件窗口可见时定期读取窗口回复。此接口继续向禁止发件的教室提供回复。
- 新版白板在 `POST /b/{room}/board/poll` 中传 `X-Board-Composer: open|closed`。服务端只接收有效设备租约的轮询状态。获授权的教师通过空正文 `POST /b/{room}/api/replywindow` 读取 `open`、`closed`、`unknown`（白板在线但未上报）或 `offline`。默认回复沿用 `/api/reply`。
- `POST /b/{room}/api/replydisplay` 使用相同回复正文格式，并携带从 `/api/status` 读取的 `X-Board-Revision`。服务器复用原有 `text` 命令及免打扰规则，白板确认后保存并返回 `reply-saved`。同一重试 ID 仍在等待白板确认时返回 409 和 `reply-in-progress`。同一个 ID 只绑定一种发送方式，已确认的相同回复可幂等重试。
- `POST /b/{room}/api/replyhistory` 需要教师会话和当前教室授权，正文为空。每页最多返回 50 条，按回复序号倒序，每行 `回复序号<TAB>原消息序号<TAB>Unix秒<TAB>window或display<TAB>回复正文`。服务器升级时自动为旧回复补充 `window` 类型。旧版客户端直接使用 `text` 进行的全屏展示没有可回溯记录。
- `POST /b/{room}/api/replyhistory` 正文为 `read` 时，在模式和正文之间增加首次显示的 Unix 秒，`0` 表示没有白板已读回执。全屏回复仍根据已确认的 `display` 模式显示「已展示」。旧服务端返回 400 时，客户端可改用空正文。
- `POST /b/{room}/board/conversation` 需要教室设备密钥与当前设备租约，正文为空。返回按时间升序排列的最近 24 项，每行是 `方向<TAB>序号<TAB>Unix秒<TAB>首次显示Unix秒<TAB>正文`。方向 `0` 为白板发件，`1` 为教师窗口回复。同一秒先列白板发件，方向内按序号排序。旧版白板沿用 `/board/replies`。
- `POST /b/{room}/board/replyread` 同样要求当前设备租约，正文为最多 24 个以换行分隔的教师回复序号，成功返回 `read`。服务器只会更新本班普通回复，并保留首次已读时间。白板只报告发件窗口在前台且消息正文已显示的序号。拉取对话不会产生已读回执。
- `POST /account/bark` 接受 `status`、`disable` 或 `set\n<设备键>`。每个学校账号保存一个 Bark 设备键。服务器仅向 `https://api.day.app/push` 发送带班级名称和事件正文的提醒，消息也保存在 ClassBoard 收件箱。Bark 服务为后台提醒，iOS 前台消息通过收件箱轮询显示。

## 错误处理与发布接口

| 错误 | 处理方式 |
| --- | --- |
| `403 denied` / `403 account` | 重新检查登录状态与教室授权 |
| `409 changed` / `409 plan-changed` | 重新读取状态或任务列表，再按最新版本提交 |
| `410 reconnect` | 白板重新注册设备连接 |
| `503 offline` | 检查接收端与服务器的连接 |
| `503 unconfirmed` | 查当前状态或回执，再决定是否重试 |

## 发布接口与版本识别

管理后台对发布包使用 `begin → chunk → publish`。分块按字节偏移上传，提交时检查完整文件的 SHA-256。版本来自包内元数据。旧客户端传入的 `X-Package-Version` 会被忽略。

| 文件 | 版本元数据 |
| --- | --- |
| Linux 服务端 ZIP | `Linux/VERSION`，以 ZIP Stored 保存 |
| Windows 教师端及白板 ZIP | `ClassBoard.VERSION`，以 ZIP Stored 保存 |
| iOS IPA | 主应用 `Payload/<App>.app/Info.plist` 的 `CFBundleShortVersionString`，支持 XML 与二进制 plist |
| Android APK | `AndroidManifest.xml` 中的 `android:versionName`，支持 XML 与二进制 manifest |
| Scriptable 文件 | JSON 的 `script` 字段中声明的 `APP_VERSION` |
| 语音模型 ZIP | 根目录的 `VERSION` 或 `ClassBoard.VERSION`，可选 |

iOS 主应用的版本字段无效时返回 HTTP 400 `ipa-version`。Android、Scriptable 和语音模型的元数据解析失败时返回 `package-metadata`。桌面端或服务端 ZIP 的版本文件格式无效时返回 `invalid-package`。发布失败后，先前发布的文件仍可下载。旧包没有可读取的可选版本时，`/downloads/list` 的 `version` 为空，下载中心显示「版本未知」。通过 `/downloads/{id}` 获取包文件。参见[部署与发布](deployment.md)。

学校后台的 Linux 更新页可在浏览器中提取 Actions 外层 ZIP 根目录中的单个 `ClassBoard-Linux-Server.zip`。解包后验证成员大小及 CRC-32，并用内层文件计算上传 SHA-256。服务端发布接口仍以部署 ZIP 为请求内容。

## 白板账号与设备凭据

管理员通过 `POST /admin/board-password` 提交 `id` 和 `password`。白板账号使用教室编号，密码输入至少 10 个字符且 UTF-8 最多 128 字节。保存使用独立的加盐密码哈希，并轮换该教室设备密钥、撤销现有设备租约。

Windows 接收端通过 HTTPS `POST /board-login` 提交表单字段 `user` 和 `password`，并发送 `X-Board-Client: 1`。成功返回 64 字符十六进制设备凭据，后续保留设备注册和租约协议。接收端使用当前 Windows 用户的 DPAPI 保护本地设备凭据，实时通话组件读取同一份受保护的凭据。旧教室在管理员设置白板密码前继续支持原 INI 接入。教师与管理后台继续使用各自已有的登录接口。

## 文件投递与清空图片

局域网文件长度上限为 2147483648 字节，非空分块的起始偏移最大为 2147483647。白板累计写入量用无符号整数保存。中转单文件最多 536870912 字节，所有教室合计暂存额度仍为 1024 MiB。

教师使用 `POST /b/{room}/api/filebegin`（正文 `字节数<LF>UTF-8 文件名`）或 `filechunk`（正文为 32 位十六进制传输 ID 接最多 1 MiB 原始数据，`X-Board-Revision` 为偏移），再用 `filefinish` 提交。`filestatus` 读取 `uploading|ready|saved|failed`，`filecancel` 取消尚未提交的上传。这些操作需该教室的教师授权，传输 ID 隶属发件账号。

白板通过设备密钥和有效的 `X-Device-Session` 调用 `board/fileoffer`，以 `board/fileget` 分块领取，再用 `board/fileack` 回传状态。单文件 512 MiB，每教室同时暂存一个文件。已上传文件最多等待两小时，服务重启会清空暂存。白板只保存数据，原文件保留，重名自动加序号。

局域网页使用同一套教师操作格式直接请求白板的 `/api/filebegin`、`filechunk`、`filefinish`、`filestatus` 和 `filecancel`。已配对的连接使用本地会话。学校账号登录的原生端先通过签名请求 `POST /api/filefeatures`，验证收到 `file1` 后走直连。直连保存成功时 `filefinish` 已提交到白板 Windows「下载」，`filestatus` 返回 `saved`。局域网直传的单文件上限为 2048 MiB，分块仍为最多 1 MiB，文件长度及偏移允许十位十进制数。学校中转的单文件上限为 512 MiB。直连凭据可续期，文件编号保存在同一台白板上。上传开始后沿原路径完成；手动重发前可先核对白板下载目录。浏览器中的学校工作台继续通过 HTTPS 中转。

`POST /b/{room}/api/inboxdelete` 正文为消息序号。删除仅影响当前教师账号的收件列表，其他账号继续可见。`scene` 正文 `J` 清空白板当次图片记录，并退出正在展示的图片。

### 学校账号自动直连及异地拖图

- `POST /b/{room}/api/plan` 的 `lan1` 请求使用学校教师令牌。服务检查班级权限、白板租约和免打扰时段，将申请交给该教室的白板。白板回传 `L1|授权编号|十六进制密钥|局域网 IPv4…`。控制端只在内存保存凭据，白板授权最多 30 秒，接收端重新注册时撤销旧授权。
- 原生端在候选 IPv4 的 TCP 18765 端口尝试签名的 `POST /api/status`，确认回执签名后再发送数据。直连请求含 `X-Lan-Grant`、`X-Lan-Sequence` 和 `X-Lan-Mac`。MAC 为 HMAC-SHA256，输入为 `request|授权编号|序号|操作|修订值|正文 SHA-256 十六进制`，缺少修订值时用 `-1`。响应签名输入为 `response|授权编号|序号|HTTP 状态码|正文 SHA-256 十六进制`。序号防重放。HTTP 明文正文与手动配对直连一致，学校令牌不经过该连接。
- 局域网与学校服务各自维护修订值。已确认使用局域网修订值的写操作发生断线时需要重新读取状态，不用另一条链路重复发送。服务器存储的收件、回复、Bark、投递文件和实时通话信令继续通过原有接口。
- 异地拖图使用 `wss://服务器/b/{room}/api/photo-ws`。原生端发送 `X-Board-Key`，同源网页通过子协议 `cb-photo-v1` 及现有教师令牌鉴权。服务接受后发送文本 `photo1`。每条位置帧为 9 字节，先为 4 字节大端修订值，再为 `P` 和两个小端有符号 16 位相对位移。响应为 `HTTP 状态码|命令结果`。服务按现有教室授权和白板回执交付，套接字无法升级时可使用原 `scene` 接口。已发出但未确认的位移不自动重发。

### 即时媒体续传

- 教师端通过空正文 `POST /api/uploadfeatures` 或 `POST /b/{room}/api/uploadfeatures` 探测能力。新版白板返回 `B1|upload1`。短时切网时，学校账号已开始的上传可在直连与中转之间继续。
- 续传包发到已有 `scene` 接口。27 字节包头依次为 `U`、阶段 `B` 或 `D`、媒体类型、随机 16 字节上传编号、32 位小端总长度及偏移。媒体类型 `P` 为 JPEG，`A` 为 WAV 或 CBAD，`V` 为现有配图语音指令。开始包不带内容，数据包最多 256 KiB。单份媒体最多 64 MiB。
- `U1|偏移` 表示白板已收到的字节数，`U2|总长度` 表示完整提交。重复分块返回已确认进度。白板验证内容且展示修订值仍有效后只提交一次。已完成的上传编号保留回执；过期、白板重启或原展示已变时，续传需要重新发起。白板内存状态在最近一块上传后的三分钟内有效。
- 瞬时失败时，控制端保留同一个上传编号并重试该分块约 45 秒。声音监听重连只请求恢复后的实时音频，清除教师端尚未播放的缓存。既有文件投递、定时任务和有效期补送协议继续使用自己的接口。
