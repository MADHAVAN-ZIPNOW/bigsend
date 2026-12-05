# BouncyCastle J-PAKE: we build ECSchnorrZKP through its package-private constructor (see JpakeSession.kt)
-keep class org.bouncycastle.crypto.agreement.ecjpake.** { *; }
-dontwarn org.bouncycastle.**

# zstd-jni: native methods are bound by name from C, so names and classes must stay
-keep class com.github.luben.zstd.** { *; }
-keepclassmembers class com.github.luben.zstd.** { native <methods>; }
# JPEG XL bridge (native/jxl-jni): the C++ side looks these functions up by exact name
-keep class com.bigsend.app.compress.JxlNative { *; }
-keep class com.bigsend.app.compress.JxlNative$Companion { *; }
-keepclasseswithmembernames,includedescriptorclasses class * { native <methods>; }
