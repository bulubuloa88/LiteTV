-keep class com.litetv.iptv.** { *; }
# [v1.0.3] Giữ lại class FFmpegAudioRenderer vì Media3 nạp bằng reflection khi chạy bản release
-keep class androidx.media3.decoder.ffmpeg.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
-keepattributes *Annotation*
