# Production R8 / ProGuard rules for winBoot

# CRITICAL: Preserve JNI methods & callbacks invoked from native libwinboot_ntfs.so
-keep class com.winboot.usb.fs.NtfsNative {
    native <methods>;
    public *;
}
-keep class com.winboot.usb.fs.NtfsBlockCallback {
    public int readBlocks(long, int, byte[]);
    public int writeBlocks(long, int, byte[]);
    public void onLog(int, java.lang.String);
}

# Preserve bundled XZ decompression library classes used for .img.xz images
-keep class org.tukaani.xz.** { *; }

# Keep Android USB / foreground service entrypoints clean
-keep class com.winboot.usb.service.FlashForegroundService { *; }
-keep class com.winboot.usb.MainActivity { *; }

# Preserve line numbers for clean crash stack traces in ProcessLogStore
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Suppress harmless warnings from optional unused classes
-dontwarn java.lang.management.**
