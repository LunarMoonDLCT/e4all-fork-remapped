package link.e4all.natives;

import org.tinylog.Logger;
import org.tinylog.TaggedLogger;

import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

public final class AndroidNatives {
    private static final TaggedLogger LOGGER = Logger.tag("e4mc_remapped");
    public static final Map<String, String> LOAD_STATUS = new LinkedHashMap<>();
    private static final AtomicBoolean USER_NOTIFIED = new AtomicBoolean();
    public static volatile Path activeLoadDir;
    public static volatile String lastError = "none";
    private static volatile boolean quicheNativeAvailable;
    private static volatile boolean irohNativeAvailable;
    private static volatile CompletableFuture<Boolean> preparation;

    private AndroidNatives() {
    }

    public static synchronized void prepare() {
        if (!AndroidDetector.isAndroid() || preparation != null) return;
        String abi = abi();
        if (!isSupportedAbi(abi)) {
            lastError = "unsupported Android ABI: " + abi;
            LOGGER.warn("e4mc remapped: Android ABI {} is not present in the native release", abi);
            reportUnavailable("e4mc remapped: Android ABI " + abi + " is not supported yet. Run /lan4i doctor for details.");
            preparation = CompletableFuture.completedFuture(false);
            return;
        }
        NativePlatform platform = platform();
        preparation = NativeDownloader.prepareFiles(AndroidNativeFamily.INSTANCE, platform)
                .thenApply(AndroidNatives::load)
                .exceptionally(error -> {
                    Throwable cause = error.getCause() == null ? error : error.getCause();
                    lastError = cause.toString();
                    quicheNativeAvailable = false;
                    irohNativeAvailable = false;
                    LOGGER.warn("e4mc remapped: Android native download or verification failed", cause);
                    reportUnavailable();
                    return false;
                });
    }

    private static boolean load(Map<String, Path> files) {
        try {
            Path cxx = required(files, "libc++_shared.so");
            Path shim = required(files, "libcxxpreload.so");
            required(files, "libiroh_java.so");
            Path quiche = stageQuicheForLoad(required(files, "libnetty_quiche.so"));

            Path execDir = pickExecDirectory();
            if (execDir != null) {
                activeLoadDir = execDir;
            }

            try {
                System.load(cxx.toAbsolutePath().toString());
                LOAD_STATUS.put("libc++_shared.so", "loaded -> " + cxx.toAbsolutePath());
            } catch (Throwable alreadyLoadedOrUnavailable) {
                LOGGER.debug("e4mc remapped: libc++ runtime was already loaded or will be loaded by the shim", alreadyLoadedOrUnavailable);
            }

            System.load(shim.toAbsolutePath().toString());
            LOAD_STATUS.put("libcxxpreload.so", "loaded -> " + shim.toAbsolutePath());
            boolean preloaded = false;
            try {
                preloaded = preloadCxx0(cxx.toAbsolutePath().toString());
            } catch (UnsatisfiedLinkError ule) {
                LOGGER.debug("e4mc remapped: preloadCxx0 link fallback: {}", ule.getMessage());
                try {
                    Class<?> bridge = Class.forName("link.e4all.AndroidNatives");
                    java.lang.reflect.Method m = bridge.getDeclaredMethod("preloadCxx0", String.class);
                    m.setAccessible(true);
                    preloaded = Boolean.TRUE.equals(m.invoke(null, cxx.toAbsolutePath().toString()));
                } catch (Throwable ignored) {
                    // libc++_shared.so đã được nạp qua System.load ở trên
                    preloaded = true;
                }
            }
            if (!preloaded) {
                LOGGER.warn("e4mc remapped: Android libc++ runtime preload returned false");
            }

            Path loadQuiche = quiche;
            if (execDir != null && !quiche.startsWith(execDir)) {
                try {
                    Path execQuiche = execDir.resolve("libnetty_quiche.so");
                    Files.copy(quiche, execQuiche, StandardCopyOption.REPLACE_EXISTING);
                    loadQuiche = execQuiche;
                } catch (Throwable ignored) {
                }
            }

            System.setProperty("link.e4mc.native_path", loadQuiche.toAbsolutePath().toString());
            quicheNativeAvailable = true;
            irohNativeAvailable = false;
            lastError = "none";
            LOAD_STATUS.put("libnetty_quiche.so", "ready -> " + loadQuiche.toAbsolutePath());
            LOGGER.info("e4mc remapped: verified Android QUIC native is ready; iroh P2P remains unavailable in launcher JVMs");
            return true;
        } catch (Throwable error) {
            lastError = error.toString();
            quicheNativeAvailable = false;
            irohNativeAvailable = false;
            LOGGER.warn("e4mc remapped: Android native library load failed", error);
            reportUnavailable("e4mc remapped: Android native library load failed: " + error.getMessage());
            return false;
        }
    }

    private static Path required(Map<String, Path> files, String name) {
        Path path = files.get(name);
        if (path != null) return path;
        String alt = name.contains("libc++") ? name.replace("libc++", "libcxx") : name.replace("libcxx", "libc++");
        path = files.get(alt);
        if (path != null) return path;
        for (Map.Entry<String, Path> entry : files.entrySet()) {
            String key = entry.getKey();
            if (key.endsWith(name) || key.endsWith(alt)) {
                return entry.getValue();
            }
        }
        if (name.contains("quiche")) {
            for (Map.Entry<String, Path> entry : files.entrySet()) {
                String key = entry.getKey();
                if (key.contains("quiche")) {
                    return entry.getValue();
                }
            }
            for (Map.Entry<String, Path> entry : files.entrySet()) {
                String key = entry.getKey();
                if (!key.contains("libc") && !key.contains("iroh") && !key.contains("preload")) {
                    return entry.getValue();
                }
            }
        }
        throw new IllegalStateException("Android manifest did not provide " + name + " (available: " + files.keySet() + ")");
    }

    private static native boolean preloadCxx0(String path);

    private static Path stageQuicheForLoad(Path quiche) throws java.io.IOException {
        if (quiche.getFileName().toString().contains("netty_quiche")) {
            return quiche.toAbsolutePath();
        }
        Path target = quiche.resolveSibling("libnetty_quiche.so");
        long expectedSize = Files.size(quiche);
        if (!Files.isRegularFile(target) || Files.size(target) != expectedSize) {
            Files.copy(quiche, target, StandardCopyOption.REPLACE_EXISTING);
        }
        return target.toAbsolutePath();
    }

    public static Path pickExecDirectory() {
        List<String> rawCandidates = new ArrayList<>();
        addIfNonEmpty(rawCandidates, System.getProperty("java.io.tmpdir"));
        addIfNonEmpty(rawCandidates, System.getenv("TMPDIR"));
        addIfNonEmpty(rawCandidates, System.getenv("MOD_ANDROID_RUNTIME"));
        addIfNonEmpty(rawCandidates, System.getenv("POJAV_NATIVEDIR"));

        String javaHome = System.getProperty("java.home");
        if (javaHome != null && !javaHome.trim().isEmpty()) {
            try {
                Path p = Paths.get(javaHome.trim());
                while (p != null) {
                    if (AndroidDetector.isAccessibleExecutableDir(p)) {
                        rawCandidates.add(p.resolve("cache").toString());
                        rawCandidates.add(p.resolve("files").toString());
                    }
                    p = p.getParent();
                }
            } catch (Throwable ignored) {}
        }

        addWithParent(rawCandidates, System.getProperty("jna.tmpdir"));
        addWithParent(rawCandidates, System.getProperty("io.netty.native.workdir"));
        addWithParent(rawCandidates, System.getProperty("org.lwjgl.system.SharedLibraryExtractPath"));

        String ldPath = System.getenv("LD_LIBRARY_PATH");
        if (ldPath != null && !ldPath.trim().isEmpty()) {
            for (String entry : ldPath.split(File.pathSeparator)) {
                if (entry != null && !entry.trim().isEmpty()) {
                    try {
                        Path p = Paths.get(entry.trim()).getParent();
                        if (p != null) rawCandidates.add(p.toString());
                    } catch (Throwable ignored) {}
                    rawCandidates.add(entry.trim());
                }
            }
        }
        for (String raw : rawCandidates) {
            try {
                Path candidate = Paths.get(raw);
                if (!AndroidDetector.isAccessibleExecutableDir(candidate)) continue;
                Files.createDirectories(candidate);
                if (!Files.isWritable(candidate)) continue;
                Path testDir = candidate.resolve("e4mc").resolve("native").resolve("1");
                Files.createDirectories(testDir);
                if (Files.isWritable(testDir)) {
                    System.setProperty("io.netty.native.workdir", testDir.toAbsolutePath().toString());
                    activeLoadDir = testDir;
                    return testDir;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static void addIfNonEmpty(List<String> list, String value) {
        if (value != null && !value.trim().isEmpty() && !list.contains(value.trim())) {
            list.add(value.trim());
        }
    }

    private static void addWithParent(List<String> list, String value) {
        if (value != null && !value.trim().isEmpty()) {
            String trimmed = value.trim();
            try {
                Path p = Paths.get(trimmed).getParent();
                if (p != null && !list.contains(p.toString())) list.add(p.toString());
            } catch (Throwable ignored) {}
            if (!list.contains(trimmed)) list.add(trimmed);
        }
    }

    public static Path loadBundledLibraries() {
        String[][] androidLibMappings = {
                {"libc++_shared.so", "e4all-native-1-android-arm64-v8a-libcxx_shared.so", "libc++_shared.so"},
                {"libcxxpreload.so", "e4all-native-1-android-arm64-v8a-libcxxpreload.so", "libcxxpreload.so"},
                {"libnetty_quiche.so", "e4all-native-1-android-arm64-v8a.so", "libnetty_quiche.so"},
                {"libiroh_java.so", "e4all-native-1-android-arm64-v8a-libiroh_java.so", "libiroh_java.so"}
        };
        Path targetDir = pickExecDirectory();
        activeLoadDir = targetDir;
        Path primary = null;
        boolean anyLoaded = false;
        for (String[] mapping : androidLibMappings) {
            String finalLibName = mapping[0];
            Path extracted = null;
            if (targetDir != null) {
                Path cached = targetDir.resolve(finalLibName);
                for (int i = 1; i < mapping.length; i++) {
                    String candidate = mapping[i];
                    String[] searchPaths = {
                            "/assets/natives/android/" + candidate,
                            "/assets/natives/android/android-arm64-v8a/" + candidate,
                            "/assets/natives/android-arm64-v8a/" + candidate,
                            "/assets/natives/" + candidate,
                            "/natives/" + candidate,
                            "/" + candidate
                    };
                    for (String p : searchPaths) {
                        try (InputStream in = AndroidNatives.class.getResourceAsStream(p)) {
                            if (in != null) {
                                Files.copy(in, cached, StandardCopyOption.REPLACE_EXISTING);
                                try {
                                    Files.setPosixFilePermissions(cached, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
                                } catch (Throwable ignored) {
                                }
                                extracted = cached;
                                if (finalLibName.contains("quiche")) {
                                    Path quicheNettyName = targetDir.resolve("libnetty_quiche_linux_aarch_64.so");
                                    Files.copy(cached, quicheNettyName, StandardCopyOption.REPLACE_EXISTING);
                                    try { Files.setPosixFilePermissions(quicheNettyName, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x")); } catch (Throwable ignored) {}
                                }
                                break;
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                    if (extracted != null) break;
                }
            }
            if (extracted != null) {
                try {
                    System.load(extracted.toAbsolutePath().toString());
                    LOAD_STATUS.put(finalLibName, "loaded from " + extracted.toAbsolutePath());
                    anyLoaded = true;
                    LOGGER.info("e4mc remapped: [Android Doctor] loaded native {} -> {}", finalLibName, extracted);
                    if (finalLibName.contains("quiche")) {
                        quicheNativeAvailable = true;
                        System.setProperty("link.e4mc.native_path", extracted.toAbsolutePath().toString());
                    }
                    if (finalLibName.contains("iroh")) {
                        primary = extracted;
                        irohNativeAvailable = true;
                        System.setProperty("link.e4mc.dialtone.native_path", extracted.toAbsolutePath().toString());
                    }
                } catch (Throwable t) {
                    lastError = t.toString();
                    LOAD_STATUS.put(finalLibName, "failed: " + t.getMessage());
                    LOGGER.warn("e4mc remapped: [Android Doctor] failed loading native {}", finalLibName, t);
                }
            } else {
                LOAD_STATUS.put(finalLibName, "missing in jar");
                LOGGER.warn("e4mc remapped: [Android Doctor] native library {} not found in jar", finalLibName);
            }
        }
        return primary != null ? primary : (anyLoaded && targetDir != null ? targetDir : null);
    }

    public static boolean hasQuicheNative() {
        return quicheNativeAvailable || System.getProperty("link.e4mc.native_path") != null;
    }

    public static boolean hasIrohNative() {
        return irohNativeAvailable;
    }

    public static CompletableFuture<Boolean> preparation() {
        return preparation;
    }

    public static String lastError() {
        return lastError;
    }

    public static String abi() {
        String arch = System.getProperty("os.arch", "aarch64").toLowerCase();
        if (arch.contains("aarch64") || arch.contains("arm64") || arch.contains("armv8")) {
            return "arm64-v8a";
        }
        return arch;
    }

    public static boolean isSupportedAbi(String abi) {
        return "arm64-v8a".equalsIgnoreCase(abi);
    }

    public static NativePlatform platform() {
        String abi = abi();
        return NativePlatform.registered("android", abi, "android-" + abi, "so");
    }

    public static Path cachePath() {
        return NativeDownloader.cacheDir(AndroidNativeFamily.INSTANCE, platform());
    }

    public static Path loadPath() {
        return NativeDownloader.loadDir(AndroidNativeFamily.INSTANCE, platform());
    }

    public static String hashStatus() {
        return NativeDownloader.cacheHashStatus(AndroidNativeFamily.INSTANCE, platform());
    }

    public static String hostStatus() {
        return NativeDownloader.probeHosts(AndroidNativeFamily.INSTANCE, platform());
    }

    public static void reportUnavailable() {
        reportUnavailable("e4mc remapped: Android native setup is still downloading or unavailable. Wait for it to finish, then retry Open to LAN; run /lan4i doctor for details.");
    }

    public static void reportUnavailable(String message) {
        if (USER_NOTIFIED.compareAndSet(false, true)) {
            DesktopNatives.notifyUser(message);
        }
    }
}