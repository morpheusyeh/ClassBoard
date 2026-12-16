// 统一管理 App Craft Pro 视觉色系、柔光底场、玻璃卡片、同心圆角、字体与按压反馈。
package school.classboard.teacher;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.*;
import android.os.Build;
import android.provider.Settings;
import android.view.*;
import android.widget.Button;
import android.widget.TextView;

final class BoardAppearance {
    enum ColorFamily {
        OCEAN("ocean", "海蓝", 0xff17598c, 0xff6bbaf7),
        PINE("pine", "松绿", 0xff14614f, 0xff63cca8),
        IRIS("iris", "鸢尾紫", 0xff5e4294, 0xffbda6f5),
        CLAY("clay", "陶棕", 0xff854a2b, 0xfff0ab7a);

        final String key, titleZh;
        final int action, highlight;

        ColorFamily(String key, String titleZh, int action, int highlight) {
            this.key = key;
            this.titleZh = titleZh;
            this.action = action;
            this.highlight = highlight;
        }

        int tint(boolean dark) {
            return dark ? highlight : action;
        }

        static ColorFamily fromKey(String k) {
            for (ColorFamily f : values()) if (f.key.equals(k)) return f;
            return OCEAN;
        }
    }

    enum TextTone {
        SYSTEM("system", "系统", 0xff1c1c1e, 0xfff2f2f7),
        GRAPHITE("graphite", "石墨灰", 0xff2e363d, 0xffd9e0e8),
        NAVY("navy", "墨蓝", 0xff1f3b5e, 0xffccdefc),
        SEPIA("sepia", "暖棕", 0xff523829, 0xfff5dbbd);

        final String key, titleZh;
        final int lightColor, darkColor;

        TextTone(String key, String titleZh, int lightColor, int darkColor) {
            this.key = key;
            this.titleZh = titleZh;
            this.lightColor = lightColor;
            this.darkColor = darkColor;
        }

        int color(boolean dark) {
            return dark ? darkColor : lightColor;
        }

        static TextTone fromKey(String k) {
            for (TextTone t : values()) if (t.key.equals(k)) return t;
            return SYSTEM;
        }
    }

    final boolean dark;
    final ColorFamily family;
    final TextTone textTone;
    final int bg, surface, field, line, ink, muted, subtle;
    final int accent, accentSoft, green, greenSoft, red, redSoft, stopRed, stopRedPressed;
    final int noticeProgress, noticeSuccess, noticeError;
    final Typeface fontRegular, fontBold;

    private static Typeface cachedRegular, cachedBold;

    private BoardAppearance(Context ctx, boolean dark) {
        this.dark = dark;
        SharedPreferences p = BoardSession.prefs(ctx);
        this.family = ColorFamily.fromKey(p.getString(BoardSession.KEY_FAMILY, "ocean"));
        this.textTone = TextTone.fromKey(p.getString(BoardSession.KEY_TEXT_TONE, "system"));
        this.accent = family.tint(dark);
        this.accentSoft = withAlpha(accent, dark ? 0x38 : 0x22);
        this.green = dark ? 0xff4cd97b : 0xff146e4f;
        this.greenSoft = dark ? 0xff1c3d2f : 0xffe5f7ee;
        this.red = dark ? 0xffff6961 : 0xffb0292e;
        this.redSoft = dark ? 0xff472326 : 0xfffdecec;
        this.stopRed = 0xffab1f36;
        this.stopRedPressed = 0xff731421;
        this.bg = dark ? 0xff111317 : 0xfff2f4f8;
        this.surface = dark ? 0xd920232a : 0xd9ffffff;
        this.field = dark ? 0xff2b2f38 : 0xfff0f3f7;
        this.line = dark ? 0x38ffffff : 0x24172433;
        this.ink = textTone.color(dark);
        this.muted = dark ? 0xffb8bec9 : 0xff5b6472;
        this.subtle = dark ? 0xff8d95a3 : 0xff818a99;
        this.noticeProgress = dark ? 0xff91c7ff : 0xff1f59b0;
        this.noticeSuccess = dark ? 0xff82e0ab : 0xff14633b;
        this.noticeError = dark ? 0xffff9c99 : 0xffb0292e;
        loadFonts(ctx);
        this.fontRegular = cachedRegular;
        this.fontBold = cachedBold;
    }

    static BoardAppearance of(Context ctx, boolean dark) {
        return new BoardAppearance(ctx, dark);
    }

    private static void loadFonts(Context ctx) {
        if (cachedRegular != null && cachedBold != null) return;
        try {
            cachedRegular = Typeface.createFromAsset(ctx.getAssets(), "fonts/ClassBoardSans-Regular.ttf");
            cachedBold = Typeface.createFromAsset(ctx.getAssets(), "fonts/ClassBoardSans-Bold.ttf");
        } catch (Exception e) {
            cachedRegular = Typeface.SANS_SERIF;
            cachedBold = Typeface.DEFAULT_BOLD;
        }
    }

    static int withAlpha(int color, int alpha) {
        return (color & 0x00ffffff) | ((alpha & 0xff) << 24);
    }

    static boolean reduceMotion(Context ctx) {
        try {
            float scale = Settings.Global.getFloat(ctx.getContentResolver(), Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
            return scale == 0f;
        } catch (Exception e) {
            return false;
        }
    }

    static int dp(Context ctx, int value) {
        return Math.round(value * ctx.getResources().getDisplayMetrics().density);
    }

    // 四极柔光底场：为液态玻璃卡片提供可折射的柔和背景光晕。
    Drawable backdropDrawable() {
        return new Drawable() {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override public void draw(Canvas canvas) {
                Rect b = getBounds();
                float w = b.width(), h = b.height();
                if (w <= 0 || h <= 0) return;
                paint.setShader(null);
                paint.setColor(bg);
                canvas.drawRect(b, paint);
                int a1 = dark ? 0x33 : 0x42;
                int a2 = dark ? 0x22 : 0x2c;
                drawGlow(canvas, 0, 0, Math.max(w, h) * 0.62f, withAlpha(family.highlight, a1));
                drawGlow(canvas, w, 0, Math.max(w, h) * 0.54f, withAlpha(0xfff0b885, a2));
                drawGlow(canvas, 0, h, Math.max(w, h) * 0.60f, withAlpha(0xff7ac2a8, a2));
                drawGlow(canvas, w, h, Math.max(w, h) * 0.52f, withAlpha(0xff9ebae3, a2));
            }
            private void drawGlow(Canvas c, float cx, float cy, float r, int color) {
                if (r <= 1f) return;
                paint.setShader(new RadialGradient(cx, cy, r, color, 0x00000000, Shader.TileMode.CLAMP));
                c.drawCircle(cx, cy, r, paint);
            }
            @Override public void setAlpha(int alpha) {}
            @Override public void setColorFilter(ColorFilter cf) {}
            @Override public int getOpacity() { return PixelFormat.OPAQUE; }
        };
    }

    // 液态玻璃卡片：清透底面 + 顶左 1.5px 镜面亮棱 + 主角卡淡淡色系透光。
    Drawable glassCard(Context ctx, int radiusDp, boolean accented) {
        float r = dp(ctx, radiusDp);
        GradientDrawable base = new GradientDrawable();
        base.setCornerRadius(r);
        if (accented) {
            int start = dark ? 0xe0222731 : 0xe8ffffff;
            int end = withAlpha(family.highlight, dark ? 0x36 : 0x2c);
            base.setColors(new int[]{start, blend(start, end)});
            base.setOrientation(GradientDrawable.Orientation.TL_BR);
        } else {
            base.setColor(surface);
        }
        int strokeColor = dark ? (accented ? withAlpha(family.highlight, 0x55) : 0x38ffffff)
                : (accented ? withAlpha(family.action, 0x38) : 0xc8ffffff);
        base.setStroke(Math.max(1, dp(ctx, 1)), strokeColor);
        return base;
    }

    private static int blend(int base, int overlay) {
        int oa = (overlay >>> 24) & 0xff;
        int inv = 255 - oa;
        int r = (((base >> 16) & 0xff) * inv + ((overlay >> 16) & 0xff) * oa) / 255;
        int g = (((base >> 8) & 0xff) * inv + ((overlay >> 8) & 0xff) * oa) / 255;
        int b = ((base & 0xff) * inv + (overlay & 0xff) * oa) / 255;
        return (base & 0xff000000) | (r << 16) | (g << 8) | b;
    }

    GradientDrawable rounded(Context ctx, int color, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(ctx, radiusDp));
        return d;
    }

    Drawable buttonSkin(Context ctx, int bgColor, int radiusDp, int strokeColor) {
        GradientDrawable fill = rounded(ctx, bgColor, radiusDp);
        if (strokeColor != 0) fill.setStroke(Math.max(1, dp(ctx, 1)), strokeColor);
        GradientDrawable mask = rounded(ctx, Color.BLACK, radiusDp);
        int ripple = dark ? 0x33ffffff : 0x24000000;
        return new RippleDrawable(ColorStateList.valueOf(ripple), fill, mask);
    }

    void styleText(TextView tv, boolean bold) {
        tv.setTypeface(bold ? fontBold : fontRegular);
    }

    void applyCardElevation(Context ctx, View card, boolean accented) {
        card.setElevation(dp(ctx, accented ? 6 : 2));
        if (Build.VERSION.SDK_INT >= 28) {
            int shadow = withAlpha(family.action, dark ? 0x55 : (accented ? 0x38 : 0x1e));
            card.setOutlineAmbientShadowColor(shadow);
            card.setOutlineSpotShadowColor(shadow);
        }
    }

    @SuppressWarnings("ClickableViewAccessibility")
    static void attachPressFeedback(View v) {
        v.setOnTouchListener((view, event) -> {
            int act = event.getActionMasked();
            boolean reduced = reduceMotion(view.getContext());
            if (act == MotionEvent.ACTION_DOWN) {
                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                if (!reduced) view.animate().scaleX(0.96f).scaleY(0.96f).setDuration(90).start();
            } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                if (!reduced) view.animate().scaleX(1f).scaleY(1f).setDuration(140).start();
            }
            return false;
        });
    }

    void styleStopButton(Context ctx, Button b) {
        b.setTextColor(Color.WHITE);
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        styleText(b, true);
        b.setBackground(buttonSkin(ctx, stopRed, 12, 0x33ffffff));
        attachPressFeedback(b);
    }
}
