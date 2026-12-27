# 暂无需要保留的反射类；ML Kit 模型随包打入，无需 keep 规则

# v2.02：JNI 桥接类由 native 层按类名/方法签名回调，必须完整保留
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keepclasseswithmembernames class * { native <methods>; }
# ML Kit 通过反射/服务加载注册组件，保留其公开入口
-keep class com.google.mlkit.** { *; }
-keep class com.google.android.gms.internal.mlkit_vision_text** { *; }
-dontwarn com.google.mlkit.**
-dontwarn org.checkerframework.**
