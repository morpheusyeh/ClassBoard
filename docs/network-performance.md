# 从 Xray-core 的 XHTTP 看 ClassBoard 实时性能

研究范围是 Xray-core 的 XHTTP 传输实现。源码通过 GitHub 读取，文中对 ClassBoard 的建议根据自身的应用流量和部署方式提出。

## 可应用的设计

| XHTTP 机制 | ClassBoard 的用法 | 衡量方式 |
| --- | --- | --- |
| XHTTP 可将上传与下载拆为不同方向的 HTTP 请求，也可单独指定下载传输参数。 | 继续独立拉取白板预览和双路监听。通话沿用 WebRTC 与既有 HTTPS 音频、视频分通道，保留分通道不可用时的合并媒体回退。控制和回执保持小报文。 | 限速场景同时记录首帧、键鼠回执和音频断续，检查持续视频下载是否拖慢输入。 |
| XMUX 对连接数量、并发、可复用请求数、存活时间和保活有独立约束。 | iOS 复用各功能已创建的 `URLSession`，每个预览只保持一个画面请求在途。实际间隔包含请求耗时。现有 Nginx HTTP/2 反代可继续复用同一个公网 HTTPS 入口。 | 记录 HTTP 协议版本、连接复用、请求数和服务端排队时长。HTTP/2 跑在 TCP 上，丢包仍可能影响同一连接上的多个流。 |
| XHTTP 对单次 POST 大小、POST 间隔和服务端等待队列设上限。 | 避免继续堆积过期帧或过期的交互请求。屏幕预览优先获取最新画面，静止画面使用帧去重。实时音频保留短预缓冲，并限制积压时长。 | 测量画面流量、丢帧后的恢复时长和音频排队时长。带宽不足时关注实时延迟与连续性。 |

XHTTP 的配置字段见 [SplitHTTP 配置](https://github.com/XTLS/Xray-core/blob/main/transport/internet/splithttp/config.proto#L16-L38)，连接复用及不同 HTTP 版本在 [dialer.go](https://github.com/XTLS/Xray-core/blob/main/transport/internet/splithttp/dialer.go#L43-L79) 和 [下载路径选择](https://github.com/XTLS/Xray-core/blob/main/transport/internet/splithttp/dialer.go#L351-L398) 中实现。服务端按配置创建上传队列，见 [hub.go](https://github.com/XTLS/Xray-core/blob/main/transport/internet/splithttp/hub.go#L45-L92)。

## 本轮对 iOS 的实现

- 学校 HTTPS 白板预览优先请求二进制帧。iOS、Android 和 Windows 教师端确认新服务端支持后，请求 `hdframe3|<帧标识>` 取得原尺寸。旧端沿用 `hdframe2|<帧标识>`。变化帧直接传二进制 JPEG，避免 Base64 的体积和解码开销。收到 `F3|same` 保留现有图像，既有 `hdframe` 接口作为旧部署回退。局域网展示走原有 `display`。
- 图片拉取串行。普通观看时，每次响应完成约 450 ms 后发起下一次请求，连续收到相同帧时放慢到 750 ms。开启桌面操控时约 220 ms 后拉取下一帧，按实际请求耗时决定最终帧率。
- 发生短暂网络中断时保留最后一帧，并用 0.6、1.2、2.4 秒阶梯间隔重试。界面显示「正在重连」。服务端明确停止或拒绝访问后结束预览。iOS 监听单独轮询，网络耗时计入轮询间隔。初始积累 300 毫秒实际 PCM；播空后以 100 毫秒为步长增加缓冲，最多 800 毫秒。较短音频到时起播，切换音源时清空旧数据。

## 如何验证是否更流畅

在同一款 iPhone、相同白板分辨率和测试教室内，对照旧版与新版，各做正常网络和限速、加延迟测试。记录静止课件 30 秒的下载字节和请求数、滚动课件后的首帧耗时、桌面输入到画面出现的时延、音频断续次数及断网重连是否恢复。按 10 次重复报告中位数与第 95 百分位。真机测量后再判断是否有必要试验 HTTP/3、调整码率或进一步降低刷新频率。

[协议与兼容性](protocol.md) · [测试与验收](verification.md)
