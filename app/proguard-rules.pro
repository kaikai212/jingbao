# ============================================================
# 鲸宝 R8 混淆规则（v8.19g296cg96，2026-11-28 防报毒）
#
# 项目自身零反射（无 Class.forName / getDeclaredMethod），混淆主要风险
# 集中在 JNI 层：native 方法按"类名+方法名"绑定，类被改名 → UnsatisfiedLinkError。
# 以下 keep 规则覆盖：OpenCV / ONNX Runtime / TFLite / ML Kit / 无障碍服务。
# ============================================================

# ① JNI 绑定：所有带 native 方法的类，类名和方法名都不能动
-keepclasseswithmembernames class * {
    native <methods>;
}

# ② OpenCV：JNI 回调按 org.opencv.** 全限定名绑定（官方 AAR 规则不全，显式兜底）
-keep class org.opencv.** { *; }
-keepclassmembers class org.opencv.** { *; }

# ③ ONNX Runtime / TFLite / ML Kit：防止 native 分配器与 Java 类名对不上
-keep class ai.onnxruntime.** { *; }
-keep class org.tensorflow.lite.** { *; }
-keep class com.google.mlkit.** { *; }
-keep class com.google.android.gms.internal.mlkit_** { *; }

# ④ 无障碍服务 + 前台服务：系统按类名反射实例化（manifest 引用 R8 会自动 keep，显式双保险）
-keep class com.skyai.assistant.acc.SkyAccessibilityService { *; }
-keep class com.skyai.assistant.capture.CaptureService { *; }
-keep class com.skyai.assistant.overlay.OverlayService { *; }

# ⑤ 枚举 values()/valueOf()（SharedPreferences 状态机、档位常量都在用）
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# ⑥ Parcelable（进程间传递的实体）
-keepclassmembers class * implements android.os.Parcelable {
    public static final ** CREATOR;
}

# ⑦ 保留注解/泛型签名：ML Kit 与 ONNX 的 API 有用注解驱动的校验
-keepattributes Signature
-keepattributes *Annotation*
-keepattributes EnclosingMethod
-keepattributes InnerClasses

# ⑧ 保留行号，混淆后崩溃堆栈仍可定位（不保留源文件名，减小信息泄露）
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
