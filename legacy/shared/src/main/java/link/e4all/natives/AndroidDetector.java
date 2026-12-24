package link.e4all.natives;

import java.io.File;
import java.nio.file.Path;

public final class AndroidDetector {
    private static volatile String detectedReason = null;
    private static volatile Boolean isAndroidCached = null;

    private AndroidDetector() {
    }

    public static boolean isAndroid() {
        if (isAndroidCached != null) {
            return isAndroidCached;
        }
        String vendor = System.getProperty("java.vendor", "");
        String vmName = System.getProperty("java.vm.name", "");
        String osName = System.getProperty("os.name", "").toLowerCase();
        String osVersion = System.getProperty("os.version", "").toLowerCase();
        String runtimeName = System.getProperty("java.runtime.name", "").toLowerCase();
        String javaHome = System.getProperty("java.home", "").toLowerCase();
        boolean android = vendor.contains("Android")
                || vmName.contains("Dalvik")
                || osName.contains("android")
                || osVersion.contains("android")
                || runtimeName.contains("android")
                || javaHome.contains("/data/user/")
                || javaHome.contains("/data/data/")
                || System.getenv("POJAV_RENDERER") != null
                || System.getenv("POJAV_VERSION") != null
                || System.getenv("POJAV_LAUNCHER") != null
                || System.getenv("POJAV_NATIVEDIR") != null
                || System.getenv("ANDROID_ROOT") != null
                || System.getenv("ANDROID_DATA") != null
                || System.getenv("ANDROID_RUNTIME_ROOT") != null
                || System.getProperty("pojav.path.minecraft") != null
                || new File("/system/build.prop").exists()
                || new File("/system/bin/linker64").exists()
                || new File("/system/bin/linker").exists()
                || new File("/system/lib64/libc.so").exists();

        if (android) {
            if (System.getenv("POJAV_LAUNCHER") != null || System.getenv("POJAV_RENDERER") != null) {
                detectedReason = "PojavLauncher environment detected";
            } else if (javaHome.contains("/data/")) {
                detectedReason = "Android app-internal runtime path: " + javaHome;
            } else if (vmName.contains("Dalvik") || vendor.contains("Android")) {
                detectedReason = "Android Dalvik/ART VM (" + vmName + ")";
            } else {
                detectedReason = "Android system Bionic/Linker files present";
            }
        } else {
            detectedReason = "desktop runtime (" + osName + "/" + System.getProperty("os.arch", "") + ")";
        }
        isAndroidCached = android;
        return android;
    }

    public static String reason() {
        isAndroid();
        return detectedReason != null ? detectedReason : "unknown";
    }

    public static boolean isAccessibleExecutableDir(Path path) {
        if (path == null) {
            return false;
        }
        String abs = path.toAbsolutePath().toString().replace('\\', '/');
        if (abs.length() >= 2 && abs.charAt(1) == ':') {
            abs = abs.substring(2);
        }
        if (abs.startsWith("/storage/") || abs.startsWith("/storage")
                || abs.startsWith("/sdcard/") || abs.startsWith("/sdcard")
                || abs.startsWith("/mnt/sdcard/") || abs.startsWith("/mnt/sdcard")
                || abs.startsWith("/mnt/user/")
                || abs.startsWith("/mnt/runtime/")
                || abs.startsWith("/mnt/media_rw/")) {
            return false;
        }
        return abs.startsWith("/data/") || abs.startsWith("/data")
                || abs.startsWith("/mnt/expand/") || abs.startsWith("/mnt/expand");
    }
}