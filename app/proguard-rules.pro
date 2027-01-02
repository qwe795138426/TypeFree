# Preserve generic signatures, annotations, and stack trace line info for Gson TypeToken & crash reports
-keepattributes Signature, *Annotation*, EnclosingMethod, InnerClasses, SourceFile, LineNumberTable
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken

# Safety net for any DTO using Gson @SerializedName
-keepclassmembers,allowobfuscation class * {
    @com.google.gson.annotations.SerializedName <fields>;
}

# Keep data & offline models (including default no-arg <init>() and all fields) for Gson / reflection serialization
-keep class com.typefree.ime.data.** {
    <init>(...);
    <fields>;
    *;
}
-keep class com.typefree.core.offline.** {
    <init>(...);
    <fields>;
    *;
}
-keep class com.typefree.core.ime.trigger.** {
    <init>(...);
    <fields>;
    *;
}
-keep class com.typefree.ime.localai.SlmDownloadSource {
    <init>(...);
    <fields>;
    *;
}
-keep class com.typefree.ime.localai.PersistedRegistryFile {
    <init>(...);
    <fields>;
    *;
}
-keep class com.typefree.ime.network.GitHubReleaseDto {
    <init>(...);
    <fields>;
    *;
}
-keep class com.typefree.ime.network.GitHubAssetDto {
    <init>(...);
    <fields>;
    *;
}

# Keep Sherpa-ONNX JNI classes (bundled AAR proguard.txt is empty)
-keep class com.k2fsa.sherpa.onnx.** { *; }

# R5: ART rejected the optimized QWERTY composable (float used in if-eqz).
# Keep only this file facade out of R8 transformations.
-keep class com.typefree.ime.ime.BuiltInQwertyKeyboardKt { *; }

# vc201: R8 8.10.24 wrote the Boolean to v87 instead of v343 in the voice coroutine.
# Preserve this call boundary and its enum argument; do not inline the conversion.
-keepclassmembers class com.typefree.ime.ime.VoiceController {
    private boolean commitResolvedOutput(java.lang.String, java.lang.String, long, com.typefree.ime.data.VoiceIntentMode);
}

# Keep cross-process AIDL interfaces and Parcelables for :local_ai service
-keep class com.typefree.ime.localai.AsrParams { *; }
-keep class com.typefree.ime.localai.GenRequest { *; }
-keep class com.typefree.ime.localai.RuntimeMetrics { *; }
-keep interface com.typefree.ime.localai.ILocalAiService { *; }
-keep interface com.typefree.ime.localai.IAsrCallback { *; }
-keep interface com.typefree.ime.localai.ITokenCallback { *; }
-keep class com.typefree.ime.localai.ILocalAiService$** { *; }
-keep class com.typefree.ime.localai.IAsrCallback$** { *; }
-keep class com.typefree.ime.localai.ITokenCallback$** { *; }
