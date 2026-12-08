-keep public class com.excent.audioenhancer.QualityPlugin {
    public <init>();
}

# Preserve Android 14+ verification boundary so API 34 AudioManager/AudioMixerAttributes
# symbols never inline into AudioTrack/UsbOutput code loaded on Android 8-13.
-keep class com.excent.audioenhancer.UsbOutput34 {
    <init>(dev.amenhancer.plugin.api.PluginContext);
}

# Preserve distinct NavDisplay KClass keys so R8 does not merge empty route objects/classes.
-keep class com.excent.audioenhancer.SettingsWindowRootKey
-keep class com.excent.audioenhancer.SettingsWindowPageKey

-allowaccessmodification
-repackageclasses 'c'

# Compile-time / optional AndroidX & Compose annotations absent at runtime
-dontwarn kotlin.jvm.internal.**
-dontwarn org.jetbrains.annotations.**
-dontwarn androidx.annotation.**
-dontwarn androidx.compose.**
-dontwarn org.jetbrains.compose.**
-dontwarn top.yukonga.miuix.kmp.**
-dontwarn kotlinx.coroutines.**
-dontwarn dev.amenhancer.plugin.api.**
