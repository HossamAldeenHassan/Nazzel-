# youtubedl-android and its extraction/JSON dependencies use reflection and
# service-provider style loading. Keep them intact if R8 is re-enabled after
# device verification.
-keep class com.yausername.youtubedl_android.** { *; }
-keep class com.yausername.ffmpeg.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-keep class org.apache.commons.compress.** { *; }
-keep class org.apache.commons.io.** { *; }
-keep class org.tukaani.xz.** { *; }
-keep class okhttp3.** { *; }
-keep interface okhttp3.** { *; }
-dontwarn com.fasterxml.jackson.**
-dontwarn okhttp3.**
-dontwarn org.apache.**
-dontwarn org.tukaani.xz.**
-dontoptimize
