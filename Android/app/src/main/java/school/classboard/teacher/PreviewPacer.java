package school.classboard.teacher;

// 每个预览循环独立计时，周期包含网络及解码。只串行取帧，不补发错过的帧。
final class PreviewPacer {
    private int unchanged;
    // 单生产者只允许一张待显示的位图。主线程忙时暂停取帧，避免原画占满内存。
    volatile boolean pendingDisplay;

    long delay(boolean direct, boolean control, boolean compact, boolean original,
               boolean same, long elapsedMs) {
        // same 只对应 F3|same。配对码的 display 返回整帧或待机，不参与静止计数。
        unchanged = same ? Math.min(unchanged + 1, 8) : 0;
        int period;
        if (compact) period = direct ? 250 : 750;
        else if (!direct) period = control ? 220 : 650;
        else if (unchanged >= 6) period = control ? 100 : 350;
        else if (unchanged >= 3) period = control ? 67 : 160;
        else if (original) period = control ? 67 : 83;
        else period = control ? 40 : 50;
        // 慢帧也给输入与其他请求留出间隔。小窗优先采用自己的周期，不能跟随操控提速。
        return Math.max(direct ? 5L : 60L, period - elapsedMs);
    }
}
