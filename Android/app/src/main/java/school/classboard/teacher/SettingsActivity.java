// 设置中心（对齐 iOS BoardSettings / BoardHelp / BoardAbout，并将通知区替换为安卓原生信息推送）：
// 包含语言、外观（主题/字号/色系/正文颜色/预览/恢复默认）、信息推送、使用帮助、关于（含三端在线状态与版本）及退出登录。
package school.classboard.teacher;

import android.Manifest;
import android.app.AlertDialog;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.*;
import android.widget.*;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class SettingsActivity extends AppearanceActivity {
    private static final int REQ_NOTIF = 61;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private BoardSession.Connection activeRoom;
    private String draftPreview = "";
    private boolean previewExpanded;
    private String serverVer = "—", boardVer = "—";
    private boolean loadingVersions;
    private boolean refreshOnResume;
    private TextView serverVerView, boardVerView, pushStatusView;

    private int dp(int n) { return BoardAppearance.dp(this, n); }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(ui.bg);
        getWindow().setNavigationBarColor(ui.bg);
        activeRoom = BoardSession.activeConnection(this);
        draftPreview = getIntent().getStringExtra("draft");
        if (draftPreview == null) draftPreview = "";
        render();
        refreshVersions();
    }

    @Override protected void onResume() {
        super.onResume();
        if (refreshOnResume) {
            refreshOnResume = false;
            InboxPushManager.syncPushState(this);
            render();
        }
    }

    @Override protected void onDestroy() {
        executor.shutdownNow();
        super.onDestroy();
    }

    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req == REQ_NOTIF) {
            InboxPushManager.syncPushState(this);
            render();
        }
    }

    private void refreshVersions() {
        if (loadingVersions) return;
        loadingVersions = true;
        final BoardSession.Connection target = activeRoom;
        executor.execute(() -> {
            String[] res = BoardApi.fetchVersions(target);
            runOnUiThread(() -> {
                loadingVersions = false;
                serverVer = res[0];
                boardVer = res[1];
                if (serverVerView != null) serverVerView.setText("服务端：" + serverVer);
                if (boardVerView != null) {
                    String label = target != null ? ("白板端（" + target.label() + "）：") : "白板端：";
                    boardVerView.setText(label + boardVer);
                }
            });
        });
    }

    private void render() {
        SharedPreferences prefs = BoardSession.prefs(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(ui.backdropDrawable());

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(10), dp(6), dp(10), dp(6));
        top.setBackgroundColor(ui.surface);
        TextView title = makeText(top, tr("设置"), 16, ui.ink, true);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        Button done = new Button(this);
        done.setText("完成");
        done.setTextColor(ui.accent);
        done.setTextSize(13);
        done.setAllCaps(false);
        done.setStateListAnimator(null);
        ui.styleText(done, true);
        done.setBackground(ui.buttonSkin(this, ui.accentSoft, 10, 0));
        done.setMinHeight(dp(30)); done.setMinimumHeight(dp(30));
        done.setPadding(dp(12), dp(3), dp(12), dp(3));
        BoardAppearance.attachPressFeedback(done);
        done.setOnClickListener(v -> finish());
        top.addView(done);
        root.addView(top);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(10), dp(4), dp(10), dp(20));

        // 1. 语言
        LinearLayout langCard = makeCard(page, tr("语言"), false);
        String curLang = prefs.getString(BoardSession.KEY_LANGUAGE, "system");
        int langIdx = "zh-Hans".equals(curLang) ? 1 : ("en".equals(curLang) ? 2 : 0);
        Spinner langSpinner = makeSpinner(langCard, "界面语言", new String[]{"跟随系统", "简体中文", "English"}, langIdx);
        langSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            boolean first = true;
            @Override public void onNothingSelected(AdapterView<?> p) {}
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (first) { first = false; return; }
                String val = pos == 1 ? "zh-Hans" : (pos == 2 ? "en" : "system");
                prefs.edit().putString(BoardSession.KEY_LANGUAGE, val).apply();
                setResult(RESULT_OK);
                recreate();
            }
        });

        // 2. 外观
        LinearLayout appearCard = makeCard(page, tr("外观"), false);
        Spinner themeSpinner = makeSpinner(appearCard, "显示模式", new String[]{"跟随系统", "浅色", "夜间"}, prefs.getInt(BoardSession.KEY_THEME, 0));
        Spinner fontSpinner = makeSpinner(appearCard, "界面字号", new String[]{"系统字号", "大", "更大"}, prefs.getInt(BoardSession.KEY_FONT, 0));

        BoardAppearance.ColorFamily[] families = BoardAppearance.ColorFamily.values();
        String[] famNames = new String[families.length];
        int famIdx = 0;
        String curFam = prefs.getString(BoardSession.KEY_FAMILY, "ocean");
        for (int i = 0; i < families.length; i++) {
            famNames[i] = families[i].titleZh;
            if (families[i].key.equals(curFam)) famIdx = i;
        }
        Spinner famSpinner = makeSpinner(appearCard, "界面色系", famNames, famIdx);

        BoardAppearance.TextTone[] tones = BoardAppearance.TextTone.values();
        String[] toneNames = new String[tones.length];
        int toneIdx = 0;
        String curTone = prefs.getString(BoardSession.KEY_TEXT_TONE, "system");
        for (int i = 0; i < tones.length; i++) {
            toneNames[i] = tones[i].titleZh;
            if (tones[i].key.equals(curTone)) toneIdx = i;
        }
        Spinner toneSpinner = makeSpinner(appearCard, "正文颜色", toneNames, toneIdx);

        AdapterView.OnItemSelectedListener appearListener = new AdapterView.OnItemSelectedListener() {
            int readyCount = 0;
            @Override public void onNothingSelected(AdapterView<?> p) {}
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (readyCount < 4) { readyCount++; return; }
                prefs.edit()
                        .putInt(BoardSession.KEY_THEME, themeSpinner.getSelectedItemPosition())
                        .putInt(BoardSession.KEY_FONT, fontSpinner.getSelectedItemPosition())
                        .putString(BoardSession.KEY_FAMILY, families[famSpinner.getSelectedItemPosition()].key)
                        .putString(BoardSession.KEY_TEXT_TONE, tones[toneSpinner.getSelectedItemPosition()].key)
                        .apply();
                setResult(RESULT_OK);
                recreate();
            }
        };
        themeSpinner.setOnItemSelectedListener(appearListener);
        fontSpinner.setOnItemSelectedListener(appearListener);
        famSpinner.setOnItemSelectedListener(appearListener);
        toneSpinner.setOnItemSelectedListener(appearListener);

        makeBtn(appearCard, previewExpanded ? "收起课堂通知预览" : "展开课堂通知预览", false, () -> {
            previewExpanded = !previewExpanded;
            render();
        });
        if (previewExpanded) {
            TextView pv = makeText(appearCard,
                    draftPreview.trim().isEmpty() ? "请同学们翻开课本，准备上课。" : draftPreview,
                    16, ui.ink, false);
            pv.setBackground(ui.rounded(this, ui.field, 12));
            pv.setPadding(dp(12), dp(10), dp(12), dp(10));
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-1, -2);
            plp.topMargin = dp(6);
            pv.setLayoutParams(plp);
        }
        makeBtn(appearCard, "恢复默认外观", false, () -> {
            prefs.edit()
                    .putInt(BoardSession.KEY_THEME, 0)
                    .putInt(BoardSession.KEY_FONT, 0)
                    .putString(BoardSession.KEY_FAMILY, "ocean")
                    .putString(BoardSession.KEY_TEXT_TONE, "system")
                    .apply();
            setResult(RESULT_OK);
            recreate();
        });

        // 3. 安卓原生信息推送
        LinearLayout pushCard = makeCard(page, "信息推送", true);
        boolean hasSchool = !BoardSession.schoolRooms(this).isEmpty();
        boolean pushEnabled = BoardSession.isPushEnabled(this);
        boolean hasPerm = InboxPushManager.hasNotificationPermission(this);
        boolean batteryFree = InboxPushManager.isIgnoringBatteryOptimizations(this);

        Switch pushSwitch = new Switch(this);
        pushSwitch.setText("开启白板消息后台推送");
        pushSwitch.setTextColor(ui.ink);
        pushSwitch.setTextSize(14);
        ui.styleText(pushSwitch, true);
        pushSwitch.setChecked(pushEnabled);
        pushSwitch.setOnCheckedChangeListener((btn, checked) -> {
            BoardSession.setPushEnabled(this, checked);
            if (checked && Build.VERSION.SDK_INT >= 33 && !InboxPushManager.hasNotificationPermission(this)) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
            }
            InboxPushManager.syncPushState(this);
            render();
        });
        pushCard.addView(pushSwitch);

        String mode = BoardSession.getPushMode(this);
        Spinner modeSpinner = makeSpinner(pushCard, "推送模式", new String[]{
                "实时推送（前台服务 · 约 12 秒检查，锁屏秒级到达）",
                "省电定时（系统调度 · 约 15 分钟检查）"
        }, "periodic".equals(mode) ? 1 : 0);
        modeSpinner.setEnabled(pushEnabled);
        modeSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            boolean first = true;
            @Override public void onNothingSelected(AdapterView<?> p) {}
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (first) { first = false; return; }
                BoardSession.setPushMode(SettingsActivity.this, pos == 1 ? "periodic" : "realtime");
                InboxPushManager.syncPushState(SettingsActivity.this);
            }
        });

        String diag = "";
        if (hasSchool && pushEnabled) {
            if (InboxPushManager.lastPollAtMs > 0) {
                String t = new java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date(InboxPushManager.lastPollAtMs));
                diag = "\n最近检查：" + t + (InboxPushManager.lastPollError.isEmpty() ? "（正常）" : ("（异常：" + InboxPushManager.lastPollError + "）"));
            }
            if ("realtime".equals(mode)) {
                diag += InboxPushManager.serviceRunning ? " · 后台服务运行中" : " · 后台服务待启动";
                if (!InboxPushManager.lastServiceError.isEmpty()) {
                    diag += "（" + InboxPushManager.lastServiceError + "）";
                }
            }
            diag += batteryFree ? " · 已忽略电池优化" : " · 未关闭电池优化（切后台可能被系统限制）";
        }
        pushStatusView = makeText(pushCard,
                !hasSchool ? "登录学校教师账号后即可接收各授权教室的白板发件与学生反馈推送。"
                        : (!hasPerm ? "系统通知权限未开启，收到白板消息时无法在通知栏提醒。"
                        : (pushEnabled ? (("realtime".equals(mode) ? "实时推送已就绪，点击通知可直达对应班级对话。" : "省电定时推送已开启，由系统定期唤醒检查新消息。") + diag)
                        : "后台推送已关闭，仅在打开应用前台时弹窗提醒。")),
                12, !hasPerm ? ui.red : ui.muted, false);
        pushStatusView.setPadding(0, dp(6), 0, dp(4));

        if (!hasPerm) {
            makeBtn(pushCard, "授予 / 前往系统设置开启通知权限", true, () -> {
                if (Build.VERSION.SDK_INT >= 33) {
                    requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
                } else {
                    openAppNotificationSettings();
                }
            });
        }
        if (hasSchool && pushEnabled && !batteryFree) {
            makeBtn(pushCard, "关闭省电/电池优化限制（防后台断推）", true, this::openBatteryOptimizationSettings);
        }
        LinearLayout pushBtns = new LinearLayout(this);
        pushBtns.setOrientation(LinearLayout.HORIZONTAL);
        makeRowBtn(pushBtns, "发送测试推送", false, () -> {
            if (!InboxPushManager.hasNotificationPermission(this)) {
                Toast.makeText(this, "请先授予系统通知权限", Toast.LENGTH_SHORT).show();
                return;
            }
            InboxPushManager.sendTestNotification(this);
            Toast.makeText(this, "已发送测试通知", Toast.LENGTH_SHORT).show();
        });
        makeRowBtn(pushBtns, "系统通知设置", false, this::openAppNotificationSettings);
        pushCard.addView(pushBtns);

        // 4. 支持与关于
        LinearLayout aboutCard = makeCard(page, tr("关于课堂白板"), false);
        String verName = "3.6.15";
        int verCode = 29;
        try {
            android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            verName = pi.versionName;
            verCode = pi.versionCode;
        } catch (Exception ignored) {}
        makeText(aboutCard, "控制端版本：v" + verName + "（构建 " + verCode + "）", 14, ui.ink, false);
        serverVerView = makeText(aboutCard, "服务端：" + serverVer, 14, ui.muted, false);
        String boardLabel = activeRoom != null ? ("白板端（" + activeRoom.label() + "）：") : "白板端：";
        boardVerView = makeText(aboutCard, boardLabel + boardVer, 14, ui.muted, false);
        LinearLayout aboutBtns = new LinearLayout(this);
        aboutBtns.setOrientation(LinearLayout.HORIZONTAL);
        makeRowBtn(aboutBtns, "刷新版本信息", false, this::refreshVersions);
        makeRowBtn(aboutBtns, tr("使用帮助"), false, this::showHelpDialog);
        aboutCard.addView(aboutBtns);
        makeBtn(aboutCard, "打开项目主页", false, () -> {
            try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/morpheusyeh/ClassBoard"))); }
            catch (ActivityNotFoundException ignored) {}
        });

        // 5. 退出登录（仅移除当前学校会话，保留其他学校与局域网配对）
        if (activeRoom != null && activeRoom.isSchool()) {
            LinearLayout accountCard = makeCard(page, "账号会话", false);
            makeText(accountCard, "当前学校服务器：" + activeRoom.serverOrigin(), 13, ui.muted, false);
            Button signOut = makeBtn(accountCard, tr("退出登录"), false, this::confirmSignOut);
            signOut.setTextColor(ui.red);
            signOut.setBackground(ui.buttonSkin(this, ui.redSoft, 12, 0));
        }

        scroll.addView(page);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
    }

    private void openAppNotificationSettings() {
        refreshOnResume = true;
        Intent i = new Intent();
        if (Build.VERSION.SDK_INT >= 26) {
            i.setAction(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            i.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
        } else {
            i.setAction(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(Uri.parse("package:" + getPackageName()));
        }
        try { startActivity(i); } catch (ActivityNotFoundException ignored) {}
    }

    private void openBatteryOptimizationSettings() {
        refreshOnResume = true;
        if (Build.VERSION.SDK_INT >= 23) {
            try {
                Intent direct = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                direct.setData(Uri.parse("package:" + getPackageName()));
                startActivity(direct);
                return;
            } catch (Exception ignored) {}
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                return;
            } catch (Exception ignored) {}
        }
        Intent fallback = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
        fallback.setData(Uri.parse("package:" + getPackageName()));
        try { startActivity(fallback); } catch (ActivityNotFoundException ignored) {}
    }

    private void showHelpDialog() {
        String help = "【连接与切换】\n"
                + "支持使用学校教师账号登录，或输入局域网 IPv4 地址与 8 位配对码直连白板，也可直接扫码连接。点击顶部「切换班级」可管理本机班级、打开服务端网页或进入设置。\n\n"
                + "【看白板与实时通话】\n"
                + "在「白板画面」或顶部「看白板」查看高清主屏幕，开启「操控白板」后单指点击或拖拽操作白板，双指缩放和平移手机画面，按需开启「电脑声音」「教室麦克风」双路监听。\n"
                + "实时通话支持视频/语音切换，视频模式默认自动选择通道，也可在通话前或通话中切换 HTTPS / WebRTC。\n\n"
                + "【图片、语音与文件】\n"
                + "选图后可先左旋/右旋再发送，发送后点「调整白板图片」可边实时讲话边拖动、缩放与旋转。本地音频最长 10 分钟；文件支持局域网直传 2048 MiB 或学校中转 512 MiB，也支持从微信/系统文件直接分享导入。\n\n"
                + "【白板消息与信息推送】\n"
                + "在「白板消息」按班级查看历史对话、原图、引用/全屏回复、已读回执与清空对话。在「设置 → 信息推送」可选择实时推送（后台常驻通知，锁屏秒级提醒）或省电定时推送。";
        new AlertDialog.Builder(this).setTitle(tr("使用帮助")).setMessage(help).setPositiveButton(tr("关闭"), null).show();
    }

    private void confirmSignOut() {
        if (activeRoom == null || !activeRoom.isSchool()) return;
        final String origin = activeRoom.serverOrigin();
        final String token = activeRoom.token;
        new AlertDialog.Builder(this)
                .setTitle(tr("退出登录"))
                .setMessage("将清除当前学校服务器在本机的登录会话，保留其他学校和局域网白板配对。")
                .setNegativeButton(tr("取消"), null)
                .setPositiveButton(tr("退出登录"), (d, w) -> {
                    BoardSession.RoomStore store = BoardSession.load(this);
                    SharedPreferences.Editor ed = BoardSession.prefs(this).edit();
                    Iterator<BoardSession.Connection> it = store.rooms.iterator();
                    while (it.hasNext()) {
                        BoardSession.Connection c = it.next();
                        if (origin != null && origin.equals(c.serverOrigin()) && token.equals(c.token)) {
                            BoardApi.clearLocalRoute(c.base);
                            ed.remove(c.inboxKey());
                            it.remove();
                        }
                    }
                    ed.remove("session").apply();
                    BoardSession.save(this, store);
                    BoardSession.setActiveConnection(this, store.rooms.isEmpty() ? null : store.rooms.get(0));
                    BoardApi.logoutAsync(origin, token);
                    InboxPushManager.syncPushState(this);
                    setResult(RESULT_OK);
                    finish();
                }).show();
    }

    private LinearLayout makeCard(LinearLayout parent, String title, boolean accented) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(ui.glassCard(this, 14, accented));
        card.setPadding(dp(12), dp(10), dp(12), dp(10));
        ui.applyCardElevation(this, card, accented);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(8);
        parent.addView(card, lp);
        if (!title.isEmpty()) {
            TextView h = makeText(card, title, 14, ui.ink, true);
            h.setPadding(0, 0, 0, dp(4));
        }
        return card;
    }

    private TextView makeText(LinearLayout parent, String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        ui.styleText(t, bold);
        t.setPadding(0, dp(3), 0, dp(3));
        parent.addView(t);
        return t;
    }

    private Spinner makeSpinner(LinearLayout parent, String label, String[] items, int selected) {
        makeText(parent, label, 12, ui.muted, false);
        Spinner sp = new Spinner(this);
        ArrayAdapter<String> ad = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, items);
        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sp.setAdapter(ad);
        if (selected >= 0 && selected < items.length) sp.setSelection(selected);
        sp.setMinimumHeight(dp(36));
        sp.setBackground(ui.rounded(this, ui.field, 10));
        sp.setPadding(dp(8), dp(2), dp(8), dp(2));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(4);
        parent.addView(sp, lp);
        return sp;
    }

    private Button makeBtn(LinearLayout parent, String label, boolean primary, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(13);
        b.setTextColor(primary ? Color.WHITE : ui.accent);
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        ui.styleText(b, true);
        b.setBackground(ui.buttonSkin(this, primary ? ui.family.action : ui.accentSoft, 10, 0));
        b.setMinHeight(dp(35)); b.setMinimumHeight(dp(35));
        BoardAppearance.attachPressFeedback(b);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(5);
        parent.addView(b, lp);
        b.setOnClickListener(v -> action.run());
        return b;
    }

    private void makeRowBtn(LinearLayout row, String label, boolean primary, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(12);
        b.setTextColor(primary ? Color.WHITE : ui.accent);
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        ui.styleText(b, true);
        b.setBackground(ui.buttonSkin(this, primary ? ui.family.action : ui.accentSoft, 10, 0));
        b.setMinHeight(dp(34)); b.setMinimumHeight(dp(34));
        BoardAppearance.attachPressFeedback(b);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        lp.setMargins(dp(3), dp(4), dp(3), 0);
        row.addView(b, lp);
        b.setOnClickListener(v -> action.run());
    }
}
