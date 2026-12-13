# Keep Chaquopy Python bridge classes
-keep class com.chaquo.python.** { *; }
-dontwarn com.chaquo.python.**

# Keep native JNI & custom providers/services
-keep class com.tgclone.app.FastAes { *; }
-keep class com.tgclone.app.ApkFileProvider { *; }
-keep class com.tgclone.app.BotForegroundService { *; }
-keep class com.tgclone.app.FloatingPopupService { *; }
-keep class com.tgclone.app.QuickPasteTileService { *; }
-keep class com.tgclone.app.BootReceiver { *; }
-keep interface com.tgclone.app.EngineEventListener { *; }

# Keep Media3 & Coil reflection targets
-keep class androidx.media3.** { *; }
-dontwarn androidx.media3.**
-dontwarn coil.**
