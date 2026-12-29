# Proguard rules for Telegram Uploader
-keepattributes *Annotation*
-dontwarn okhttp3.**
-dontwarn okio.**

# TDLib JNI bindings (Full flavor only)
-keep class org.drinkless.tdlib.** { *; }
-keepclassmembers class org.drinkless.tdlib.** { *; }
-dontwarn org.drinkless.tdlib.**
