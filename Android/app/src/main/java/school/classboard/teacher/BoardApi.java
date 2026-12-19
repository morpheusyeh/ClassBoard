// 统一处理学校 HTTPS 中转与白板局域网直连通信。
// 支持同网探测与 HMAC-SHA256 签名直连、分块续传、文件投递、差分高清预览、收件箱及实时通话。
package school.classboard.teacher;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.os.SystemClock;
import android.util.Base64;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

final class BoardApi {
    static final int LOCAL_REVISION_BASE = 1_000_000_000;
    static final int FILE_CHUNK_SIZE = 1_048_576;
    static final long FILE_LIMIT_LOCAL = 2048L * FILE_CHUNK_SIZE;
    static final long FILE_LIMIT_RELAY = 512L * FILE_CHUNK_SIZE;

    final String base, token;

    private static final ConcurrentHashMap<String, LocalGrant> LOCAL_GRANTS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long> NEXT_LOCAL_PROBE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long> RETRY_INBOX_HEADS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Integer> PREVIEW_LEVELS = new ConcurrentHashMap<>();
    private static volatile boolean cbadOk = true;

    BoardApi(String base, String token) {
        this.base = base == null ? "" : base;
        this.token = token == null ? "" : token;
    }

    static BoardApi forConnection(BoardSession.Connection conn) {
        if (conn == null) return new BoardApi("", "");
        if (conn.isSchool()) {
            String origin = conn.serverOrigin();
            return new BoardApi(origin == null ? "" : origin, conn.token);
        }
        return new BoardApi(conn.base, conn.token);
    }

    static void clearLocalRoute(String roomBase) {
        if (roomBase == null) return;
        LOCAL_GRANTS.remove(roomBase);
        NEXT_LOCAL_PROBE.remove(roomBase);
    }

    static final class LocalGrant {
        final String id;
        final byte[] key;
        final String account;
        final String address;
        final long expiresAt;
        private int sequence;

        LocalGrant(String id, byte[] key, String account, String address) {
            this.id = id;
            this.key = key;
            this.account = account;
            this.address = address;
            this.expiresAt = SystemClock.elapsedRealtime() + 23_000L;
        }

        synchronized int nextSeq() {
            return ++sequence;
        }
    }

    static class Failure extends IOException {
        final int code;
        final String rawBody;

        Failure(int c, String body) {
            super(translateError(c, body));
            this.code = c;
            this.rawBody = body == null ? "" : body.trim();
        }

        boolean retryableUpload() {
            return code == 408 || code == 503 || (code == 409 && "changed".equals(rawBody));
        }

        private static String translateError(int c, String body) {
            String b = body == null ? "" : body.trim();
            switch (b) {
                case "input-blocked": return "Windows 拒绝了这次操作，请检查白板是否处于锁屏或管理员窗口。";
                case "expired": return "操作已过期，请核对画面后重试。";
                case "remote-stopped": return "白板端已停止远程桌面操控。";
                case "offline": return "本教室白板离线，消息未发送。";
                case "quiet": return "教室处于免打扰时段。";
                case "unconfirmed": return "未收到白板确认，请先查看教室状态。";
                case "voice": return "请在白板点「测试中文朗读」，检查是否安装了中文文本转语音。";
                case "sound": return "请在 Windows 声音设置中选择白板扬声器或 HDMI 输出。";
                case "plan-changed": return "其他教师刚修改了队列或设置，请刷新后重试。";
                case "file-name": return "文件名不适用于 Windows，请重命名后再发送。";
                case "file-busy": return "这个教室还有文件等待保存，请稍后重试。";
                case "storage": return "白板无法保存文件，请检查磁盘空间和文件夹权限。";
                case "source-missing": return "原消息已过期，无法回复。";
                case "reply-in-progress": return "正在等待白板确认，请稍后查看回复记录。";
                case "reply-record": return "白板已展示，回复记录暂未保存。";
                case "upload-expired": return "续传已过期，请重新发送。";
                case "upload-changed": return "白板展示已改变，请重新发送。";
                case "camera-off": return "白板当前未启用摄像头。";
                case "busy": return "其他教师正在通话。";
                case "not-ready": return "白板离线或通话组件尚未就绪。";
                default:
                    if (c == 403) return "登录失效或教室未授权，请重新登录。";
                    if (c == 409) return "画面或白板状态已改变，请重试。";
                    if (c == 415) return "白板不支持该媒体格式。";
                    if (c == 429) return "操作频繁，请稍后再试。";
                    return "服务器未完成操作（" + c + "）";
            }
        }
    }

    static final class PreviewResult {
        static final int KIND_IMAGE = 1, KIND_UNCHANGED = 2, KIND_IDLE = 3, KIND_STOPPED = 4;
        final int kind;
        final Bitmap bitmap;
        final String hash;
        // F1/F3 的界面读数在收完响应时采样，未计入后续解码。调速另计完整周期。
        final int elapsedMs;

        PreviewResult(int kind, Bitmap bitmap, String hash, int elapsedMs) {
            this.kind = kind;
            this.bitmap = bitmap;
            this.hash = hash;
            this.elapsedMs = elapsedMs;
        }
    }

    static final class InboxItem {
        final long id;
        final long timeSec;
        final String text;
        final boolean hasImage;
        final BoardSession.Connection source;

        InboxItem(long id, long timeSec, String text, boolean hasImage, BoardSession.Connection source) {
            this.id = id;
            this.timeSec = timeSec;
            this.text = text;
            this.hasImage = hasImage;
            this.source = source;
        }
    }

    static final class ReplyRecord {
        final long id;
        final String sourceId;
        final long timeSec;
        final boolean fullScreen;
        final Long readAt;
        final String text;

        ReplyRecord(long id, String sourceId, long timeSec, boolean fullScreen, Long readAt, String text) {
            this.id = id;
            this.sourceId = sourceId;
            this.timeSec = timeSec;
            this.fullScreen = fullScreen;
            this.readAt = readAt;
            this.text = text;
        }

        String deliveryLabel() {
            if (fullScreen) return "已展示";
            if (readAt == null) return "已读状态未知";
            return readAt > 0 ? "已读" : "未读";
        }
    }

    static final class PlaybackEntry {
        final long serial, startSec, endSec;
        final String title, detail, text;

        PlaybackEntry(long serial, long startSec, long endSec, String title, String detail, String text) {
            this.serial = serial;
            this.startSec = startSec;
            this.endSec = endSec;
            this.title = title;
            this.detail = detail;
            this.text = text;
        }

        static PlaybackEntry parse(String line, boolean detailed) {
            String[] f = line.split("\\|", -1);
            if (f.length != (detailed ? 12 : 7)) return null;
            try {
                long serial = Long.parseLong(f[0]);
                long start = Long.parseLong(f[1]);
                long end = Long.parseLong(f[2]);
                int st = Integer.parseInt(f[3]);
                if (st < 1 || st > 5) return null;
                String kind;
                switch (f[4]) {
                    case "read": kind = "文字朗读"; break;
                    case "audio": kind = "语音播放"; break;
                    case "text": kind = "文字展示"; break;
                    case "photo": kind = "图片展示"; break;
                    default: return null;
                }
                String[] styles = {"", "保留画面朗读", "配图讲解", "插播朗读"};
                String style = "";
                if (detailed) {
                    int idx = Integer.parseInt(f[6]);
                    if (idx >= 0 && idx < styles.length) style = styles[idx];
                }
                boolean display = "text".equals(f[4]) || "photo".equals(f[4]);
                String[] states = {"", "播放中", display ? "已展示" : "已完整播放", "已中断", "结束情况未知", "播放失败"};
                String title = "#" + serial + " · " + (f[5].isEmpty() ? "即时" : "定时") + " · " + (style.isEmpty() ? kind : style) + " · " + states[st];
                java.text.DateFormat df = java.text.DateFormat.getDateTimeInstance();
                StringBuilder detail = new StringBuilder();
                detail.append(display ? "展示 " : "开始 ").append(df.format(new Date(start * 1000L)));
                if (!display && end > 0) detail.append("\n结束 ").append(df.format(new Date(end * 1000L)));
                if (!f[5].isEmpty()) detail.append("\n任务编号 ").append(f[5]);
                String body;
                if (detailed) {
                    body = new String(Base64.decode(f[11], Base64.DEFAULT), StandardCharsets.UTF_8);
                    long cnt = Long.parseLong(f[7]);
                    if (cnt > 0) detail.append("\n设定播放 ").append(cnt).append(" 遍");
                    long ms = Long.parseLong(f[8]);
                    if (ms > 0) detail.append(String.format(Locale.US, "\n单遍时长 %.1f 秒", ms / 1000.0));
                    if ("1".equals(f[9])) detail.append("\n原因：语音合成失败");
                    else if ("2".equals(f[9])) detail.append("\n原因：音频输出失败");
                    else if ("3".equals(f[9])) detail.append("\n原因：音频解码失败");
                    if ("1".equals(f[10]) && !body.isEmpty()) detail.append("\n旧版文字摘要");
                } else {
                    body = f[6];
                }
                return new PlaybackEntry(serial, start, end, title, detail.toString(), body);
            } catch (Exception e) {
                return null;
            }
        }
    }

    static String origin(String input) throws Exception {
        String s = input.trim();
        URI u = new URI(s.contains("://") ? s : "https://" + s);
        if (!"https".equalsIgnoreCase(u.getScheme()) || u.getHost() == null || u.getUserInfo() != null
                || u.getPort() == 0 || u.getPort() > 65535 || u.getQuery() != null || u.getFragment() != null
                || !u.getPath().matches("/?|/android/?|/teacher/?|/b/[a-z0-9][a-z0-9-]{0,30}/?")) {
            throw new IOException("请输入学校 HTTPS 服务器地址，可包含端口。");
        }
        return "https://" + u.getRawAuthority();
    }

    static byte[] bytes(String s) {
        return s == null ? new byte[0] : s.getBytes(StandardCharsets.UTF_8);
    }

    static String form(String s) throws Exception {
        return URLEncoder.encode(s, "UTF-8");
    }

    static byte[] join(String head, byte[] data) {
        byte[] prefix = bytes(head);
        byte[] out = new byte[prefix.length + data.length];
        System.arraycopy(prefix, 0, out, 0, prefix.length);
        System.arraycopy(data, 0, out, prefix.length, data.length);
        return out;
    }

    private static byte[] hmacSha256(byte[] key, byte[] message) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(message);
    }

    private static byte[] httpExchange(String urlStr, String method, byte[] body, String contentType,
                                       String token, String revision, String sid,
                                       Map<String, String> extraHeaders, int connectMs, int readMs, int maxBytes) throws Exception {
        if (!IntegrityGuard.isVerified()) throw new IOException("客户端完整性校验失败。");
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(connectMs);
            conn.setReadTimeout(readMs);
            conn.setRequestMethod(method);
            conn.setUseCaches(false);
            conn.setRequestProperty("X-Board-Client", "1");
            if (token != null && !token.isEmpty()) conn.setRequestProperty("X-Board-Key", token);
            if (revision != null) conn.setRequestProperty("X-Board-Revision", revision);
            if (sid != null) conn.setRequestProperty("X-Device-Session", sid);
            if (extraHeaders != null) {
                for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                    conn.setRequestProperty(e.getKey(), e.getValue());
                }
            }
            if ("POST".equals(method)) {
                byte[] payload = body == null ? new byte[0] : body;
                conn.setDoOutput(true);
                if (contentType != null) conn.setRequestProperty("Content-Type", contentType);
                conn.setFixedLengthStreamingMode(payload.length);
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(payload);
                }
            }
            int code = conn.getResponseCode();
            if (sid != null && code == 204) {
                try (InputStream ignored = conn.getInputStream()) {} catch (Exception ignored2) {}
                return new byte[0];
            }
            boolean keep = false;
            try (InputStream in = code == 200 ? conn.getInputStream() : conn.getErrorStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                if (in != null) {
                    while ((n = in.read(buf)) != -1) {
                        if (out.size() + n > maxBytes) throw new IOException("服务器响应过大");
                        out.write(buf, 0, n);
                    }
                }
                if (code != 200) {
                    String reason = out.toString("UTF-8");
                    if (sid != null && code == 410) throw new IOException("白板未在线、通话组件未就绪，或通话已结束。");
                    throw new Failure(code, reason);
                }
                keep = true;
                return out.toByteArray();
            } finally {
                if (!keep) conn.disconnect();
            }
        } catch (Exception e) {
            conn.disconnect();
            throw e;
        }
    }

    // 通过学校临时授信向局域网白板发送 HMAC-SHA256 签名请求，并验签响应防止伪造。
    private static byte[] localExchange(LocalGrant grant, String action, byte[] body, Integer revision, int timeoutMs) throws Exception {
        int serial = grant.nextSeq();
        byte[] payload = body == null ? new byte[0] : body;
        String prefix = "request|" + grant.id + "|" + serial + "|" + action + "|" + (revision == null ? -1 : revision) + "|";
        String sigHex = BoardSession.toHex(hmacSha256(grant.key, bytes(prefix + BoardSession.sha256Hex(payload))));
        HttpURLConnection conn = (HttpURLConnection) new URL(grant.address + "/api/" + action).openConnection();
        boolean verified = false;
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(Math.min(1200, timeoutMs));
            conn.setReadTimeout(timeoutMs);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setUseCaches(false);
            conn.setRequestProperty("X-Board-Client", "1");
            conn.setRequestProperty("X-Lan-Grant", grant.id);
            conn.setRequestProperty("X-Lan-Sequence", Integer.toString(serial));
            conn.setRequestProperty("X-Lan-Mac", sigHex);
            if (revision != null) conn.setRequestProperty("X-Board-Revision", Integer.toString(revision));
            conn.setFixedLengthStreamingMode(payload.length);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(payload);
            }
            int code = conn.getResponseCode();
            int length = conn.getContentLength();
            if (length > 4 * 1024 * 1024) throw new IOException("白板响应过大");
            ByteArrayOutputStream out = new ByteArrayOutputStream(length >= 0 ? length : 8192);
            try (InputStream in = code == 200 ? conn.getInputStream() : conn.getErrorStream()) {
                if (in != null) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        if (out.size() + n > 4 * 1024 * 1024) throw new IOException("白板响应过大");
                        out.write(buf, 0, n);
                    }
                }
            }
            byte[] resp = out.toByteArray();
            String proof = conn.getHeaderField("X-Lan-Mac");
            byte[] sig = BoardSession.fromHex(proof);
            if (sig == null || sig.length != 32) throw new IOException("局域网连接已失效。请重试。");
            byte[] expected = hmacSha256(grant.key, bytes("response|" + grant.id + "|" + serial + "|" + code + "|" + BoardSession.sha256Hex(resp)));
            if (!Arrays.equals(sig, expected)) throw new IOException("局域网连接已失效。请重试。");
            if (code != 200) throw new Failure(code, new String(resp, StandardCharsets.UTF_8));
            verified = true;
            return resp;
        } finally {
            // 仅读完且验签成功才允许连接池复用。下一次请求仍生成独立序号并双向验签。
            if (!verified) conn.disconnect();
        }
    }

    private static LocalGrant resolveLocalRoute(BoardSession.Connection conn, boolean cachedOnly) {
        if (conn == null || !conn.isSchool() || conn.token.isEmpty()) return null;
        long now = SystemClock.elapsedRealtime();
        LocalGrant cached = LOCAL_GRANTS.get(conn.base);
        if (cached != null && cached.account.equals(conn.token) && cached.expiresAt > now) return cached;
        if (cachedOnly) return null;
        Long nextAt = NEXT_LOCAL_PROBE.get(conn.base);
        if (nextAt != null && now < nextAt) return null;
        try {
            byte[] raw = httpExchange(conn.base + "/api/plan", "POST", bytes("lan1"), "text/plain; charset=utf-8",
                    conn.token, null, null, null, 1500, 2000, 4096);
            String[] fields = new String(raw, StandardCharsets.UTF_8).split("\\|");
            if (fields.length < 4 || !"L1".equals(fields[0]) || fields[1].length() != 32 || fields[2].length() != 64) {
                NEXT_LOCAL_PROBE.put(conn.base, now + 12_000L);
                return null;
            }
            byte[] key = BoardSession.fromHex(fields[2]);
            if (BoardSession.fromHex(fields[1]) == null || key == null) {
                NEXT_LOCAL_PROBE.put(conn.base, now + 12_000L);
                return null;
            }
            int maxHosts = Math.min(fields.length, 7);
            for (int i = 3; i < maxHosts; i++) {
                String host = fields[i].trim();
                if (host.startsWith("100.")) continue;
                try {
                    BoardSession.Connection cand = BoardSession.Connection.parse(host, "00000000");
                    if (!cand.isLan()) continue;
                    LocalGrant grant = new LocalGrant(fields[1], key, conn.token, cand.base);
                    localExchange(grant, "status", new byte[0], null, 450);
                    LOCAL_GRANTS.put(conn.base, grant);
                    NEXT_LOCAL_PROBE.put(conn.base, now);
                    return grant;
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
        NEXT_LOCAL_PROBE.put(conn.base, SystemClock.elapsedRealtime() + 12_000L);
        return null;
    }

    private static byte[] advanceLocalRevision(byte[] data) {
        String s = new String(data, StandardCharsets.UTF_8);
        String[] p = s.split("\\|");
        if (p.length == 2 && ("idle".equals(p[0]) || "text".equals(p[0]) || "read".equals(p[0])
                || "photo".equals(p[0]) || "audio".equals(p[0]))) {
            try {
                int rev = Integer.parseInt(p[1]);
                return bytes(p[0] + "|" + (rev + LOCAL_REVISION_BASE));
            } catch (Exception ignored) {}
        }
        return data;
    }

    // 学校账号通用接口
    String post(String path, byte[] data, String revision) throws Exception {
        boolean isForm = "/account/login".equals(path)
                || "/account/register".equals(path)
                || "/account/create-room".equals(path)
                || "/account/rename-room".equals(path)
                || "/account/board-password".equals(path)
                || "/account/delete-room".equals(path);
        String ct = isForm ? "application/x-www-form-urlencoded" : "application/octet-stream";
        return new String(httpExchange(base + path, "POST", data, ct, token, revision, null, null, 10000, 30000, 262144), StandardCharsets.UTF_8);
    }

    static String login(String origin, String user, String password) throws Exception {
        String body = "user=" + form(user.trim()) + "&password=" + form(password);
        String token = new BoardApi(origin, "").post("/account/login", bytes(body), null).trim();
        if (!token.matches("[a-f0-9]{32}")) throw new IOException("服务器登录响应无效。");
        return token;
    }

    // 教师自助注册：与服务端保持一致的账号与密码校验，并把 409/400/429 转成可读提示。
    static String register(String origin, String user, String password) throws Exception {
        String u = user == null ? "" : user.trim().toLowerCase(java.util.Locale.ROOT);
        if (!u.matches("[a-z0-9][a-z0-9-]{0,30}") || "admin".equals(u)) {
            throw new IOException("账号需为 1–31 位小写字母、数字或连字符，不能使用 admin。");
        }
        if (password == null || password.codePointCount(0, password.length()) < 10
                || password.getBytes(StandardCharsets.UTF_8).length > 128) {
            throw new IOException("密码至少 10 位且不超过 128 字节。");
        }
        String body = "user=" + form(u) + "&password=" + form(password);
        try {
            String token = new BoardApi(origin, "").post("/account/register", bytes(body), null).trim();
            if (!token.matches("[a-f0-9]{32}")) throw new IOException("服务器注册响应无效。");
            return token;
        } catch (Failure e) {
            if (e.code == 409 || "exists".equals(e.rawBody)) throw new IOException("该教师账号已被占用，请更换账号名。");
            if (e.code == 429 || "wait".equals(e.rawBody)) throw new IOException("操作过于频繁，请稍后再试。");
            if (e.code == 400 || "invalid".equals(e.rawBody)) throw new IOException("账号或密码格式无效（账号限小写字母、数字或连字符，密码至少 10 位）。");
            throw e;
        }
    }

    static void logoutAsync(String origin, String token) {
        if (origin == null || origin.isEmpty() || token == null || token.isEmpty()) return;
        Thread t = new Thread(() -> {
            try {
                httpExchange(origin + "/account/logout", "POST", new byte[0], "text/plain; charset=utf-8",
                        token, null, null, null, 5000, 8000, 1024);
            } catch (Exception ignored) {}
        }, "ClassBoard-logout");
        t.setDaemon(true);
        t.start();
    }

    static ArrayList<BoardSession.Connection> fetchRooms(String origin, String token, Map<String, String> aliases) throws Exception {
        String raw = new BoardApi(origin, token).post("/account/rooms", new byte[0], null);
        ArrayList<BoardSession.Connection> out = new ArrayList<>();
        for (String row : raw.split("\n")) {
            String[] p = row.split("\t", 2);
            if (p.length >= 1 && p[0].matches("[a-z0-9][a-z0-9-]{0,30}")) {
                String roomBase = origin + "/b/" + p[0];
                String name = (p.length == 2 && !p[1].trim().isEmpty()) ? p[1].trim() : p[0];
                String alias = aliases != null ? aliases.get(roomBase) : "";
                out.add(new BoardSession.Connection(roomBase, "", token, name, alias == null ? "" : alias));
            }
        }
        return out;
    }

    static String fetchWho(String origin, String token) throws Exception {
        return new BoardApi(origin, token).post("/account/who", new byte[0], null).trim();
    }

    // 返回当前教师名下（owner）可编辑的教室编号；旧服务端返回 404 时降级为空集。
    static Set<String> fetchOwnedRooms(String origin, String token) throws Exception {
        Set<String> ids = new HashSet<>();
        try {
            String raw = new BoardApi(origin, token).post("/account/owned-rooms", new byte[0], null);
            for (String row : raw.split("\n")) {
                String[] p = row.split("\t", 2);
                if (p.length >= 1 && p[0].matches("[a-z0-9][a-z0-9-]{0,30}")) ids.add(p[0]);
            }
            return ids;
        } catch (Failure e) {
            if (e.code == 404) return ids;
            throw e;
        }
    }

    // 教师名下教室同步接口：createRoom 原子写入归属与白板密码（至少 10 位）；renameRoom / saveBoardPassword / deleteRoom 均由服务端校验归属权。
    static void createRoom(String origin, String token, String id, String label, String password) throws Exception {
        String cleanId = id == null ? "" : id.trim().toLowerCase(java.util.Locale.ROOT);
        String cleanLabel = label == null ? "" : label.trim();
        if (!cleanId.matches("[a-z0-9][a-z0-9-]{0,30}")) {
            throw new IOException("教室编号需为 1–31 位小写字母、数字或连字符。");
        }
        if (cleanLabel.isEmpty()) throw new IOException("请输入教室名称。");
        if (password == null || password.codePointCount(0, password.length()) < 10
                || password.getBytes(StandardCharsets.UTF_8).length > 128) {
            throw new IOException("白板登录密码至少 10 位且不超过 128 字节。");
        }
        String body = "id=" + form(cleanId) + "&label=" + form(cleanLabel) + "&password=" + form(password);
        try {
            new BoardApi(origin, token).post("/account/create-room", bytes(body), null);
        } catch (Failure e) {
            if (e.code == 409 || "exists".equals(e.rawBody)) throw new IOException("该教室编号已被占用，请更换编号。");
            if (e.code == 429 || "wait".equals(e.rawBody)) throw new IOException("操作过于频繁，请稍后再试。");
            if (e.code == 400 || "invalid".equals(e.rawBody)) throw new IOException("教室编号、名称或密码格式无效（密码至少 10 位）。");
            throw e;
        }
    }

    static void renameRoom(String origin, String token, String id, String label) throws Exception {
        String cleanLabel = label == null ? "" : label.trim();
        if (cleanLabel.isEmpty()) throw new IOException("请输入新的教室名称。");
        String body = "id=" + form(id) + "&label=" + form(cleanLabel);
        try {
            new BoardApi(origin, token).post("/account/rename-room", bytes(body), null);
        } catch (Failure e) {
            if (e.code == 403 || "denied".equals(e.rawBody)) throw new IOException("仅教室创建者可修改服务端名称。");
            if (e.code == 404 || "room".equals(e.rawBody)) throw new IOException("服务端未找到该教室。");
            throw e;
        }
    }

    static void saveBoardPassword(String origin, String token, String id, String password) throws Exception {
        if (password == null || password.codePointCount(0, password.length()) < 10
                || password.getBytes(StandardCharsets.UTF_8).length > 128) {
            throw new IOException("白板登录密码至少 10 位且不超过 128 字节。");
        }
        String body = "id=" + form(id) + "&password=" + form(password);
        try {
            new BoardApi(origin, token).post("/account/board-password", bytes(body), null);
        } catch (Failure e) {
            if (e.code == 403 || "denied".equals(e.rawBody)) throw new IOException("仅教室创建者可重置白板登录密码。");
            if (e.code == 429 || "wait".equals(e.rawBody)) throw new IOException("操作过于频繁，请稍后再试。");
            if (e.code == 400 || "invalid".equals(e.rawBody)) throw new IOException("白板密码格式无效（至少 10 位）。");
            throw e;
        }
    }

    static void deleteRoom(String origin, String token, String id) throws Exception {
        String body = "id=" + form(id);
        try {
            new BoardApi(origin, token).post("/account/delete-room", bytes(body), null);
        } catch (Failure e) {
            if (e.code == 403 || "denied".equals(e.rawBody)) throw new IOException("仅教室创建者可删除该教室。");
            if (e.code == 404 || "room".equals(e.rawBody)) throw new IOException("服务端未找到该教室。");
            throw e;
        }
    }

    static String pairLan(BoardSession.Connection lanConn) throws Exception {
        byte[] raw = httpExchange(lanConn.base + "/api/pair", "POST", bytes(lanConn.pin),
                "text/plain; charset=utf-8", "", null, null, null, 5000, 10000, 1024);
        String tok = new String(raw, StandardCharsets.UTF_8).trim();
        if (!tok.matches("[a-f0-9]{32}")) throw new IOException("未收到有效配对确认。");
        return tok;
    }

    // 返回 null 表示旧服务端无此接口（404），抛出异常表示网络错误不可推进游标。
    static Map<String, Long> inboxHeads(String origin, String token) throws Exception {
        Long retryAt = RETRY_INBOX_HEADS.get(origin);
        if (retryAt != null && SystemClock.elapsedRealtime() < retryAt) return null;
        try {
            byte[] raw = httpExchange(origin + "/account/inbox-heads", "POST", new byte[0],
                    "text/plain; charset=utf-8", token, null, null, null, 4000, 6000, 131072);
            LinkedHashMap<String, Long> heads = new LinkedHashMap<>();
            String text = new String(raw, StandardCharsets.UTF_8);
            for (String row : text.split("\n")) {
                if (row.trim().isEmpty()) continue;
                String[] f = row.split("\t");
                if (f.length != 2) return null;
                long seq = Long.parseLong(f[1].trim());
                if (seq < 0) return null;
                heads.put(f[0], seq);
            }
            return heads;
        } catch (Failure f) {
            if (f.code == 404) {
                RETRY_INBOX_HEADS.put(origin, SystemClock.elapsedRealtime() + 300_000L);
                return null;
            }
            throw f;
        }
    }

    static String[] fetchVersions(BoardSession.Connection conn) {
        if (conn == null) return new String[]{"未连接", "未选择教室"};
        String serverText = "局域网直连";
        if (conn.isSchool()) {
            String origin = conn.serverOrigin();
            try {
                byte[] raw = httpExchange(origin + "/version", "GET", null, null, "", null, null, null, 5000, 8000, 4096);
                String v = new String(raw, StandardCharsets.UTF_8).trim();
                serverText = v.isEmpty() ? "在线" : ("在线 · v" + v);
            } catch (Exception e) {
                serverText = "离线或无法连接";
            }
        }
        String boardText;
        try {
            String raw = callText(conn, "boardversion", new byte[0], null, true, true).trim();
            if ("offline".equals(raw)) boardText = "离线";
            else if (raw.isEmpty() || "unknown".equals(raw)) boardText = "在线 · 旧版白板（未上报）";
            else boardText = "在线 · v" + raw;
        } catch (Exception e) {
            try {
                String st = callText(conn, "status", new byte[0], null, true, true);
                String kind = st.split("\\|")[0];
                boardText = "offline".equals(kind) ? "离线" : "在线 · 版本未知";
            } catch (Exception e2) {
                boardText = "状态获取失败";
            }
        }
        return new String[]{serverText, boardText};
    }

    // 统一教室动作执行：支持学校 HTTPS 与同网签名直连，自动区分超时与修订号。
    static byte[] exchangeRoom(BoardSession.Connection conn, String action, byte[] body, Integer revision,
                               String channel, boolean observing, boolean allowLocal) throws Exception {
        if (conn == null) throw new IOException("未选择教室");
        byte[] payload = body == null ? new byte[0] : body;
        boolean interactive = "scene".equals(action) && payload.length > 0 && payload[0] == 77;
        boolean isUpload = "scene".equals(action) && payload.length > 0 && payload[0] == 85;
        if (allowLocal && "api".equals(channel) && conn.isSchool()) {
            boolean localRev = revision != null && revision >= LOCAL_REVISION_BASE;
            boolean eligible = localRev || (revision == null && ("status".equals(action) || "plan".equals(action)
                    || "scene".equals(action) || "addtask".equals(action) || "hide".equals(action)
                    || "receiptdetails".equals(action) || "boardversion".equals(action)));
            if (eligible) {
                LocalGrant grant = resolveLocalRoute(conn, interactive);
                if (grant != null) {
                    String route = "receiptdetails".equals(action) ? "plan" : action;
                    byte[] localBody = "receiptdetails".equals(action) ? bytes("receipts2") : payload;
                    Integer lRev = revision == null ? null : (revision - LOCAL_REVISION_BASE);
                    try {
                        byte[] resp = localExchange(grant, route, localBody, lRev, interactive ? 2000 : (observing ? 3000 : 10000));
                        if ("status".equals(action) || "scene".equals(action)) return advanceLocalRevision(resp);
                        return resp;
                    } catch (Failure f) {
                        throw f;
                    } catch (Exception ex) {
                        if (LOCAL_GRANTS.get(conn.base) == grant) {
                            LOCAL_GRANTS.remove(conn.base);
                            NEXT_LOCAL_PROBE.put(conn.base, SystemClock.elapsedRealtime() + 4000L);
                        }
                        // 点击可能已执行但回执丢失，不能切到中转再发同一条输入。
                        if (interactive || (!"status".equals(action) && !observing && !isUpload)) {
                            throw new IOException("局域网连接已失效。请重试。");
                        }
                    }
                }
                if (localRev) throw new IOException("局域网连接已失效。请重试。");
            }
        }
        String url = conn.base + "/" + channel + "/" + action;
        int readMs = interactive ? 4000 : "inboximage".equals(action) ? 60000 : action.startsWith("file") ? 30000
                : observing ? ("scene".equals(action) ? 10000 : 4500) : 25000;
        int maxBytes = "inboximage".equals(action) ? 8 * 1024 * 1024 : "plan".equals(action) ? 2097155 : 262144;
        String revStr = revision == null ? null : Integer.toString(revision);
        return httpExchange(url, "POST", payload, "application/octet-stream", conn.token, revStr, null, null, interactive ? 2500 : 10000, readMs, maxBytes);
    }

    static String callText(BoardSession.Connection conn, String action, byte[] body, Integer revision,
                           boolean observing, boolean allowLocal) throws Exception {
        return new String(exchangeRoom(conn, action, body, revision, "api", observing, allowLocal), StandardCharsets.UTF_8);
    }

    static String plan(BoardSession.Connection conn, String text) throws Exception {
        return callText(conn, "plan", bytes(text), null, false, true);
    }

    static String status(BoardSession.Connection conn) throws Exception {
        return callText(conn, "status", new byte[0], null, true, true);
    }

    static void remoteInput(BoardSession.Connection conn, byte[] packet) throws Exception {
        exchangeRoom(conn, "scene", packet, null, "api", true, true);
    }

    // 增量分块续传（U 协议）：切网或短暂丢回执后按白板已确认偏移续传。
    private static void uploadMediaResumable(BoardSession.Connection conn, byte type, byte[] payload) throws Exception {
        if (payload == null || payload.length == 0 || payload.length > 64 * 1024 * 1024) {
            throw new IOException("媒体大小超出限制。");
        }
        byte[] id = new byte[16];
        new java.security.SecureRandom().nextBytes(id);
        int offset = 0;
        boolean done = false;
        int[] beginRes = sendUploadPacket(conn, buildUploadPacket((byte) 66, type, id, payload, 0, 0), payload.length);
        offset = beginRes[0];
        done = beginRes[1] != 0;
        while (!done && offset < payload.length) {
            int slice = Math.min(256 * 1024, payload.length - offset);
            int[] res = sendUploadPacket(conn, buildUploadPacket((byte) 68, type, id, payload, offset, slice), payload.length);
            if (res[0] <= offset) throw new IOException("上传进度异常，请重试。");
            offset = res[0];
            done = res[1] != 0;
        }
        if (!done || offset != payload.length) throw new IOException("白板未确认完整媒体，请重试。");
    }

    private static byte[] buildUploadPacket(byte phase, byte type, byte[] id, byte[] payload, int offset, int len) {
        byte[] pkt = new byte[3 + 16 + 8 + len];
        pkt[0] = 85; pkt[1] = phase; pkt[2] = type;
        System.arraycopy(id, 0, pkt, 3, 16);
        int total = payload.length;
        pkt[19] = (byte) (total & 255); pkt[20] = (byte) ((total >> 8) & 255);
        pkt[21] = (byte) ((total >> 16) & 255); pkt[22] = (byte) ((total >> 24) & 255);
        pkt[23] = (byte) (offset & 255); pkt[24] = (byte) ((offset >> 8) & 255);
        pkt[25] = (byte) ((offset >> 16) & 255); pkt[26] = (byte) ((offset >> 24) & 255);
        if (len > 0) System.arraycopy(payload, offset, pkt, 27, len);
        return pkt;
    }

    private static int[] sendUploadPacket(BoardSession.Connection conn, byte[] pkt, int totalLen) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 45_000L;
        long delay = 500L;
        while (true) {
            try {
                String reply = callText(conn, "scene", pkt, null, true, true);
                String[] parts = reply.split("\\|");
                if (parts.length == 2 && ("U1".equals(parts[0]) || "U2".equals(parts[0]))) {
                    int off = Integer.parseInt(parts[1]);
                    if (off >= 0 && off <= totalLen) return new int[]{off, "U2".equals(parts[0]) ? 1 : 0};
                }
                throw new IOException("上传回执无效，请重试。");
            } catch (Exception e) {
                if (e instanceof Failure && !((Failure) e).retryableUpload()) throw e;
                if (SystemClock.elapsedRealtime() >= deadline) throw e;
                Thread.sleep(delay);
                delay = Math.min(delay * 2, 3000L);
            }
        }
    }

    static String deliver(BoardSession.Connection conn, String action, byte[] data) throws Exception {
        byte[] payload = data == null ? new byte[0] : data;
        byte uploadType = 0;
        if ("photo".equals(action)) uploadType = 80;
        else if ("audio".equals(action)) uploadType = 65;
        else if ("scene".equals(action) && payload.length > 0 && payload[0] == 86) uploadType = 86;
        if (uploadType != 0) {
            try {
                String cap = callText(conn, "uploadfeatures", new byte[0], null, true, false);
                if ("B1|upload1".equals(cap)) {
                    uploadMediaResumable(conn, uploadType, payload);
                    return "ok";
                }
            } catch (Exception ignored) {}
        }
        boolean allowLocal = !"replydisplay".equals(action);
        String[] state = callText(conn, "status", new byte[0], null, true, allowLocal).split("\\|");
        if (state.length != 2 || !state[1].matches("[0-9]+")) throw new IOException("白板状态无效");
        if ("offline".equals(state[0])) throw new IOException("白板当前离线。");
        int rev = Integer.parseInt(state[1]);
        byte[] toSend = payload;
        if (cbadOk && payload.length >= 65536) {
            if ("audio".equals(action)) {
                byte[] c = BoardMedia.encodeCbad(payload, 0);
                if (c != null) toSend = c;
            } else if ("scene".equals(action) && payload.length > 46 && payload[0] == 'V' && (payload[1] == '0' || payload[1] == '1')) {
                byte[] c = BoardMedia.encodeCbad(payload, 2);
                if (c != null) {
                    toSend = new byte[2 + c.length];
                    toSend[0] = payload[0]; toSend[1] = payload[1];
                    System.arraycopy(c, 0, toSend, 2, c.length);
                }
            }
        }
        try {
            return callText(conn, action, toSend, rev, false, allowLocal);
        } catch (Failure f) {
            if (f.code == 415 && toSend != payload) {
                cbadOk = false;
                String[] s2 = callText(conn, "status", new byte[0], null, true, allowLocal).split("\\|");
                if (s2.length != 2 || !s2[1].matches("[0-9]+") || "offline".equals(s2[0])) throw new IOException("白板离线");
                return callText(conn, action, payload, Integer.parseInt(s2[1]), false, allowLocal);
            }
            throw f;
        }
    }

    static String submit(BoardSession.Connection conn, String action, byte[] payload, int expirySeconds) throws Exception {
        if (expirySeconds > 0 && conn.isSchool()) {
            exchangeRoom(conn, action, payload, expirySeconds, "later", false, false);
            return "已加入有效期队列。";
        }
        deliver(conn, action, payload);
        return "白板已确认接收。";
    }

    // 教室文件分块投递（局域网直传 2048 MiB / 学校中转 512 MiB）
    static boolean supportsLocalFiles(BoardSession.Connection conn) {
        if (conn == null) return false;
        if (conn.isLan()) return true;
        try {
            return "file1".equals(classroomFile(conn, "filefeatures", new byte[0], null, true));
        } catch (Exception e) {
            return false;
        }
    }

    static String classroomFile(BoardSession.Connection conn, String action, byte[] payload, Integer revision, boolean local) throws Exception {
        if (local && conn.isSchool()) {
            LocalGrant grant = resolveLocalRoute(conn, false);
            if (grant == null) throw new IOException("局域网连接已失效。请重试。");
            return new String(localExchange(grant, action, payload, revision, 15000), StandardCharsets.UTF_8);
        }
        return callText(conn, action, payload, revision, true, false);
    }

    // 只查询直连状态供预览调速，不能据此授予桌面权限或发起网络探测。
    static boolean hasDirectPreview(BoardSession.Connection room) {
        return room.isLan() || resolveLocalRoute(room, true) != null;
    }

    // 高清主屏幕预览：支持 hdframe5/hdframe4 差分补丁 D1 与旧版回退，记录单次取帧耗时。
    static boolean supportsOriginalPreview(BoardSession.Connection conn) {
        if (conn == null || !conn.isSchool()) return false;
        Integer cached = PREVIEW_LEVELS.get(conn.base);
        if (cached != null) return cached >= 3;
        try {
            boolean orig = "original1".equals(callText(conn, "previewquality", new byte[0], null, true, true));
            PREVIEW_LEVELS.put(conn.base, orig ? 3 : 2);
            return orig;
        } catch (Exception e) {
            // 网络超时不等同于旧版，下一次打开时重新探测。
            return false;
        }
    }

    static PreviewResult previewFrame(BoardSession.Connection conn, String lastHash, boolean original, Bitmap previous) throws Exception {
        long startMs = SystemClock.elapsedRealtime();
        if (conn.isLan()) {
            byte[] data = exchangeRoom(conn, "plan", bytes("display"), null, "api", true, true);
            int elapsed = (int) Math.max(0, SystemClock.elapsedRealtime() - startMs);
            String s = new String(data, StandardCharsets.UTF_8);
            if ("F1|idle".equals(s)) return new PreviewResult(PreviewResult.KIND_IDLE, null, null, elapsed);
            if (!s.startsWith("F1|/9j/")) throw new IOException("画面数据异常");
            byte[] jpg = Base64.decode(s.substring(3), Base64.DEFAULT);
            return new PreviewResult(PreviewResult.KIND_IMAGE, decodeJpeg(jpg, 0, jpg.length, 1920), null, elapsed);
        }
        int level = original ? 5 : 4;
        Integer saved = PREVIEW_LEVELS.get(conn.base + "|proto");
        if (saved != null) level = Math.min(level, saved);
        String h = (lastHash != null && lastHash.length() == 8) ? lastHash : "00000000";
        while (level >= 2) {
            String cmd;
            if (level == 5) cmd = "hdframe5|" + h;
            else if (level == 4) cmd = "hdframe4|" + h;
            else if (level == 3) cmd = "hdframe3|" + h;
            else cmd = "hdframe2|" + h;
            try {
                byte[] raw = exchangeRoom(conn, "plan", bytes(cmd), null, "api", true, true);
                int elapsed = (int) Math.max(0, SystemClock.elapsedRealtime() - startMs);
                if (raw.length >= 7 && raw[0] == 'F' && raw[1] == '3' && raw[2] == '|') {
                    if (raw.length == 7 && raw[3] == 's' && raw[4] == 'a' && raw[5] == 'm' && raw[6] == 'e') {
                        return new PreviewResult(PreviewResult.KIND_UNCHANGED, null, h, elapsed);
                    }
                    if (Arrays.equals(raw, bytes("F3|stopped"))) {
                        return new PreviewResult(PreviewResult.KIND_STOPPED, null, null, elapsed);
                    }
                    if (raw.length > 12 && raw[11] == '|') {
                        String nextHash = new String(raw, 3, 8, StandardCharsets.US_ASCII);
                        Bitmap bmp = composeDeltaOrFull(raw, previous, original);
                        if (bmp == null) throw new IOException("画面补丁无效，正在重取整帧。");
                        return new PreviewResult(PreviewResult.KIND_IMAGE, bmp, nextHash, elapsed);
                    }
                }
            } catch (Failure f) {
                if (f.code != 400 && f.code != 404) throw f;
            }
            level = (level == 5) ? 4 : (level == 4 ? 2 : level - 1);
            PREVIEW_LEVELS.put(conn.base + "|proto", level);
            h = "00000000";
        }
        String reply = callText(conn, "plan", bytes("hdframe"), null, true, true);
        int elapsed = (int) Math.max(0, SystemClock.elapsedRealtime() - startMs);
        if ("F2|stopped".equals(reply)) return new PreviewResult(PreviewResult.KIND_STOPPED, null, null, elapsed);
        if (!reply.startsWith("F2|/9j/")) throw new IOException("请更新白板程序和服务端。");
        byte[] jpg = Base64.decode(reply.substring(3), Base64.DEFAULT);
        return new PreviewResult(PreviewResult.KIND_IMAGE, decodeJpeg(jpg, 0, jpg.length, 1920), null, elapsed);
    }

    private static Bitmap composeDeltaOrFull(byte[] raw, Bitmap previous, boolean original) throws IOException {
        int limit = original ? 8192 : 1920;
        if (raw.length > 22 && raw[12] == 'D' && raw[13] == '1') {
            int x = (raw[14] & 255) | ((raw[15] & 255) << 8);
            int y = (raw[16] & 255) | ((raw[17] & 255) << 8);
            int fw = (raw[18] & 255) | ((raw[19] & 255) << 8);
            int fh = (raw[20] & 255) | ((raw[21] & 255) << 8);
            if (previous == null || previous.isRecycled() || previous.getWidth() != fw || previous.getHeight() != fh) {
                return null;
            }
            Bitmap patch = decodeJpeg(raw, 22, raw.length - 22, limit);
            if (x + patch.getWidth() > fw || y + patch.getHeight() > fh) {
                patch.recycle();
                return null;
            }
            Bitmap composed = previous.copy(Bitmap.Config.ARGB_8888, true);
            Canvas canvas = new Canvas(composed);
            canvas.drawBitmap(patch, x, y, null);
            patch.recycle();
            return composed;
        }
        return decodeJpeg(raw, 12, raw.length - 12, limit);
    }

    private static Bitmap decodeJpeg(byte[] buf, int off, int len, int limit) throws IOException {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(buf, off, len, o);
        if (o.outWidth < 1 || o.outHeight < 1 || o.outWidth > limit || o.outHeight > limit
                || (long) o.outWidth * o.outHeight > 9_000_000L) {
            throw new IOException("画面尺寸无效。");
        }
        Bitmap frame = BitmapFactory.decodeByteArray(buf, off, len);
        if (frame == null) throw new IOException("图像解码失败。");
        return frame;
    }

    // 收件箱、回复历史、已读回执与清空对话
    private static String historyPages(BoardSession.Connection conn, String action, String body, long after, boolean firstPage, Long cursor) throws Exception {
        Integer before = cursor == null ? null : cursor.intValue();
        StringBuilder result = new StringBuilder();
        int pageSize = "inbox".equals(action) ? 30 : 50;
        while (true) {
            String page = callText(conn, action, bytes(body), before, true, false);
            String[] rows = page.split("\n");
            if (rows.length == 0 || rows[0].trim().isEmpty()) break;
            long newest = parseLeadingId(rows[0]);
            long oldest = parseLeadingId(rows[rows.length - 1]);
            if (newest <= 0 || oldest <= 0 || (before != null && newest >= before)) break;
            result.append(page);
            if (!page.endsWith("\n")) result.append('\n');
            if (firstPage || rows.length < pageSize || oldest <= after + 1) break;
            before = (int) oldest;
        }
        return result.toString();
    }

    private static long parseLeadingId(String row) {
        int tab = row.indexOf('\t');
        if (tab <= 0) return -1;
        try { return Long.parseLong(row.substring(0, tab)); } catch (Exception e) { return -1; }
    }

    static ArrayList<InboxItem> inboxEntries(BoardSession.Connection conn, long after, boolean firstPage, Long cursor) throws Exception {
        String raw = historyPages(conn, "inbox", "images", after, firstPage, cursor);
        ArrayList<InboxItem> out = new ArrayList<>();
        for (String row : raw.split("\n")) {
            if (row.isEmpty()) continue;
            String[] f = row.split("\t", 4);
            if (f.length < 3) continue;
            try {
                long id = Long.parseLong(f[0]);
                long ts = Long.parseLong(f[1]);
                boolean img = f.length == 4 && "image".equals(f[3]);
                if (id > 0) out.add(new InboxItem(id, ts, f[2], img, conn));
            } catch (Exception ignored) {}
        }
        return out;
    }

    static ArrayList<ReplyRecord> replyHistory(BoardSession.Connection conn, boolean firstPage, Long cursor) throws Exception {
        String raw;
        boolean reportsRead;
        try {
            raw = historyPages(conn, "replyhistory", "read", 0, firstPage, cursor);
            reportsRead = true;
        } catch (Exception e) {
            if (firstPage) throw e;
            raw = callText(conn, "replyhistory", new byte[0], null, true, false);
            reportsRead = false;
        }
        ArrayList<ReplyRecord> out = new ArrayList<>();
        int bodyIdx = reportsRead ? 5 : 4;
        for (String row : raw.split("\n")) {
            if (row.isEmpty()) continue;
            String[] f = row.split("\t", bodyIdx + 1);
            if (f.length != bodyIdx + 1) continue;
            try {
                long id = Long.parseLong(f[0]);
                long ts = Long.parseLong(f[2]);
                if (!"window".equals(f[3]) && !"display".equals(f[3])) continue;
                Long readAt = reportsRead ? Long.parseLong(f[4]) : null;
                out.add(new ReplyRecord(id, f[1], ts, "display".equals(f[3]), readAt, f[bodyIdx]));
            } catch (Exception ignored) {}
        }
        return out;
    }

    static String replyWindowStatus(BoardSession.Connection conn) {
        try {
            String s = callText(conn, "replywindow", new byte[0], null, true, false).trim();
            switch (s) {
                case "open": return "白板发消息窗口已打开";
                case "closed": return "白板发消息窗口已关闭";
                case "offline": return "白板离线";
                default: return "白板发消息窗口状态未知";
            }
        } catch (Exception e) {
            return "白板发消息窗口状态未知";
        }
    }

    static void sendReply(BoardSession.Connection conn, long sourceId, String nonce, String text, boolean fullScreen) throws Exception {
        String payload = sourceId + "\n" + nonce + "\n" + text;
        if (fullScreen) {
            deliver(conn, "replydisplay", bytes(payload));
        } else {
            String ack = callText(conn, "reply", bytes(payload), null, true, false);
            if (!"reply-saved".equals(ack)) throw new IOException("未获回复确认");
        }
    }

    static byte[] inboxImage(BoardSession.Connection conn, long seq) throws Exception {
        if (seq <= 0) throw new IOException("原图编号无效");
        return exchangeRoom(conn, "inboximage", bytes(Long.toString(seq)), null, "api", true, false);
    }

    static void deleteInboxItem(BoardSession.Connection conn, long seq) throws Exception {
        String ack = callText(conn, "inboxdelete", bytes(Long.toString(seq)), null, true, false);
        if (!"deleted".equals(ack)) throw new IOException("无法删除消息。");
    }

    static void clearConversation(BoardSession.Connection conn, long inMax, long outMax) throws Exception {
        String ack = callText(conn, "chatclear", bytes(inMax + ":" + outMax), null, true, false);
        if (!"cleared".equals(ack)) throw new IOException("清空对话失败。");
    }

    static String messagePolicy(BoardSession.Connection conn, String cmd) throws Exception {
        return callText(conn, "messagepolicy", bytes(cmd == null ? "" : cmd), null, true, false).trim();
    }

    // 兼容旧调用签名（CallActivity / BoardAudioMonitor）
    byte[] call(String room, String action, byte[] body, String sid) throws Exception {
        if (!room.matches("[a-z0-9][a-z0-9-]{0,30}")) throw new IOException("教室编号无效");
        return httpExchange(base + "/b/" + room + "/call/" + action, "POST", body, "application/octet-stream",
                token, null, sid, null, 4000, 5500, 524288);
    }

    String plan(String id, String text) throws Exception {
        if (base.startsWith("http://")) {
            return new String(httpExchange(base + "/api/plan", "POST", bytes(text), "text/plain; charset=utf-8",
                    token, null, null, null, 4000, 10000, 2097155), StandardCharsets.UTF_8);
        }
        if (!id.matches("[a-z0-9][a-z0-9-]{0,30}")) throw new IOException("教室编号无效");
        return new String(httpExchange(base + "/b/" + id + "/api/plan", "POST", bytes(text), "text/plain; charset=utf-8",
                token, null, null, null, 4000, 10000, 2097155), StandardCharsets.UTF_8);
    }
}
