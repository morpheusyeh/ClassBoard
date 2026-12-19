package school.classboard.teacher;

import android.app.Activity;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.os.Build;
import android.os.Debug;
import android.os.Process;
import java.security.MessageDigest;

/**
 * 发布版运行时完整性与防二次打包校验。
 * 仅在 Release 构建中生效：校验包名、禁止被篡改开启 debuggable/调试器、
 * 并在编译期注入了固定证书指纹时核对 APK 签名 SHA-256。
 */
final class IntegrityGuard {
    private static volatile int cachedState = 0; // 0=未检 1=通过 -1=失败

    private IntegrityGuard() {}

    static boolean verify(Context context) {
        if (BuildConfig.DEBUG) {
            cachedState = 1;
            return true;
        }
        if (cachedState == 1) return !Debug.isDebuggerConnected();
        if (context == null) return false;
        boolean ok = checkPackageAndDebuggable(context) && checkSigner(context);
        cachedState = ok ? 1 : -1;
        return ok;
    }

    static boolean isVerified() {
        if (BuildConfig.DEBUG) return true;
        return cachedState != -1 && !Debug.isDebuggerConnected();
    }

    static void enforce(Activity activity) {
        if (!verify(activity)) {
            try { activity.finishAffinity(); } catch (Throwable ignored) {}
            Process.killProcess(Process.myPid());
        }
    }

    private static boolean checkPackageAndDebuggable(Context context) {
        if (!BuildConfig.APPLICATION_ID.equals(context.getPackageName())) return false;
        ApplicationInfo info = context.getApplicationInfo();
        if (info == null || (info.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0) return false;
        return !Debug.isDebuggerConnected();
    }

    @SuppressWarnings("deprecation")
    private static boolean checkSigner(Context context) {
        String expected = BuildConfig.EXPECTED_SIGNER_SHA256;
        if (expected == null || expected.length() != 64) return true;
        try {
            PackageManager pm = context.getPackageManager();
            Signature[] sigs;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageInfo pi = pm.getPackageInfo(context.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
                SigningInfo si = pi.signingInfo;
                if (si == null) return false;
                sigs = si.hasMultipleSigners() ? si.getApkContentsSigners() : si.getSigningCertificateHistory();
            } else {
                PackageInfo pi = pm.getPackageInfo(context.getPackageName(), PackageManager.GET_SIGNATURES);
                sigs = pi.signatures;
            }
            if (sigs == null || sigs.length == 0) return false;
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (Signature s : sigs) {
                if (s == null) continue;
                byte[] digest = md.digest(s.toByteArray());
                if (constantEqual(hex(digest), expected)) return true;
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String hex(byte[] data) {
        final char[] digits = "0123456789abcdef".toCharArray();
        char[] out = new char[data.length * 2];
        for (int i = 0; i < data.length; i++) {
            int v = data[i] & 0xFF;
            out[i * 2] = digits[v >>> 4];
            out[i * 2 + 1] = digits[v & 0x0F];
        }
        return new String(out);
    }

    private static boolean constantEqual(String a, String b) {
        if (a == null || b == null || a.length() != b.length()) return false;
        int diff = 0;
        for (int i = 0; i < a.length(); i++) {
            diff |= Character.toLowerCase(a.charAt(i)) ^ Character.toLowerCase(b.charAt(i));
        }
        return diff == 0;
    }
}
