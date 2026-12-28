# P2P Screen 移植模块在宿主 release 构建（R8 开启）里的 keep 规则。
# 原工程的 release 不开混淆；Pixie 的 release 开。原样搬进来的代码靠这些规则保持 JNI/反射可达。
#
# WebRTC：libjingle_peerconnection 的 native 层按类名/方法名回调 Java（Observer、Sink、
# CapsureCapability 之类），混淆后回调落空，画面黑屏或直接崩。
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**

# jni_zero：libjingle_peerconnection_so 的 JNI_OnLoad 在 loadLibrary 时按名字查
# org.jni_zero.JniZero（注册入口）。R8 没保它 → ClassNotFoundException → native 里
# GetStaticMethodID 拿到 null → SIGABRT（release 实测：RemoteActivity 已渲染、
# PanelHandle 已 layout，进程在 4 秒内崩死，宿主侧表现为 join 后 4 秒 left）。
# 静态验证：R8 后 classes.dex 里 org/jni_zero 出现 0 次（org/webrtc 有 20 次）。
-keep class org.jni_zero.** { *; }
-dontwarn org.jni_zero.**

# zxing-android-embedded 的扫码 Activity 由 ScanContract 按类名启动，AAR 自带部分规则，这里兜底。
-keep class com.journeyapps.barcodescanner.** { *; }
-keep class com.google.zxing.** { *; }
-dontwarn com.google.zxing.**
