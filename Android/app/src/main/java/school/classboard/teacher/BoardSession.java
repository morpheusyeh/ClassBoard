// 管理学校账号会话、局域网白板配对、本机偏好及双语文案。凭据仅保存在应用私有存储。
package school.classboard.teacher;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.json.JSONArray;
import org.json.JSONObject;

final class BoardSession {
    static final String PREF_NAME = "teacher";
    static final String KEY_ROOMS_JSON = "rooms_v2";
    static final String KEY_REMOVED_JSON = "removed_v2";
    static final String KEY_ALIASES_JSON = "aliases_v2";
    static final String KEY_ACTIVE_BASE = "active_room_base";
    static final String KEY_EXPIRY = "delivery_expiry";
    static final String KEY_THEME = "appearanceTheme";       // 0=系统 1=浅色 2=夜间
    static final String KEY_FONT = "appearanceFont";         // 0=标准 1=大 2=更大
    static final String KEY_FAMILY = "appearanceFamily";     // ocean/pine/iris/clay
    static final String KEY_TEXT_TONE = "appearanceTextTone"; // system/graphite/navy/sepia
    static final String KEY_LANGUAGE = "appearanceLanguage"; // system/zh-Hans/en
    static final String KEY_PUSH_ENABLED = "push_enabled";
    static final String KEY_PUSH_MODE = "push_mode";         // realtime / periodic

    static final class Connection {
        final String base;   // https://host[:port]/b/room 或 http://ip:18765
        final String pin;    // 局域网 8 位配对码
        final String token;  // 32 位十六进制会话令牌
        final String name;   // 服务端教室名或局域网昵称
        final String alias;  // 本机自定义别名

        Connection(String base, String pin, String token, String name, String alias) {
            this.base = base == null ? "" : base;
            this.pin = pin == null ? "" : pin;
            this.token = token == null ? "" : token;
            this.name = name == null ? "" : name;
            this.alias = alias == null ? "" : alias;
        }

        boolean isSchool() {
            return base.startsWith("https://") && roomId() != null;
        }

        boolean isLan() {
            return base.startsWith("http://");
        }

        String roomId() {
            if (!base.startsWith("https://")) return null;
            int idx = base.indexOf("/b/");
            if (idx < 0) return null;
            String id = base.substring(idx + 3);
            if (id.endsWith("/")) id = id.substring(0, id.length() - 1);
            return id.matches("[a-z0-9][a-z0-9-]{0,30}") ? id : null;
        }

        String serverOrigin() {
            if (!base.startsWith("https://")) return null;
            try {
                URI u = new URI(base);
                if (u.getHost() == null) return null;
                return "https://" + u.getRawAuthority();
            } catch (Exception e) {
                return null;
            }
        }

        String label() {
            String baseName = !alias.isEmpty() ? alias : (!name.isEmpty() ? name : (roomId() != null ? roomId() : "未命名班级"));
            String id = roomId();
            if (id != null && !baseName.equals(id) && !baseName.endsWith("（" + id + "）")) {
                return baseName + "（" + id + "）";
            }
            return baseName;
        }

        // 按教室地址与令牌做不可逆摘要，避免把原始令牌写入收件进度键名。
        String inboxKey() {
            return "inbox.latest." + sha256Hex(base + "|" + token);
        }

        Connection withAlias(String nextAlias) {
            return new Connection(base, pin, token, name, nextAlias);
        }

        Connection withToken(String nextToken) {
            return new Connection(base, pin, nextToken, name, alias);
        }

        JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("base", base);
            o.put("pin", pin);
            o.put("token", token);
            o.put("name", name);
            o.put("alias", alias);
            return o;
        }

        static Connection fromJson(JSONObject o) {
            return new Connection(
                o.optString("base", ""),
                o.optString("pin", ""),
                o.optString("token", ""),
                o.optString("name", ""),
                o.optString("alias", "")
            );
        }

        static Connection parse(String rawAddress, String rawPin) throws IOException {
            String trimmed = rawAddress == null ? "" : rawAddress.trim();
            if (trimmed.isEmpty()) throw new IOException("请输入学校 HTTPS 地址或局域网白板地址。");
            String text = trimmed.contains("://") ? trimmed : "http://" + trimmed;
            URI u;
            try {
                u = new URI(text);
            } catch (Exception e) {
                throw new IOException("地址格式无效，请检查后重试。");
            }
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.US);
            String host = u.getHost();
            if (host == null || u.getUserInfo() != null || u.getQuery() != null) {
                throw new IOException("请填写完整的服务器或白板地址。");
            }
            if ("https".equals(scheme)) {
                int port = u.getPort();
                if (port == 0 || port > 65535) throw new IOException("端口无效。");
                String path = u.getPath() == null ? "" : u.getPath();
                if (path.endsWith("/")) path = path.substring(0, path.length() - 1);
                if (!path.isEmpty() && !path.equals("/android") && !path.equals("/teacher")
                        && !path.matches("/b/[a-z0-9][a-z0-9-]{0,30}")) {
                    throw new IOException("请输入学校 HTTPS 服务器地址或完整教室地址。");
                }
                String normPath = path.startsWith("/b/") ? path : "";
                String authority = (port > 0 && port != 443) ? (host + ":" + port) : host;
                return new Connection("https://" + authority + normPath, "", "", "", "");
            }
            if (!"http".equals(scheme)) {
                throw new IOException("仅支持 HTTPS 学校地址或局域网 HTTP 白板地址。");
            }
            int port = u.getPort();
            if (port != -1 && port != 18765) throw new IOException("局域网白板端口须为 18765。");
            String path = u.getPath() == null ? "" : u.getPath();
            if (!path.isEmpty() && !path.equals("/")) throw new IOException("请填写白板电脑显示的完整地址。");
            String[] fields = host.split("\\.", -1);
            if (fields.length != 4) throw new IOException("请使用白板电脑显示的 IPv4 地址。");
            int[] octets = new int[4];
            for (int i = 0; i < 4; i++) {
                if (!fields[i].matches("[0-9]{1,3}")) throw new IOException("请使用白板电脑显示的 IPv4 地址。");
                octets[i] = Integer.parseInt(fields[i]);
                if (octets[i] < 0 || octets[i] > 255) throw new IOException("IPv4 地址超出范围。");
            }
            int a = octets[0], b = octets[1];
            boolean allowed = a == 10 || (a == 172 && b >= 16 && b <= 31) || (a == 192 && b == 168)
                    || (a == 169 && b == 254) || (a == 100 && b >= 64 && b <= 127);
            if (!allowed) throw new IOException("请使用白板的局域网地址或 Tailscale 异地地址。");
            String pin = (rawPin == null || rawPin.trim().isEmpty()) ? (u.getFragment() == null ? "" : u.getFragment().trim()) : rawPin.trim();
            if (!pin.matches("[0-9]{8}")) throw new IOException("请输入白板电脑上的 8 位配对码。");
            String ip = octets[0] + "." + octets[1] + "." + octets[2] + "." + octets[3];
            return new Connection("http://" + ip + ":18765", pin, "", "", "");
        }
    }

    static final class RoomStore {
        final ArrayList<Connection> rooms = new ArrayList<>();
        final HashSet<String> removed = new HashSet<>();
        final HashMap<String, String> aliases = new HashMap<>();
    }

    static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    static synchronized RoomStore load(Context ctx) {
        SharedPreferences p = prefs(ctx);
        RoomStore store = new RoomStore();
        String rawRooms = p.getString(KEY_ROOMS_JSON, "");
        if (!rawRooms.isEmpty()) {
            try {
                JSONArray arr = new JSONArray(rawRooms);
                for (int i = 0; i < arr.length(); i++) {
                    Connection c = Connection.fromJson(arr.getJSONObject(i));
                    if (!c.base.isEmpty()) store.rooms.add(c);
                }
            } catch (Exception ignored) {}
        } else {
            // 兼容旧版安卓单账号存储：自动迁移到多教室/多来源列表。
            String oldOrigin = p.getString("origin", "");
            String oldToken = p.getString("session", "");
            String oldUser = p.getString("user", "");
            String oldRoom = p.getString("last|" + oldOrigin + "|" + oldUser, "");
            String oldLabel = p.getString("last|" + oldOrigin + "|" + oldUser + "|label", "");
            if (!oldOrigin.isEmpty() && oldToken.matches("[a-f0-9]{32}") && !oldRoom.isEmpty()) {
                store.rooms.add(new Connection(oldOrigin + "/b/" + oldRoom, "", oldToken, oldLabel.isEmpty() ? oldRoom : oldLabel, ""));
            }
        }
        String rawRemoved = p.getString(KEY_REMOVED_JSON, "");
        if (!rawRemoved.isEmpty()) {
            try {
                JSONArray arr = new JSONArray(rawRemoved);
                for (int i = 0; i < arr.length(); i++) store.removed.add(arr.getString(i));
            } catch (Exception ignored) {}
        }
        String rawAliases = p.getString(KEY_ALIASES_JSON, "");
        if (!rawAliases.isEmpty()) {
            try {
                JSONObject obj = new JSONObject(rawAliases);
                Iterator<String> keys = obj.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    store.aliases.put(k, obj.optString(k, ""));
                }
            } catch (Exception ignored) {}
        }
        return store;
    }

    static synchronized boolean save(Context ctx, RoomStore store) {
        try {
            JSONArray rArr = new JSONArray();
            for (Connection c : store.rooms) rArr.put(c.toJson());
            JSONArray remArr = new JSONArray();
            for (String s : store.removed) remArr.put(s);
            JSONObject aliasObj = new JSONObject();
            for (Map.Entry<String, String> e : store.aliases.entrySet()) aliasObj.put(e.getKey(), e.getValue());
            prefs(ctx).edit()
                .putString(KEY_ROOMS_JSON, rArr.toString())
                .putString(KEY_REMOVED_JSON, remArr.toString())
                .putString(KEY_ALIASES_JSON, aliasObj.toString())
                .apply();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    static Connection activeConnection(Context ctx) {
        RoomStore store = load(ctx);
        if (store.rooms.isEmpty()) return null;
        String activeBase = prefs(ctx).getString(KEY_ACTIVE_BASE, "");
        for (Connection c : store.rooms) {
            if (c.base.equals(activeBase)) return c;
        }
        return store.rooms.get(0);
    }

    static void setActiveConnection(Context ctx, Connection conn) {
        SharedPreferences.Editor ed = prefs(ctx).edit();
        if (conn == null) {
            ed.remove(KEY_ACTIVE_BASE);
        } else {
            ed.putString(KEY_ACTIVE_BASE, conn.base);
            if (conn.isSchool()) {
                String origin = conn.serverOrigin();
                // 切换学校或会话后由设置页重新查询账号名，避免沿用前一个教师的身份。
                if (!conn.token.equals(prefs(ctx).getString("session", ""))) ed.remove("user");
                if (origin != null) ed.putString("origin", origin);
                ed.putString("session", conn.token);
            }
        }
        ed.apply();
    }

    static Connection findByBase(Context ctx, String base) {
        if (base == null || base.isEmpty()) return null;
        for (Connection c : load(ctx).rooms) {
            if (c.base.equals(base)) return c;
        }
        return null;
    }

    static List<Connection> schoolRooms(Context ctx) {
        ArrayList<Connection> out = new ArrayList<>();
        for (Connection c : load(ctx).rooms) {
            if (c.isSchool() && !c.token.isEmpty()) out.add(c);
        }
        return out;
    }

    static boolean stillAuthorized(Context ctx, Connection conn) {
        if (conn == null) return false;
        for (Connection c : load(ctx).rooms) {
            if (c.base.equals(conn.base) && c.token.equals(conn.token)) return true;
        }
        return false;
    }

    static int getExpiry(Context ctx) {
        int s = prefs(ctx).getInt(KEY_EXPIRY, 0);
        return (s == 0 || s == 60 || s == 600 || s == 3600 || s == 86400) ? s : 0;
    }

    static void setExpiry(Context ctx, int seconds) {
        prefs(ctx).edit().putInt(KEY_EXPIRY, seconds).apply();
    }

    static boolean isPushEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_PUSH_ENABLED, true);
    }

    static void setPushEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_PUSH_ENABLED, enabled).apply();
    }

    static String getPushMode(Context ctx) {
        String m = prefs(ctx).getString(KEY_PUSH_MODE, "realtime");
        return "periodic".equals(m) ? "periodic" : "realtime";
    }

    static void setPushMode(Context ctx, String mode) {
        prefs(ctx).edit().putString(KEY_PUSH_MODE, "periodic".equals(mode) ? "periodic" : "realtime").apply();
    }

    static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            return toHex(digest);
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }

    static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return toHex(md.digest(data));
        } catch (Exception e) {
            return "";
        }
    }

    static String toHex(byte[] bytes) {
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xff;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0x0f];
        }
        return new String(out);
    }

    static byte[] fromHex(String s) {
        if (s == null || (s.length() & 1) != 0) return null;
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(s.charAt(i * 2), 16);
            int lo = Character.digit(s.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) return null;
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    // 界面语言支持：跟随系统 / 简体中文 / English
    static boolean isEnglish(Context ctx) {
        String lang = prefs(ctx).getString(KEY_LANGUAGE, "system");
        if ("en".equals(lang)) return true;
        if ("zh-Hans".equals(lang)) return false;
        Locale loc = ctx.getResources().getConfiguration().getLocales().get(0);
        return loc != null && !"zh".equalsIgnoreCase(loc.getLanguage());
    }

    private static final HashMap<String, String> EN_MAP = new HashMap<>();
    static {
        EN_MAP.put("课堂白板", "ClassBoard");
        EN_MAP.put("连接教室", "Connect Classroom");
        EN_MAP.put("切换班级", "Switch Class");
        EN_MAP.put("看白板", "Board");
        EN_MAP.put("白板消息", "Messages");
        EN_MAP.put("实时通话", "Live Call");
        EN_MAP.put("文字", "Text");
        EN_MAP.put("白板画面", "Screen");
        EN_MAP.put("媒体", "Media");
        EN_MAP.put("课堂", "Class");
        EN_MAP.put("图片", "Photo");
        EN_MAP.put("语音", "Audio");
        EN_MAP.put("文件", "File");
        EN_MAP.put("播放设置", "Playback");
        EN_MAP.put("任务队列", "Schedule");
        EN_MAP.put("课堂工具", "Tools");
        EN_MAP.put("设置", "Settings");
        EN_MAP.put("使用帮助", "Help");
        EN_MAP.put("关于课堂白板", "About ClassBoard");
        EN_MAP.put("退出展示", "Stop");
        EN_MAP.put("发送到当前班级", "Send to Class");
        EN_MAP.put("加入投递队列", "Queue Delivery");
        EN_MAP.put("外观", "Appearance");
        EN_MAP.put("通知", "Notifications");
        EN_MAP.put("语言", "Language");
        EN_MAP.put("退出登录", "Sign Out");
        EN_MAP.put("扫码连接", "Scan QR");
        EN_MAP.put("管理班级", "Manage Classes");
        EN_MAP.put("添加教室", "Add Classroom");
        EN_MAP.put("服务端网页", "Server Web");
        EN_MAP.put("教师工作台", "Teacher Console");
        EN_MAP.put("教师管理台", "Teacher Console");
        EN_MAP.put("注册教师账号", "Register Teacher");
        EN_MAP.put("打开教师管理台", "Open Teacher Console");
        EN_MAP.put("管理后台", "Admin Console");
        EN_MAP.put("调整白板图片", "Adjust Board Photo");
        EN_MAP.put("操控白板", "Control");
        EN_MAP.put("切回浏览", "Browse");
        EN_MAP.put("全屏", "Full Screen");
        EN_MAP.put("电脑声音", "PC Audio");
        EN_MAP.put("教室麦克风", "Room Mic");
        EN_MAP.put("开始通话", "Start Call");
        EN_MAP.put("结束通话", "End Call");
        EN_MAP.put("视频通话", "Video Call");
        EN_MAP.put("语音通话", "Voice Call");
        EN_MAP.put("清空对话", "Clear Chat");
        EN_MAP.put("查看图片", "View Photo");
        EN_MAP.put("保存到相册", "Save Photo");
        EN_MAP.put("允许白板发件", "Allow Board Messages");
        EN_MAP.put("关闭", "Close");
        EN_MAP.put("取消", "Cancel");
        EN_MAP.put("保存", "Save");
        EN_MAP.put("发送", "Send");
        EN_MAP.put("删除", "Delete");
        EN_MAP.put("确认", "Confirm");
        EN_MAP.put("自定义时长", "Custom duration");
        EN_MAP.put(" 小时", " hr");
        EN_MAP.put("时", "hr");
        EN_MAP.put("分", "min");
        EN_MAP.put("秒", "sec");
        EN_MAP.put("倒计时时长需在 1 秒至 24 小时之间。", "Countdown duration must be between 1 second and 24 hours.");
        EN_MAP.put("课堂倒计时", "Classroom Countdown");
        EN_MAP.put("账户管理", "Account Management");
        EN_MAP.put("已登录账号：", "Account: ");
        EN_MAP.put("学校服务器：", "Server: ");
        EN_MAP.put("获取中…", "Loading…");
        EN_MAP.put("未登录学校教师账号", "Not signed in to a school teacher account");
        EN_MAP.put("新增学校教室", "Add school classroom");
        EN_MAP.put("添加局域网教室", "Add LAN classroom");
        EN_MAP.put("管理中的班级", "Managed classrooms");
        EN_MAP.put("管理中的班级（", "Managed classrooms (");
        EN_MAP.put("暂无教室，请先新增学校教室或添加局域网教室。", "No classrooms yet. Add a school or LAN classroom first.");
        EN_MAP.put("当前选中", "Selected");
        EN_MAP.put("同步服务端", "Server synced");
        EN_MAP.put("管理", "Manage");
        EN_MAP.put("创建并同步", "Create & Sync");
        EN_MAP.put("配对并添加", "Pair & Add");
        EN_MAP.put("重命名教室（同步服务端）", "Rename classroom (syncs to server)");
        EN_MAP.put("重置白板登录密码（同步服务端）", "Reset board password (syncs to server)");
        EN_MAP.put("删除教室（同步服务端）", "Delete classroom (syncs to server)");
        EN_MAP.put("设置本机别名", "Set local alias");
        EN_MAP.put("从本机移除此教室", "Remove from this device");
        EN_MAP.put("确认删除", "Delete");
        EN_MAP.put("移除", "Remove");
        EN_MAP.put("教师管理台", "Teacher Console");
        EN_MAP.put("刷新学校教室列表", "Refresh school classrooms");
        EN_MAP.put("离线语音识别", "Offline Speech Recognition");
        EN_MAP.put("模型状态：", "Model status: ");
        EN_MAP.put("未下载", "Not downloaded");
        EN_MAP.put("应用内本地语音转文字（不依赖 Google 语音服务），下载或导入模型后即可离线使用。", "In-app offline speech-to-text (no Google Speech Services required). Works fully offline once downloaded or imported.");
        EN_MAP.put("从学校服务器下载", "Download from Server");
        EN_MAP.put("更新模型", "Update Model");
        EN_MAP.put("本机导入 ZIP", "Import ZIP");
        EN_MAP.put("删除离线语音模型", "Delete Offline Speech Model");
        EN_MAP.put("删除后将释放本机空间，下次使用语音转文字时需重新下载或导入模型。", "Deleting frees local storage. You will need to download or import the model again before using speech-to-text.");
        EN_MAP.put("离线语音模型已删除", "Offline speech model deleted");
        EN_MAP.put("删除模型失败，请重试。", "Could not delete the model. Please try again.");
        EN_MAP.put("录音失败，请重试。", "Recording failed. Please try again.");
        EN_MAP.put("请允许麦克风权限后重试。", "Allow microphone access and try again.");
        EN_MAP.put("下载离线语音识别模型", "Download Offline Speech Model");
        EN_MAP.put("首次使用应用内语音转文字，需从学校服务器下载一次识别模型（无需 Google 语音服务，下载后全程离线可用）。", "First-time in-app speech-to-text downloads the recognition model once from your school server (no Google Speech Services needed; fully offline afterwards).");
        EN_MAP.put("立即下载", "Download Now");
        EN_MAP.put("当前未连接学校服务器。请前往「设置 → 离线语音识别」登录学校服务器下载模型，或从本机导入 ClassBoard-ASR-Model.zip。", "Not connected to a school server. Open Settings → Offline Speech Recognition to sign in or import ClassBoard-ASR-Model.zip locally.");
        EN_MAP.put("知道了", "OK");
        EN_MAP.put("下载离线语音模型", "Downloading Speech Model");
        EN_MAP.put("正在连接学校服务器…", "Connecting to school server…");
        EN_MAP.put("正在校验并解压模型…", "Verifying and extracting model…");
        EN_MAP.put("离线语音模型已就绪", "Offline speech model ready");
        EN_MAP.put("导入离线语音模型", "Importing Speech Model");
        EN_MAP.put("正在读取并解压离线语音模型…", "Reading and extracting speech model…");
        EN_MAP.put("离线语音模型导入成功", "Offline speech model imported");
        EN_MAP.put("语音转文字", "Speech to Text");
        EN_MAP.put("语音转文字需要麦克风权限", "Microphone permission is required for speech-to-text");
        EN_MAP.put("正在聆听… 0.0 秒", "Listening… 0.0 s");
        EN_MAP.put("说完后点击「完成识别」（本地离线转文字，最长 60 秒）", "Tap Finish when done (local offline recognition, up to 60s)");
        EN_MAP.put("完成识别", "Finish");
        EN_MAP.put("正在本地识别…", "Recognizing locally…");
        EN_MAP.put("录音时间太短，请重试。", "Recording too short, please try again.");
        EN_MAP.put("未识别到有效语音，请重试。", "No speech detected, please try again.");
        EN_MAP.put("请说出要回复的内容", "Speak your reply");
        EN_MAP.put("免打扰（手机当地时间）", "Do Not Disturb (phone time)");
        EN_MAP.put("立即开启", "Turn On Now");
        EN_MAP.put("关闭免打扰", "Turn Off DND");
        EN_MAP.put("保存时段", "Save Schedule");
        EN_MAP.put("免打扰：", "Do Not Disturb: ");
        EN_MAP.put("免打扰已立即开启（直到手动关闭）。", "Do Not Disturb is active now (until turned off).");
        EN_MAP.put("免打扰已立即开启；每日 ", "Do Not Disturb is active now; daily ");
        EN_MAP.put("免打扰已立即开启，直到手动关闭。", "Do Not Disturb is now active until turned off.");
        EN_MAP.put("免打扰已关闭。", "Do Not Disturb is off.");
    }

    static String tr(Context ctx, String zh) {
        if (zh == null || !isEnglish(ctx)) return zh == null ? "" : zh;
        String mapped = EN_MAP.get(zh);
        return mapped != null ? mapped : zh;
    }
}
