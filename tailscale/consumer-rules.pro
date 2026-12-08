-keep class com.catclub.tailscale.TailscaleNative { *; }
-keep class com.catclub.tailscale.IVpnProtector** { *; }
-keep class com.catclub.tailscale.ITailscaleCallback** { *; }
-keep class com.catclub.tailscale.ITailscaleService** { *; }
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class com.catclub.tailscale.** {
    *** Companion;
    @kotlinx.serialization.* <fields>;
}
-keepclasseswithmembers class com.catclub.tailscale.** {
    kotlinx.serialization.KSerializer serializer(...);
}
