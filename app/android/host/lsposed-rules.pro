# Preserve built-in libxposed API 101/102 module entry and system_server hooks
-keep class app.uniclipboard.engine.lsposed.** { *; }
-keep class * extends io.github.libxposed.api.XposedModule { *; }
-keep class * implements io.github.libxposed.api.XposedInterface$Hooker {
    public java.lang.Object intercept(io.github.libxposed.api.XposedInterface$Chain);
}
-keep class io.github.libxposed.** { *; }
-dontwarn io.github.libxposed.**
