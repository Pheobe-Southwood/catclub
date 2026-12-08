-keep class com.catclub.tailscale.TailscaleNative { *; }
-keep class com.catclub.tailscale.IVpnProtector** { *; }
-keep class com.catclub.tailscale.ITailscaleCallback** { *; }
-keep class com.catclub.tailscale.ITailscaleService** { *; }
-keepclassmembers class com.catclub.tailscale.** {
    @kotlinx.serialization.* <fields>;
}
