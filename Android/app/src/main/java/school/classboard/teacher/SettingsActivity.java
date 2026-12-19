// 设置中心（对齐 iOS BoardSettings / AccountManagementView / BoardHelp / BoardAbout，并将通知区替换为安卓原生信息推送）：
// 包含账户管理（已登录账号/退出登录/新增学校或局域网教室/本人教室同步服务端）、语言、外观、信息推送、使用帮助与关于。
package school.classboard.teacher;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputFilter;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class SettingsActivity extends AppearanceActivity {
    private static final int REQ_NOTIF = 61;
    private static final int REQ_IMPORT_ASR = 62;
    private static final String STATE_RESULT_CHANGED = "result_changed";
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private BoardSession.Connection activeRoom;
    private String schoolOrigin = "", schoolToken = "", schoolUser = "";
    private final Set<String> ownedRoomIds = new HashSet<>();
    private boolean loadingAccount;
    private String draftPreview = "";
    private boolean previewExpanded;
    private String serverVer = "—", boardVer = "—";
    private boolean loadingVersions;
    private boolean refreshOnResume;
    private boolean resultChanged;
    private boolean recreating;
    private TextView serverVerView, boardVerView, pushStatusView;

    private int dp(int n) { return BoardAppearance.dp(this, n); }

    private static int clampIndex(int idx, int size) {
        if (size <= 0) return 0;
        return Math.max(0, Math.min(size - 1, idx));
    }

    private void markChanged() {
        resultChanged = true;
        setResult(RESULT_OK);
    }

    // 延迟到下一帧再 recreate，避免在 Spinner 下拉弹窗尚未关闭时同步重建导致窗口卡死或循环重建。
    private void scheduleAppearanceRecreate() {
        if (recreating || isFinishing() || isDestroyed()) return;
        recreating = true;
        markChanged();
        View decor = getWindow() != null ? getWindow().getDecorView() : null;
        Runnable task = () -> {
            if (!isFinishing() && !isDestroyed()) recreate();
        };
        if (decor != null) decor.post(task);
        else runOnUiThread(task);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) {
            resultChanged = state.getBoolean(STATE_RESULT_CHANGED, false);
            if (resultChanged) setResult(RESULT_OK);
        }
        getWindow().setStatusBarColor(ui.bg);
        getWindow().setNavigationBarColor(ui.bg);
        syncLocalSessionState();
        draftPreview = getIntent().getStringExtra("draft");
        if (draftPreview == null) draftPreview = "";
        render();
        refreshVersions();
        refreshAccountMetadata();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean(STATE_RESULT_CHANGED, resultChanged);
    }

    private void syncLocalSessionState() {
        activeRoom = BoardSession.activeConnection(this);
        SharedPreferences p = BoardSession.prefs(this);
        if (!schoolOrigin.equals(p.getString("origin", "")) || !schoolToken.equals(p.getString("session", ""))) {
            ownedRoomIds.clear();
        }
        schoolOrigin = p.getString("origin", "");
        schoolToken = p.getString("session", "");
        schoolUser = p.getString("user", "");
        if (schoolOrigin.isEmpty() || schoolToken.isEmpty()) {
            BoardSession.RoomStore st = BoardSession.load(this);
            for (BoardSession.Connection c : st.rooms) {
                if (c.isSchool() && c.serverOrigin() != null && !c.token.isEmpty()) {
                    schoolOrigin = c.serverOrigin();
                    schoolToken = c.token;
                    break;
                }
            }
        }
    }

    private boolean hasSchoolSession() {
        return !schoolOrigin.isEmpty() && !schoolToken.isEmpty();
    }

    private void refreshAccountMetadata() {
        if (!hasSchoolSession() || loadingAccount) return;
        loadingAccount = true;
        final String origin = schoolOrigin;
        final String token = schoolToken;
        executor.execute(() -> {
            String fetchedUser = schoolUser;
            Set<String> owned = new HashSet<>();
            try {
                if (fetchedUser.isEmpty()) {
                    String who = BoardApi.fetchWho(origin, token);
                    if (!who.isEmpty()) fetchedUser = who;
                }
            } catch (Exception ignored) {}
            try {
                owned = BoardApi.fetchOwnedRooms(origin, token);
            } catch (Exception ignored) {}
            final String finalUser = fetchedUser;
            final Set<String> finalOwned = owned;
            runOnUiThread(() -> {
                loadingAccount = false;
                if (!origin.equals(schoolOrigin) || !token.equals(schoolToken)
                        || isFinishing() || isDestroyed() || recreating) return;
                boolean changed = !finalUser.equals(schoolUser) || !ownedRoomIds.equals(finalOwned);
                schoolUser = finalUser;
                BoardSession.prefs(this).edit().putString("user", finalUser).apply();
                ownedRoomIds.clear();
                ownedRoomIds.addAll(finalOwned);
                if (changed) render();
            });
        });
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

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_IMPORT_ASR && res == RESULT_OK && data != null && data.getData() != null) {
            OfflineAsrManager.importModelFromUri(this, data.getData(), this::render);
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
                if (isFinishing() || isDestroyed()) return;
                serverVer = res[0];
                boardVer = res[1];
                if (serverVerView != null) {
                    serverVerView.setText(String.format(Locale.getDefault(), "%s%s", tr("服务端："), serverVer));
                }
                if (boardVerView != null) {
                    String label = target != null
                            ? String.format(Locale.getDefault(), "%s（%s）：", tr("白板端"), target.label())
                            : tr("白板端：");
                    boardVerView.setText(String.format(Locale.getDefault(), "%s%s", label, boardVer));
                }
            });
        });
    }

    private void render() {
        if (recreating || isFinishing() || isDestroyed()) return;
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

        // 0. 账户管理（已登录账号、退出登录、添加新教室/局域网教室、管理中的班级同步服务端）
        renderAccountCard(page);

        // 1. 语言
        LinearLayout langCard = makeCard(page, tr("语言"), false);
        String curLang = prefs.getString(BoardSession.KEY_LANGUAGE, "system");
        final int initLangIdx = "zh-Hans".equals(curLang) ? 1 : ("en".equals(curLang) ? 2 : 0);
        Spinner langSpinner = makeSpinner(langCard, "界面语言", new String[]{"跟随系统", "简体中文", "English"}, initLangIdx);
        langSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onNothingSelected(AdapterView<?> p) {}
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (recreating || pos == initLangIdx) return;
                String val = pos == 1 ? "zh-Hans" : (pos == 2 ? "en" : "system");
                if (val.equals(prefs.getString(BoardSession.KEY_LANGUAGE, "system"))) return;
                prefs.edit().putString(BoardSession.KEY_LANGUAGE, val).apply();
                scheduleAppearanceRecreate();
            }
        });

        // 2. 外观
        LinearLayout appearCard = makeCard(page, tr("外观"), false);
        final int curTheme = clampIndex(prefs.getInt(BoardSession.KEY_THEME, 0), 3);
        final int curFont = clampIndex(prefs.getInt(BoardSession.KEY_FONT, 0), 3);
        Spinner themeSpinner = makeSpinner(appearCard, "显示模式", new String[]{"跟随系统", "浅色", "夜间"}, curTheme);
        Spinner fontSpinner = makeSpinner(appearCard, "界面字号", new String[]{"系统字号", "大", "更大"}, curFont);

        BoardAppearance.ColorFamily[] families = BoardAppearance.ColorFamily.values();
        String[] famNames = new String[families.length];
        int famIdx = 0;
        String savedFam = prefs.getString(BoardSession.KEY_FAMILY, "ocean");
        for (int i = 0; i < families.length; i++) {
            famNames[i] = families[i].titleZh;
            if (families[i].key.equals(savedFam)) famIdx = i;
        }
        final String curFam = families[famIdx].key;
        Spinner famSpinner = makeSpinner(appearCard, "界面色系", famNames, famIdx);

        BoardAppearance.TextTone[] tones = BoardAppearance.TextTone.values();
        String[] toneNames = new String[tones.length];
        int toneIdx = 0;
        String savedTone = prefs.getString(BoardSession.KEY_TEXT_TONE, "system");
        for (int i = 0; i < tones.length; i++) {
            toneNames[i] = tones[i].titleZh;
            if (tones[i].key.equals(savedTone)) toneIdx = i;
        }
        final String curTone = tones[toneIdx].key;
        Spinner toneSpinner = makeSpinner(appearCard, "正文颜色", toneNames, toneIdx);

        // 以真实值变更作为触发条件，避免初始化/布局重建时 Spinner 额外回调引发无限 recreate 卡死。
        AdapterView.OnItemSelectedListener appearListener = new AdapterView.OnItemSelectedListener() {
            @Override public void onNothingSelected(AdapterView<?> p) {}
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (recreating) return;
                int nextTheme = clampIndex(themeSpinner.getSelectedItemPosition(), 3);
                int nextFont = clampIndex(fontSpinner.getSelectedItemPosition(), 3);
                String nextFam = families[clampIndex(famSpinner.getSelectedItemPosition(), families.length)].key;
                String nextTone = tones[clampIndex(toneSpinner.getSelectedItemPosition(), tones.length)].key;
                if (nextTheme == curTheme && nextFont == curFont
                        && nextFam.equals(curFam) && nextTone.equals(curTone)) {
                    return;
                }
                prefs.edit()
                        .putInt(BoardSession.KEY_THEME, nextTheme)
                        .putInt(BoardSession.KEY_FONT, nextFont)
                        .putString(BoardSession.KEY_FAMILY, nextFam)
                        .putString(BoardSession.KEY_TEXT_TONE, nextTone)
                        .apply();
                scheduleAppearanceRecreate();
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
            if (recreating) return;
            if (curTheme == 0 && curFont == 0 && "ocean".equals(curFam) && "system".equals(curTone)) return;
            prefs.edit()
                    .putInt(BoardSession.KEY_THEME, 0)
                    .putInt(BoardSession.KEY_FONT, 0)
                    .putString(BoardSession.KEY_FAMILY, "ocean")
                    .putString(BoardSession.KEY_TEXT_TONE, "system")
                    .apply();
            scheduleAppearanceRecreate();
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
            @Override public void onNothingSelected(AdapterView<?> p) {}
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                String nextMode = pos == 1 ? "periodic" : "realtime";
                if (nextMode.equals(BoardSession.getPushMode(SettingsActivity.this))) return;
                BoardSession.setPushMode(SettingsActivity.this, nextMode);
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

        // 4. 离线语音识别（无需 Google 语音服务，模型下载一次后全程离线可用）
        renderOfflineAsrCard(page);

        // 5. 支持与关于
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

    // 本应用经学校服务器与 GitHub 分发，实时课堂消息推送需防系统休眠断推；先向教师说明用途再引导授权。
    @SuppressLint("BatteryLife")
    private void openBatteryOptimizationSettings() {
        if (InboxPushManager.isIgnoringBatteryOptimizations(this)) {
            Toast.makeText(this, tr("已处于忽略电池优化状态"), Toast.LENGTH_SHORT).show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(tr("后台消息推送保活说明"))
                .setMessage(tr("为避免锁屏或退到后台后漏收白板消息与学生反馈，建议将课堂白板设为「不受电池优化限制」。你也可以在系统电池优化列表中手动设置。"))
                .setNegativeButton(tr("取消"), null)
                .setNeutralButton(tr("系统电池列表"), (d, w) -> {
                    refreshOnResume = true;
                    try {
                        startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                    } catch (Exception ignored) {
                        openAppDetailsSettings();
                    }
                })
                .setPositiveButton(tr("立即允许"), (d, w) -> {
                    refreshOnResume = true;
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
                    openAppDetailsSettings();
                })
                .show();
    }

    private void openAppDetailsSettings() {
        Intent fallback = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
        fallback.setData(Uri.parse("package:" + getPackageName()));
        try { startActivity(fallback); } catch (ActivityNotFoundException ignored) {}
    }

    private void showHelpDialog() {
        String help = "【连接、账户与班级】\n"
                + "支持登录或注册学校教师账号，也支持局域网 IPv4 + 8 位配对码直连白板或扫码连接。左上角班级菜单可切换管理中的班级、进入「教师管理台」或打开「设置」；在「设置 → 账户管理」可查看已登录账号、退出登录、新增学校/局域网教室，并对本人创建的教室同步服务端重命名、重置白板密码或删除。\n\n"
                + "【看白板与实时通话】\n"
                + "在「白板画面」或顶部「看白板」查看高清主屏幕，开启「操控白板」后单指点击或拖拽操作白板，双指缩放和平移手机画面，按需开启「电脑声音」「教室麦克风」双路监听。\n"
                + "实时通话支持视频/语音切换，视频模式默认自动选择通道，也可在通话前或通话中切换 HTTPS / WebRTC。\n\n"
                + "【图片、语音与文件】\n"
                + "选图后可先左旋/右旋再发送，发送后点「调整白板图片」可边实时讲话边拖动、缩放与旋转。本地音频最长 10 分钟；文件支持局域网直传 2048 MiB 或学校中转 512 MiB，也支持从微信/系统文件直接分享导入。\n\n"
                + "【白板消息与离线语音转文字】\n"
                + "在「白板消息」按班级查看历史对话、原图、引用/全屏回复、已读回执与清空对话。在「设置 → 信息推送」可选择实时推送（后台常驻通知，锁屏秒级提醒）或省电定时推送。在「设置 → 离线语音识别」下载一次学校服务端模型（或导入模型 ZIP）后，即可在应用内离线完成语音转文字，不依赖 Google 语音服务。";
        new AlertDialog.Builder(this).setTitle(tr("使用帮助")).setMessage(help).setPositiveButton(tr("关闭"), null).show();
    }

    private void renderOfflineAsrCard(LinearLayout page) {
        LinearLayout card = makeCard(page, tr("离线语音识别"), false);
        boolean ready = OfflineAsrManager.isModelReady(this);
        makeText(card, tr("模型状态：") + OfflineAsrManager.modelSummary(this), 14, ready ? ui.accent : ui.ink, true);
        makeText(card, tr("应用内本地语音转文字（不依赖 Google 语音服务），下载或导入模型后即可离线使用。"), 12, ui.muted, false);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        String resolvedOrigin = OfflineAsrManager.resolveSchoolOrigin(this, schoolOrigin);
        if (!resolvedOrigin.isEmpty()) {
            makeRowBtn(row, ready ? tr("更新模型") : tr("从学校服务器下载"), !ready, () ->
                    OfflineAsrManager.downloadModelWithDialog(this, resolvedOrigin, this::render));
        }
        makeRowBtn(row, tr("本机导入 ZIP"), resolvedOrigin.isEmpty() && !ready, () -> {
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*")
                    .putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/zip", "application/octet-stream"});
            try { startActivityForResult(pick, REQ_IMPORT_ASR); }
            catch (ActivityNotFoundException e) {
                Toast.makeText(this, tr("未找到系统文件选择器。"), Toast.LENGTH_SHORT).show();
            }
        });
        card.addView(row);

        if (ready) {
            Button del = makeBtn(card, tr("删除离线语音模型"), false, () ->
                    new AlertDialog.Builder(this)
                            .setTitle(tr("删除离线语音模型"))
                            .setMessage(tr("删除后将释放本机空间，下次使用语音转文字时需重新下载或导入模型。"))
                            .setPositiveButton(tr("删除"), (d, w) -> {
                                OfflineAsrManager.deleteModel(this, this::render);
                            })
                            .setNegativeButton(tr("取消"), null)
                            .show());
            del.setTextColor(ui.red);
            del.setBackground(ui.buttonSkin(this, ui.redSoft, 10, 0));
        }
    }

    private void renderAccountCard(LinearLayout page) {
        LinearLayout card = makeCard(page, tr("账户管理"), true);
        if (hasSchoolSession()) {
            String whoText = schoolUser.isEmpty() ? tr("获取中…") : schoolUser;
            makeText(card, tr("已登录账号：") + whoText, 14, ui.ink, true);
            makeText(card, tr("学校服务器：") + schoolOrigin, 12, ui.muted, false);
            Button signOut = makeBtn(card, tr("退出登录"), false, this::confirmSignOut);
            signOut.setTextColor(ui.red);
            signOut.setBackground(ui.buttonSkin(this, ui.redSoft, 10, 0));
        } else {
            makeText(card, tr("未登录学校教师账号"), 13, ui.muted, false);
        }

        LinearLayout addRow = new LinearLayout(this);
        addRow.setOrientation(LinearLayout.HORIZONTAL);
        if (hasSchoolSession()) {
            makeRowBtn(addRow, tr("新增学校教室"), true, this::showCreateSchoolRoomDialog);
        }
        makeRowBtn(addRow, tr("添加局域网教室"), !hasSchoolSession(), this::showAddLanRoomDialog);
        card.addView(addRow);

        BoardSession.RoomStore st = BoardSession.load(this);
        TextView listHead = makeText(card, tr("管理中的班级（") + st.rooms.size() + "）", 13, ui.ink, true);
        listHead.setPadding(0, dp(10), 0, dp(2));
        if (st.rooms.isEmpty()) {
            makeText(card, tr("暂无教室，请先新增学校教室或添加局域网教室。"), 12, ui.muted, false);
            return;
        }
        for (final BoardSession.Connection c : st.rooms) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(4), 0, dp(4));
            boolean isCurrent = activeRoom != null && activeRoom.base.equals(c.base);
            boolean isOwned = ownsRoom(c);
            StringBuilder sub = new StringBuilder();
            if (isCurrent) sub.append(tr("当前选中"));
            if (c.isLan()) {
                if (sub.length() > 0) sub.append(" · ");
                sub.append("LAN");
            } else if (isOwned) {
                if (sub.length() > 0) sub.append(" · ");
                sub.append(tr("同步服务端"));
            }
            LinearLayout textCol = new LinearLayout(this);
            textCol.setOrientation(LinearLayout.VERTICAL);
            textCol.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
            makeText(textCol, c.label(), 13, ui.ink, isCurrent);
            if (sub.length() > 0) makeText(textCol, sub.toString(), 11, isCurrent ? ui.accent : ui.muted, false);
            row.addView(textCol);

            Button manage = new Button(this);
            manage.setText(tr("管理"));
            manage.setTextSize(12);
            manage.setTextColor(ui.accent);
            manage.setAllCaps(false);
            manage.setStateListAnimator(null);
            ui.styleText(manage, true);
            manage.setBackground(ui.buttonSkin(this, ui.accentSoft, 8, 0));
            manage.setMinHeight(dp(30)); manage.setMinimumHeight(dp(30));
            manage.setPadding(dp(10), dp(2), dp(10), dp(2));
            BoardAppearance.attachPressFeedback(manage);
            manage.setOnClickListener(v -> showManageRoomDialog(c, isOwned));
            row.addView(manage);
            card.addView(row);
        }
    }

    private void showCreateSchoolRoomDialog() {
        if (!hasSchoolSession()) return;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(8), dp(18), dp(4));
        EditText idInput = new EditText(this);
        idInput.setSingleLine(true);
        idInput.setHint(tr("教室编号（如 g7-01，小写字母/数字/连字符）"));
        EditText labelInput = new EditText(this);
        labelInput.setSingleLine(true);
        labelInput.setHint(tr("教室名称（如 初一1班）"));
        EditText pwInput = new EditText(this);
        pwInput.setSingleLine(true);
        pwInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        pwInput.setHint(tr("白板登录密码（至少 10 位）"));
        box.addView(idInput);
        box.addView(labelInput);
        box.addView(pwInput);
        new AlertDialog.Builder(this)
                .setTitle(tr("新增学校教室"))
                .setView(box)
                .setNegativeButton(tr("取消"), null)
                .setPositiveButton(tr("创建并同步"), (d, w) -> {
                    final String roomId = idInput.getText().toString().trim().toLowerCase(Locale.ROOT);
                    final String label = labelInput.getText().toString().trim();
                    final String pw = pwInput.getText().toString();
                    final String origin = schoolOrigin;
                    final String token = schoolToken;
                    final String prevActiveBase = activeRoom != null ? activeRoom.base : null;
                    executor.execute(() -> {
                        try {
                            BoardApi.createRoom(origin, token, roomId, label, pw);
                            BoardSession.RoomStore st = BoardSession.load(this);
                            ArrayList<BoardSession.Connection> fresh = BoardApi.fetchRooms(origin, token, st.aliases);
                            Set<String> owned = BoardApi.fetchOwnedRooms(origin, token);
                            mergeSchoolRoomsPreservingActive(st, origin, fresh, prevActiveBase);
                            runOnUiThread(() -> {
                                ownedRoomIds.clear();
                                ownedRoomIds.addAll(owned);
                                syncLocalSessionState();
                                InboxPushManager.syncPushState(this);
                                markChanged();
                                Toast.makeText(this, tr("已创建并同步教室：") + label, Toast.LENGTH_SHORT).show();
                                render();
                            });
                        } catch (Exception e) {
                            String msg = e.getMessage() != null ? e.getMessage() : tr("创建教室失败。");
                            runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
                        }
                    });
                }).show();
    }

    private void showAddLanRoomDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(8), dp(18), dp(4));
        EditText addrInput = new EditText(this);
        addrInput.setSingleLine(true);
        addrInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        addrInput.setHint("192.168.1.100 或 http://192.168.1.100:18765");
        EditText pinInput = new EditText(this);
        pinInput.setSingleLine(true);
        pinInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        pinInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(8)});
        pinInput.setHint(tr("8 位配对码"));
        EditText nameInput = new EditText(this);
        nameInput.setSingleLine(true);
        nameInput.setHint(tr("教室备注名（可选）"));
        box.addView(addrInput);
        box.addView(pinInput);
        box.addView(nameInput);
        new AlertDialog.Builder(this)
                .setTitle(tr("添加局域网教室"))
                .setView(box)
                .setNegativeButton(tr("取消"), null)
                .setPositiveButton(tr("配对并添加"), (d, w) -> {
                    final String addr = addrInput.getText().toString().trim();
                    final String pin = pinInput.getText().toString().trim();
                    final String nick = nameInput.getText().toString().trim();
                    final BoardSession.Connection prevActive = activeRoom;
                    executor.execute(() -> {
                        try {
                            BoardSession.Connection parsed = BoardSession.Connection.parse(addr, pin);
                            if (!parsed.isLan()) throw new IOException(tr("请输入局域网 IPv4 地址和 8 位配对码。"));
                            String tok = BoardApi.pairLan(parsed);
                            BoardSession.Connection paired = new BoardSession.Connection(parsed.base, parsed.pin, tok, nick.isEmpty() ? parsed.base : nick, "");
                            BoardSession.RoomStore st = BoardSession.load(this);
                            st.rooms.removeIf(c -> c.base.equals(paired.base));
                            st.rooms.add(paired);
                            st.removed.remove(paired.base);
                            BoardSession.save(this, st);
                            // 退出设置后仍保留之前选中的班级；仅当此前无选中班级时设为新班级。
                            if (prevActive == null) BoardSession.setActiveConnection(this, paired);
                            runOnUiThread(() -> {
                                syncLocalSessionState();
                                markChanged();
                                Toast.makeText(this, tr("已添加局域网教室：") + paired.label(), Toast.LENGTH_SHORT).show();
                                render();
                            });
                        } catch (Exception e) {
                            String msg = e.getMessage() != null ? e.getMessage() : tr("配对失败。");
                            runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
                        }
                    });
                }).show();
    }

    // 教室编号仅在同一学校内唯一，切换账号后旧列表也不能再提交服务端操作。
    private boolean ownsRoom(BoardSession.Connection room) {
        return room.isSchool() && schoolOrigin.equals(room.serverOrigin()) && schoolToken.equals(room.token)
                && room.roomId() != null && ownedRoomIds.contains(room.roomId());
    }

    private void showManageRoomDialog(final BoardSession.Connection target, final boolean isOwned) {
        String[] actions = isOwned
                ? new String[]{tr("重命名教室（同步服务端）"), tr("重置白板登录密码（同步服务端）"), tr("删除教室（同步服务端）")}
                : new String[]{tr("设置本机别名"), tr("从本机移除此教室")};
        new AlertDialog.Builder(this)
                .setTitle(target.label())
                .setItems(actions, (d, which) -> {
                    if (isOwned) {
                        if (which == 0) showServerRenameDialog(target);
                        else if (which == 1) showResetBoardPasswordDialog(target);
                        else showServerDeleteDialog(target);
                    } else {
                        if (which == 0) showLocalAliasDialog(target);
                        else showLocalRemoveDialog(target);
                    }
                })
                .setNegativeButton(tr("取消"), null)
                .show();
    }

    private void showServerRenameDialog(final BoardSession.Connection target) {
        EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setText(target.name);
        new AlertDialog.Builder(this)
                .setTitle(tr("重命名教室（同步服务端）"))
                .setView(et)
                .setNegativeButton(tr("取消"), null)
                .setPositiveButton(tr("保存"), (d, w) -> {
                    final String newName = et.getText().toString().trim();
                    final String origin = schoolOrigin;
                    final String token = schoolToken;
                    final String roomId = target.roomId();
                    final String prevActiveBase = activeRoom != null ? activeRoom.base : null;
                    if (roomId == null || !ownsRoom(target)) return;
                    executor.execute(() -> {
                        try {
                            BoardApi.renameRoom(target.serverOrigin(), target.token, roomId, newName);
                            BoardSession.RoomStore st = BoardSession.load(this);
                            st.aliases.remove(target.base);
                            ArrayList<BoardSession.Connection> fresh = BoardApi.fetchRooms(origin, token, st.aliases);
                            mergeSchoolRoomsPreservingActive(st, origin, fresh, prevActiveBase);
                            runOnUiThread(() -> {
                                syncLocalSessionState();
                                markChanged();
                                Toast.makeText(this, tr("教室名称已同步到服务端"), Toast.LENGTH_SHORT).show();
                                render();
                            });
                        } catch (Exception e) {
                            String msg = e.getMessage() != null ? e.getMessage() : tr("重命名失败。");
                            runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
                        }
                    });
                }).show();
    }

    private void showResetBoardPasswordDialog(final BoardSession.Connection target) {
        EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        et.setHint(tr("新的白板登录密码（至少 10 位）"));
        new AlertDialog.Builder(this)
                .setTitle(tr("重置白板登录密码：") + target.label())
                .setView(et)
                .setNegativeButton(tr("取消"), null)
                .setPositiveButton(tr("保存"), (d, w) -> {
                    final String pw = et.getText().toString();
                    final String roomId = target.roomId();
                    if (roomId == null || !ownsRoom(target)) return;
                    executor.execute(() -> {
                        try {
                            BoardApi.saveBoardPassword(target.serverOrigin(), target.token, roomId, pw);
                            runOnUiThread(() -> Toast.makeText(this, tr("白板登录密码已更新，白板端需重新登录"), Toast.LENGTH_LONG).show());
                        } catch (Exception e) {
                            String msg = e.getMessage() != null ? e.getMessage() : tr("重置密码失败。");
                            runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
                        }
                    });
                }).show();
    }

    private void showServerDeleteDialog(final BoardSession.Connection target) {
        new AlertDialog.Builder(this)
                .setTitle(tr("删除教室（同步服务端）"))
                .setMessage(tr("将从服务端永久删除「") + target.label() + tr("」及其白板账号，确定继续？"))
                .setNegativeButton(tr("取消"), null)
                .setPositiveButton(tr("确认删除"), (d, w) -> {
                    final String origin = schoolOrigin;
                    final String token = schoolToken;
                    final String roomId = target.roomId();
                    final String prevActiveBase = activeRoom != null ? activeRoom.base : null;
                    if (roomId == null || !ownsRoom(target)) return;
                    executor.execute(() -> {
                        try {
                            BoardApi.deleteRoom(target.serverOrigin(), target.token, roomId);
                            BoardApi.clearLocalRoute(target.base);
                            BoardSession.prefs(this).edit().remove(target.inboxKey()).apply();
                            BoardSession.RoomStore st = BoardSession.load(this);
                            st.aliases.remove(target.base);
                            ArrayList<BoardSession.Connection> fresh = BoardApi.fetchRooms(origin, token, st.aliases);
                            Set<String> owned = BoardApi.fetchOwnedRooms(origin, token);
                            mergeSchoolRoomsPreservingActive(st, origin, fresh, prevActiveBase);
                            runOnUiThread(() -> {
                                ownedRoomIds.clear();
                                ownedRoomIds.addAll(owned);
                                syncLocalSessionState();
                                InboxPushManager.syncPushState(this);
                                markChanged();
                                Toast.makeText(this, tr("已从服务端删除教室"), Toast.LENGTH_SHORT).show();
                                render();
                            });
                        } catch (Exception e) {
                            String msg = e.getMessage() != null ? e.getMessage() : tr("删除教室失败。");
                            runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
                        }
                    });
                }).show();
    }

    private void showLocalAliasDialog(final BoardSession.Connection target) {
        EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setText(target.alias);
        new AlertDialog.Builder(this)
                .setTitle(tr("设置本机别名"))
                .setView(et)
                .setNegativeButton(tr("取消"), null)
                .setPositiveButton(tr("保存"), (d, w) -> {
                    String alias = et.getText().toString().trim();
                    BoardSession.RoomStore st = BoardSession.load(this);
                    if (alias.isEmpty()) st.aliases.remove(target.base);
                    else st.aliases.put(target.base, alias);
                    for (int i = 0; i < st.rooms.size(); i++) {
                        if (st.rooms.get(i).base.equals(target.base)) {
                            st.rooms.set(i, st.rooms.get(i).withAlias(alias));
                        }
                    }
                    BoardSession.save(this, st);
                    syncLocalSessionState();
                    markChanged();
                    render();
                }).show();
    }

    private void showLocalRemoveDialog(final BoardSession.Connection target) {
        new AlertDialog.Builder(this)
                .setTitle(tr("从本机移除此教室"))
                .setMessage(tr("仅从本机列表移除「") + target.label() + tr("」，不会删除服务端教室。"))
                .setNegativeButton(tr("取消"), null)
                .setPositiveButton(tr("移除"), (d, w) -> {
                    BoardSession.RoomStore st = BoardSession.load(this);
                    BoardApi.clearLocalRoute(target.base);
                    BoardSession.prefs(this).edit().remove(target.inboxKey()).apply();
                    st.rooms.removeIf(c -> c.base.equals(target.base));
                    st.removed.add(target.base);
                    BoardSession.save(this, st);
                    if (activeRoom != null && activeRoom.base.equals(target.base)) {
                        BoardSession.setActiveConnection(this, st.rooms.isEmpty() ? null : st.rooms.get(0));
                    }
                    syncLocalSessionState();
                    InboxPushManager.syncPushState(this);
                    markChanged();
                    render();
                }).show();
    }

    // 合并最新学校教室列表并尽量维持进入设置前选中的班级；若原班级已删除则切到第一个可用教室。
    private void mergeSchoolRoomsPreservingActive(BoardSession.RoomStore st, String origin,
                                                  ArrayList<BoardSession.Connection> fresh, String prevActiveBase) {
        ArrayList<BoardSession.Connection> kept = new ArrayList<>();
        for (BoardSession.Connection c : st.rooms) {
            if (!c.isSchool() || !origin.equals(c.serverOrigin())) kept.add(c);
        }
        for (BoardSession.Connection r : fresh) {
            if (!st.removed.contains(r.base)) kept.add(r);
        }
        st.rooms.clear();
        st.rooms.addAll(kept);
        BoardSession.save(this, st);
        BoardSession.Connection restored = null;
        if (prevActiveBase != null) {
            for (BoardSession.Connection c : st.rooms) {
                if (prevActiveBase.equals(c.base)) { restored = c; break; }
            }
        }
        if (restored == null && !st.rooms.isEmpty()) restored = st.rooms.get(0);
        BoardSession.setActiveConnection(this, restored);
    }

    private void confirmSignOut() {
        if (!hasSchoolSession()) return;
        final String origin = schoolOrigin;
        final String token = schoolToken;
        new AlertDialog.Builder(this)
                .setTitle(tr("退出登录"))
                .setMessage(tr("将清除当前学校服务器在本机的登录会话，保留其他学校和局域网白板配对。"))
                .setNegativeButton(tr("取消"), null)
                .setPositiveButton(tr("退出登录"), (d, w) -> {
                    BoardSession.RoomStore store = BoardSession.load(this);
                    SharedPreferences.Editor ed = BoardSession.prefs(this).edit();
                    Iterator<BoardSession.Connection> it = store.rooms.iterator();
                    while (it.hasNext()) {
                        BoardSession.Connection c = it.next();
                        if (origin.equals(c.serverOrigin()) && token.equals(c.token)) {
                            BoardApi.clearLocalRoute(c.base);
                            ed.remove(c.inboxKey());
                            it.remove();
                        }
                    }
                    ed.remove("session").remove("user").apply();
                    BoardSession.save(this, store);
                    BoardSession.setActiveConnection(this, store.rooms.isEmpty() ? null : store.rooms.get(0));
                    BoardApi.logoutAsync(origin, token);
                    InboxPushManager.syncPushState(this);
                    markChanged();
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
        if (selected >= 0 && selected < items.length) sp.setSelection(selected, false);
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
