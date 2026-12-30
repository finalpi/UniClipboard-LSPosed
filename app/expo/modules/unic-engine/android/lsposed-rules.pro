# Preserve built-in libxposed API 101/102 module entry and system_server hooks
-keep class app.uniclipboard.engine.lsposed.** { *; }
-keep class io.github.libxposed.** { *; }
-dontwarn io.github.libxposed.**
