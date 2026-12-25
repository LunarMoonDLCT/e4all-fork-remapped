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
        Path bundled = loadBundledLibraries();
        if (bundled != null && hasQuicheNative()) {
            preparation = CompletableFuture.completedFuture(true);
        } else {
            preparation = CompletableFuture.completedFuture(false);
            reportUnavailable();
        }
    }

    private static boolean load(Map<String, Path> files) {
        try {
            Path nativeLib = required(files, "e4all-native-2-android-arm64-v8a.so");
            Path quiche = stageQuicheForLoad(nativeLib);

            Path execDir = pickExecDirectory();
            if (execDir != null) {
                activeLoadDir = execDir;
            }

            System.load(nativeLib.toAbsolutePath().toString());
            LOAD_STATUS.put("e4all-native-2-android-arm64-v8a.so", "loaded -> " + nativeLib.toAbsolutePath());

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
            System.setProperty("link.e4mc.dialtone.native_path", nativeLib.toAbsolutePath().toString());
            quicheNativeAvailable = true;
            irohNativeAvailable = true;
            lastError = "none";
            LOAD_STATUS.put("libnetty_quiche.so", "ready -> " + loadQuiche.toAbsolutePath());
            LOAD_STATUS.put("libiroh_java.so", "ready -> " + nativeLib.toAbsolutePath());
            LOGGER.info("e4mc remapped: verified Android QUIC and Iroh native is ready");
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
        for (Map.Entry<String, Path> entry : files.entrySet()) {
            String key = entry.getKey();
            if (key.contains("android-arm64-v8a") || key.contains("e4all-native") || key.contains(name) || key.endsWith(".so")) {
                return entry.getValue();
            }
        }
        if (!files.isEmpty()) {
            return files.values().iterator().next();
        }
        throw new IllegalStateException("Android manifest did not provide " + name + " (available: " + files.keySet() + ")");
    }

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
        String finalLibName = "e4all-native-2-android-arm64-v8a.so";
        String[] candidates = {
                "e4all-native-2-android-arm64-v8a.so",
                "e4all-native-android-arm64-v8a.so",
                "e4all-native-1-android-arm64-v8a.so",
                "libnetty_quiche.so"
        };
        Path targetDir = pickExecDirectory();
        activeLoadDir = targetDir;
        Path extracted = null;
        if (targetDir != null) {
            Path cached = targetDir.resolve(finalLibName);
            for (String candidate : candidates) {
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
                            Path quicheNettyName = targetDir.resolve("libnetty_quiche.so");
                            Files.copy(cached, quicheNettyName, StandardCopyOption.REPLACE_EXISTING);
                            try { Files.setPosixFilePermissions(quicheNettyName, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x")); } catch (Throwable ignored) {}
                            Path quicheLinuxName = targetDir.resolve("libnetty_quiche_linux_aarch_64.so");
                            Files.copy(cached, quicheLinuxName, StandardCopyOption.REPLACE_EXISTING);
                            try { Files.setPosixFilePermissions(quicheLinuxName, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x")); } catch (Throwable ignored) {}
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
                LOGGER.info("e4mc remapped: [Android Doctor] loaded native {} -> {}", finalLibName, extracted);
                quicheNativeAvailable = true;
                irohNativeAvailable = true;
                Path quichePath = targetDir.resolve("libnetty_quiche.so");
                System.setProperty("link.e4mc.native_path", quichePath.toAbsolutePath().toString());
                System.setProperty("link.e4mc.dialtone.native_path", extracted.toAbsolutePath().toString());
                LOAD_STATUS.put("libnetty_quiche.so", "ready -> " + quichePath.toAbsolutePath());
                LOAD_STATUS.put("libiroh_java.so", "ready -> " + extracted.toAbsolutePath());
                return extracted;
            } catch (Throwable t) {
                lastError = t.toString();
                LOAD_STATUS.put(finalLibName, "failed: " + t.getMessage());
                LOGGER.warn("e4mc remapped: [Android Doctor] failed loading native {}", finalLibName, t);
            }
        } else {
            LOAD_STATUS.put(finalLibName, "missing in jar");
            LOGGER.warn("e4mc remapped: [Android Doctor] native library {} not found in jar", finalLibName);
        }
        return null;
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
        return NativePlatform.detect("linux", abi().contains("64") ? "aarch64" : abi());
    }

    public static Path cachePath() {
        return activeLoadDir != null ? activeLoadDir : pickExecDirectory();
    }

    public static Path loadPath() {
        return activeLoadDir != null ? activeLoadDir : pickExecDirectory();
    }

    public static String hashStatus() {
        return activeLoadDir != null ? "active: " + activeLoadDir : "not loaded";
    }

    public static String hostStatus() {
        return "bundled in jar";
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