# ClassBoard Android Release R8 混淆与反还原规则
# 目标：扁平化重打包、激进重载、去除调试行号与源文件名，使反编译后无法直接还原为可编译工程。

-optimizationpasses 5
-repackageclasses 'o'
-allowaccessmodification
-overloadaggressively
-mergeinterfacesaggressively

# 抹除源文件名、行号与局部变量信息（不保留 SourceFile / LineNumberTable）
-renamesourcefileattribute ''

# 移除调试日志调用，避免暴露运行时状态与路径
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
    public static int i(...);
}

# 显式保护 AndroidManifest 入口组件类名（AAPT2 也会生成对应规则，此处兜底防止组件找不到）
-keep public class school.classboard.teacher.MainActivity
-keep public class school.classboard.teacher.CallActivity
-keep public class school.classboard.teacher.InboxActivity
-keep public class school.classboard.teacher.SettingsActivity
-keep public class school.classboard.teacher.PhotoAdjustActivity
-keep public class school.classboard.teacher.QrScannerActivity
-keep public class school.classboard.teacher.PhotoOutput
-keep public class school.classboard.teacher.InboxPushService
-keep public class school.classboard.teacher.InboxPollJobService
-keep public class school.classboard.teacher.InboxWakeReceiver
-keep public class school.classboard.teacher.BootReceiver

# 保留所有枚举的 values/valueOf，防止 R8 优化影响枚举反射
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# ZXing 二维码库无需警告
-dontwarn com.google.zxing.**

# Sherpa-ONNX 离线语音识别 JNI 绑定与配置类需完整保留，避免 R8 裁剪或重命名导致原生层查找失败
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
-dontwarn com.k2fsa.sherpa.onnx.**
