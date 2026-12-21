
# Advertising id is read through reflection; Play Services is optional.
-keep class com.google.android.gms.ads.identifier.AdvertisingIdClient {
    public static *** getAdvertisingIdInfo(android.content.Context);
}
-keep class com.google.android.gms.ads.identifier.AdvertisingIdClient$Info {
    public java.lang.String getId();
    public boolean isLimitAdTrackingEnabled();
}
-dontwarn com.google.android.gms.ads.identifier.**
