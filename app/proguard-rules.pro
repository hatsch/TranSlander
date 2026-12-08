# Disable obfuscation (keep optimization)
-dontobfuscate

# Strip verbose/debug/info logs from release builds.
# Transcribed speech is passed through Log.i/Log.d at several call sites;
# leaving them in would leak every utterance into logcat / bug reports.
# Log.w and Log.e are kept so real errors still surface.
-assumenosideeffects class android.util.Log {
    public static *** v(...);
    public static *** d(...);
    public static *** i(...);
}

# sherpa-onnx
-keep class com.k2fsa.sherpa.onnx.** { *; }

# OkHttp
-keep class okhttp3.** { *; }
-keep interface okhttp3.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**

# Kotlin Coroutines
-keepclassmembers class kotlinx.coroutines.** { *; }
-dontwarn kotlinx.coroutines.**

# Keep native methods
-keepclasseswithmembernames class * {
    native <methods>;
}

# Keep services (referenced in AndroidManifest)
-keep class com.translander.service.TextInjectionService { *; }
-keep class com.translander.service.FloatingMicService { *; }
-keep class com.translander.transcribe.AudioMonitorService { *; }

# Keep broadcast receivers
-keep class com.translander.receiver.BootReceiver { *; }

# Keep activities launched via intent
-keep class com.translander.transcribe.TranscribeActivity { *; }
