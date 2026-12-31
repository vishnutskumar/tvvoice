# R8 Full-Mode optimization rules for TV Voice (Android TV)

# Keep AndroidManifest.xml components
-keep public class local.tvvoice.Assistant
-keep public class local.tvvoice.Sessions
-keep public class local.tvvoice.Recognizer
-keep public class local.tvvoice.Shortcut
-keep public class local.tvvoice.WakeService
-keep public class local.tvvoice.WakeBootReceiver
-keep public class local.tvvoice.Voice
-keep public class local.tvvoice.SettingsActivity
-keep public class local.tvvoice.HostSetupActivity

# Keep Jetpack Compose / Composables UI internals safely under R8
-dontwarn androidx.compose.**
-dontwarn androidx.window.extensions.**
-dontwarn androidx.window.sidecar.**
-dontwarn com.composables.**
-dontwarn com.composeunstyled.**
-dontwarn org.jetbrains.compose.**
-dontwarn kotlinx.coroutines.**

# Preserve exact JNI bridge signatures for libmww_jni.so across all ARM ABIs
-keep class local.tvvoice.MicroWakeNative {
    native <methods>;
}

# Preserve Vosk / JNA native bindings
-keep class org.vosk.** { *; }
-keep class com.sun.jna.** { *; }
-dontwarn org.vosk.**
-dontwarn com.sun.jna.**

# Strip Kotlin runtime null-assertion Intrinsics in release builds for tighter DEX & faster ART JIT/AOT
-assumenosideeffects class kotlin.jvm.internal.Intrinsics {
    static void checkNotNull(java.lang.Object);
    static void checkNotNull(java.lang.Object, java.lang.String);
    static void checkNotNullParameter(java.lang.Object, java.lang.String);
    static void checkNotNullExpressionValue(java.lang.Object, java.lang.String);
    static void checkExpressionValueIsNotNull(java.lang.Object, java.lang.String);
    static void checkParameterIsNotNull(java.lang.Object, java.lang.String);
}
