# libbox (gomobile) classes are reached reflectively from native code.
-keep class io.nekohasekai.libbox.** { *; }
-keep class go.** { *; }
-dontwarn io.nekohasekai.libbox.**
-dontwarn go.**
# Keep our own entry points explicit.
-keep class app.windbro.MainActivity { *; }
-keep class app.windbro.TunnelService { *; }
