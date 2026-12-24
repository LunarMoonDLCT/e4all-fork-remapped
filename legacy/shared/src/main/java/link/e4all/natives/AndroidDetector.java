package link.e4all.natives;

import java.io.File;
import java.nio.file.Path;

public final class AndroidDetector {
    private AndroidDetector() {
    }

    public static boolean isAndroid() {
        String vendor = System.getProperty("java.vendor", "");
        String vmName = System.getProperty("java.vm.name", "");
        String osName = System.getProperty("os.name", "").toLowerCase();
        String osVersion = System.getProperty("os.version", "").toLowerCase();
        String runtimeName = System.getProperty("java.runtime.name", "").toLowerCase();
        return vendor.contains("Android")
                || vmName.contains("Dalvik")
                || osName.contains("android")
                || osVersion.contains("android")
                || runtimeName.contains("android")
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