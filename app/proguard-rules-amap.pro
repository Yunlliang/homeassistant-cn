# R8 / ProGuard rules for the AMap Location SDK (com.amap.api:location),
# which is bundled only in the `full` flavor and ships no consumer ProGuard rules.

# Official AMap Location SDK keep rules.
-keep class com.amap.api.location.** { *; }
-keep class com.amap.api.fence.** { *; }
-keep class com.amap.apis.** { *; }
-keep class com.loc.** { *; }
-keep class com.autonavi.aps.amapapi.model.** { *; }

# Native methods registered via JNI_OnLoad (RegisterNatives) in libapssdk.so, and Java
# classes/members accessed via JNI FindClass/GetFieldID/GetMethodID and internal reflection.
-keep class com.autonavi.jni.location.security.NativeCore { *; }
-keep class com.amap.location.** { *; }
-keep class com.autonavi.aps.** { *; }

# Optional compile-time references inside the prebuilt AMap Location SDK artifact that are not
# bundled with com.amap.api:location:11.3.000.
-dontwarn com.amap.ams.gnss.GnssSoftLocator
-dontwarn net.jafama.FastMath
