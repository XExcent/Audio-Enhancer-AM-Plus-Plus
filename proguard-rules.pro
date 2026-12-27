-keep public class com.excent.audioenhancer.QualityPlugin {
    public <init>();
}

# Preserve Android 14+ verification boundary so API 34 AudioManager/AudioMixerAttributes
# symbols never inline into AudioTrack/UsbOutput code loaded on Android 8-13.
-keep class com.excent.audioenhancer.UsbOutput34 {
    <init>(dev.amenhancer.plugin.api.PluginContext);
}
# Multi-route query is API 36+, so do not inline across the SDK guard.
-keep class com.excent.audioenhancer.UsbOutput34$Api36 { *; }

# Preserve distinct NavDisplay KClass keys so R8 does not merge empty route objects/classes.
-keep class com.excent.audioenhancer.SettingsWindowRootKey
-keep class com.excent.audioenhancer.SettingsWindowPageKey

# Preserve exact JNI class & native method signatures expected by upstream Sing v1.2 libsing_dsp.so.
-keep class org.francasio.sing.** { *; }

# Preserve ONNX Runtime Java API & JNI native signatures expected by libonnxruntime4j_jni.so
# and reflective OnnxRuntime.initialiseAPIBase(23) initialization.
-keep class ai.onnxruntime.** { *; }

# Preserve exact JNI class & native method signatures for libaudioenhancer_usb.so.
-keep class moe.ouom.neriplayer.core.player.usb.transport.UsbExclusiveNativeBridge { native <methods>; }

-allowaccessmodification
-repackageclasses 'c'

# Compile-time / optional AndroidX, Compose & ONNX Runtime annotations/references absent at runtime
-dontwarn kotlin.jvm.internal.**
-dontwarn org.jetbrains.annotations.**
-dontwarn androidx.annotation.**
-dontwarn androidx.compose.**
-dontwarn org.jetbrains.compose.**
-dontwarn top.yukonga.miuix.kmp.**
-dontwarn kotlinx.coroutines.**
-dontwarn dev.amenhancer.plugin.api.**
-dontwarn ai.onnxruntime.**
