package link.e4all.natives;

import dev.dirs.ProjectDirectories;
import link.e4mc.iroh.Native;
import org.tinylog.Logger;
import org.tinylog.TaggedLogger;

import java.io.File;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public final class DesktopNatives {
    private static final TaggedLogger LOGGER = Logger.tag("e4mc_remapped");

    private static volatile boolean loaded;
    private static volatile boolean quicheLoaded;
    private static volatile CompletableFuture<Path> preparation;
    private static volatile Consumer<String> userNotifier;
    private static final Map<String, String> NATIVE_STATUS = new LinkedHashMap<>();

    private DesktopNatives() {
    }

    public static synchronized void prepare() {
        prepare(null, null);
    }

    public static synchronized void prepare(final Path configDir, final Consumer<String> notifier) {
        if (notifier != null) {
            userNotifier = notifier;
        }
        if (preparation != null) {
            return;
        }
        if (AndroidDetector.isAndroid()) {
            Path androidNative = AndroidNatives.loadBundledLibraries();
            if (androidNative != null && AndroidNatives.hasQuicheNative()) {
                loaded = AndroidNatives.hasIrohNative();
                quicheLoaded = true;
                preparation = CompletableFuture.completedFuture(androidNative);
                return;
            }
            AndroidNatives.prepare();
            CompletableFuture<Boolean> androidPrep = AndroidNatives.preparation();
            preparation = androidPrep != null
                    ? androidPrep.thenApply(ok -> Boolean.TRUE.equals(ok) ? AndroidNatives.activeLoadDir : null)
                    : CompletableFuture.completedFuture(null);
            return;
        }

        final NativePlatform platform = platform();
        if (!platform.isSupported() && !AndroidDetector.isAndroid()) {
            LOGGER.warn("e4all: unsupported desktop platform for iroh natives: {}", platform);
            preparation = CompletableFuture.completedFuture(null);
            return;
        }

        Path bundledIroh = extractAndLoadBundledNatives(configDir, platform);
        if (bundledIroh != null) {
            try {
                Native.ensureLoadedOrThrow();
                loaded = true;
                NATIVE_STATUS.put("iroh_native_loaded", "true");
                LOGGER.info("e4mc remapped: [Doctor] loaded bundled native from JAR for {}", platform);
                preparation = CompletableFuture.completedFuture(bundledIroh);
                return;
            } catch (Throwable t) {
                NATIVE_STATUS.put("iroh_native_loaded", "failed: " + t.getMessage());
                LOGGER.warn("e4mc remapped: bundled native in JAR failed to load, falling back", t);
            }
        }
        preparation = NativeDownloader.prepareFiles(DesktopNativeFamily.INSTANCE, platform).thenApply(files -> {
            try {
                String quicheName = DesktopNativeFamily.INSTANCE.quicheFilename(platform.key());
                if (quicheName != null) {
                    Path quiche = findFile(files, quicheName);
                    if (quiche == null) throw new IllegalStateException("Desktop manifest did not provide " + quicheName);
                    Path loadPath = stageQuicheForLoad(quiche);
                    System.setProperty("link.e4mc.native_path", loadPath.toAbsolutePath().toString());
                    quicheLoaded = true;
                    NATIVE_STATUS.put("quiche_desktop", "downloaded verified -> " + loadPath.toAbsolutePath());
                    LOGGER.info("e4mc remapped: verified QUIC native for {} at {}", platform, loadPath);
                }
                String irohName = DesktopNativeFamily.INSTANCE.artifactFilename(platform.key());
                Path path = findFile(files, irohName);
                if (path == null) throw new IllegalStateException("Desktop manifest did not provide " + irohName);
                System.setProperty("link.e4mc.dialtone.native_path", path.toAbsolutePath().toString());
                System.load(path.toAbsolutePath().toString());
                Native.ensureLoadedOrThrow();
                loaded = true;
                NATIVE_STATUS.put("iroh_native_loaded", "true");
                NATIVE_STATUS.put("iroh_desktop", "downloaded verified -> " + path.toAbsolutePath());
                LOGGER.info("e4mc remapped: loaded verified iroh native for {}", platform);
                return path;
            } catch (Throwable error) {
                NativeDownloader.recordLoadError(error);
                NATIVE_STATUS.put("iroh_native_loaded", "failed: " + error.getMessage());
                throw new CompletionException(error);
            }
        }).whenComplete((path, failure) -> {
            if (failure != null) {
                notifyUser("e4mc remapped: native desktop libraries could not be verified or loaded. Run /lan4i doctor for details.");
            }
        });
    }

    public static boolean ensureIrohLoaded() {
        if (loaded || Native.isLoaded()) {
            loaded = true;
            return true;
        }
        if (AndroidDetector.isAndroid()) {
            if (AndroidNatives.hasIrohNative()) {
                loaded = true;
                return true;
            }
            CompletableFuture<Boolean> prep = AndroidNatives.preparation();
            if (prep != null && !prep.isDone()) {
                try {
                    prep.get(20, TimeUnit.SECONDS);
                } catch (Throwable ignored) {
                }
            }
            if (AndroidNatives.hasIrohNative()) {
                loaded = true;
                return true;
            }
            return false;
        }

        NativePlatform platform = platform();
        if (!platform.isSupported()) {
            NativeDownloader.recordLoadError(new UnsupportedOperationException("Unsupported platform: " + platform));
            return false;
        }
        Path bundled = extractAndLoadBundledNatives(null, platform);
        if (bundled != null) {
            try {
                Native.ensureLoadedOrThrow();
                loaded = true;
                NATIVE_STATUS.put("iroh_native_loaded", "true");
                return true;
            } catch (Throwable t) {
                NATIVE_STATUS.put("iroh_native_loaded", "failed: " + t.getMessage());
                LOGGER.warn("e4mc remapped: failed loading extracted bundled native", t);
            }
        }
        CompletableFuture<Path> prep = preparation;
        if (prep != null && !prep.isDone()) {
            try {
                prep.get(20, TimeUnit.SECONDS);
            } catch (Throwable t) {
                NativeDownloader.recordLoadError(t);
            }
        }
        return loaded && Native.isLoaded();
    }

    public static boolean isLoaded() {
        if (loaded || Native.isLoaded()) {
            loaded = true;
            return true;
        }
        if (AndroidDetector.isAndroid()) {
            if (AndroidNatives.hasIrohNative()) {
                return true;
            }
            CompletableFuture<Boolean> prep = AndroidNatives.preparation();
            if (prep != null && !prep.isDone()) {
                try {
                    prep.get(20, TimeUnit.SECONDS);
                } catch (Throwable ignored) {
                }
            }
            return AndroidNatives.hasIrohNative();
        }
        CompletableFuture<Path> prep = preparation;
        if (prep != null && !prep.isDone()) {
            try {
                prep.get(20, TimeUnit.SECONDS);
            } catch (Throwable ignored) {
            }
        }
        if (loaded || Native.isLoaded()) {
            loaded = true;
            return true;
        }
        return ensureIrohLoaded();
    }

    public static boolean requiresQuicheNative() {
        if (AndroidDetector.isAndroid()) return true;
        NativePlatform platform = platform();
        return platform.isSupported() && DesktopNativeFamily.INSTANCE.quicheFilename(platform.key()) != null;
    }

    public static boolean hasQuicheNative() {
        if (AndroidDetector.isAndroid()) {
            if (AndroidNatives.hasQuicheNative()) {
                return true;
            }
            CompletableFuture<Boolean> prep = AndroidNatives.preparation();
            if (prep != null && !prep.isDone()) {
                try {
                    prep.get(20, TimeUnit.SECONDS);
                } catch (Throwable ignored) {
                }
            }
            return AndroidNatives.hasQuicheNative();
        }
        if (!requiresQuicheNative()) {
            return true;
        }
        if (quicheLoaded || System.getProperty("link.e4mc.native_path") != null) {
            return true;
        }
        CompletableFuture<Path> prep = preparation;
        if (prep != null && !prep.isDone()) {
            try {
                prep.get(20, TimeUnit.SECONDS);
            } catch (Throwable ignored) {
            }
        }
        return quicheLoaded || System.getProperty("link.e4mc.native_path") != null;
    }

    public static boolean usesUpstreamLoader() {
        return false;
    }

    public static boolean usesGithubLoader() {
        if (AndroidDetector.isAndroid()) return false;
        NativePlatform platform = platform();
        return platform.isSupported() && "aarch64".equals(platform.arch());
    }

    public static NativePlatform platform() {
        return NativePlatform.detect(
                System.getProperty("os.name", ""),
                System.getProperty("os.arch", "")
        );
    }

    public static String getDoctorReport() {
        StringBuilder sb = new StringBuilder("=== e4mc-remapped Doctor Report ===\n\n");
        sb.append("[Platform]\n");
        sb.append("  os: ").append(System.getProperty("os.name", "unknown"))
          .append(" (").append(System.getProperty("os.arch", "unknown")).append(")\n");
        sb.append("  vm: ").append(System.getProperty("java.vm.name", "unknown")).append("\n");
        AndroidDetector.DetectionResult androidResult = AndroidDetector.detect();
        boolean isAndroid = androidResult.isAndroid();
        sb.append("  android: ").append(isAndroid)
          .append(isAndroid ? " (" + androidResult.reason() + ")" : "").append("\n\n");

        sb.append("[Native Libraries]\n");
        if (isAndroid) {
            NativePlatform ap = AndroidNatives.platform();
            sb.append("  android abi:    ").append(AndroidNatives.abi()).append(" (").append(ap.key()).append(")\n");
            sb.append("  bundled in jar: ").append(NativeDownloader.bundledStatus(AndroidNativeFamily.INSTANCE, ap)).append("\n");
            sb.append("  extracted dir:  ").append(AndroidNatives.cachePath()).append("\n");
            sb.append("  load dir:       ").append(AndroidNatives.loadPath()).append("\n");
            sb.append("  disk cache:     ").append(AndroidNatives.hashStatus()).append("\n");
            sb.append("  quiche native:  ").append(AndroidNatives.hasQuicheNative() ? "READY" : "UNAVAILABLE").append("\n");
            sb.append("  iroh native:    ").append(AndroidNatives.hasIrohNative() ? "READY" : "UNAVAILABLE").append("\n");
            sb.append("  last error:     ").append(AndroidNatives.lastError()).append("; ").append(NativeDownloader.lastError()).append("\n");
            sb.append("  load status details:\n");
            for (Map.Entry<String, String> entry : AndroidNatives.LOAD_STATUS.entrySet()) {
                sb.append("    ").append(entry.getKey()).append(": ").append(entry.getValue()).append("\n");
            }
        } else {
            NativePlatform p = platform();
            sb.append("  platform key:   ").append(p).append("\n");
            sb.append("  bundled in jar: ").append(NativeDownloader.bundledStatus(DesktopNativeFamily.INSTANCE, p)).append("\n");
            sb.append("  extracted dir:  ").append(cachePath()).append("\n");
            sb.append("  load dir:       ").append(NativeDownloader.loadDir(DesktopNativeFamily.INSTANCE, p)).append("\n");
            sb.append("  disk cache:     ").append(NativeDownloader.cacheHashStatus(DesktopNativeFamily.INSTANCE, p)).append("\n");
            sb.append("  dialtone (p2p): ").append(isLoaded() ? "LOADED" : "UNAVAILABLE").append("\n");
            if (requiresQuicheNative()) {
                sb.append("  quiche (win-arm64): ").append(hasQuicheNative() ? "READY" : "MISSING").append("\n");
            }
            try {
                boolean quicOk = io.netty.incubator.codec.quic.Quic.isAvailable();
                sb.append("  netty quic:     ").append(quicOk ? "AVAILABLE" : "UNAVAILABLE");
                if (!quicOk && io.netty.incubator.codec.quic.Quic.unavailabilityCause() != null) {
                    sb.append(" (").append(io.netty.incubator.codec.quic.Quic.unavailabilityCause().getMessage()).append(")");
                }
                sb.append("\n");
            } catch (Throwable t) {
                sb.append("  netty quic:     error (").append(t.getMessage()).append(")\n");
            }
            sb.append("  last error:     ").append(lastError()).append("\n");
            sb.append("  files status:\n");
            for (Map.Entry<String, String> entry : NATIVE_STATUS.entrySet()) {
                sb.append("    ").append(entry.getKey()).append(": ").append(entry.getValue()).append("\n");
            }
        }

        String nativePath = System.getProperty("link.e4mc.native_path");
        String dialtoneNativePath = System.getProperty("link.e4mc.dialtone.native_path");
        String nettyWorkdir = System.getProperty("io.netty.native.workdir");
        if (nativePath != null || dialtoneNativePath != null || nettyWorkdir != null) {
            sb.append("  active system properties:\n");
            if (nativePath != null) sb.append("    link.e4mc.native_path: ").append(nativePath).append("\n");
            if (dialtoneNativePath != null) sb.append("    link.e4mc.dialtone.native_path: ").append(dialtoneNativePath).append("\n");
            if (nettyWorkdir != null) sb.append("    io.netty.native.workdir: ").append(nettyWorkdir).append("\n");
        }
        return sb.toString().trim();
    }

    public static Path cachePath(Path configDir) {
        return NativeDownloader.cacheDir(configDir, DesktopNativeFamily.INSTANCE, platform());
    }

    public static Path cachePath() {
        return cachePath(null);
    }

    public static String lastError() {
        Throwable nativeErr = Native.getLoadError();
        if (nativeErr != null) {
            return summarizeError(nativeErr);
        }
        return NativeDownloader.lastError();
    }

    public static void notifyUser(String message) {
        Consumer<String> notifier = userNotifier;
        if (notifier != null && message != null) {
            try {
                notifier.accept(message);
            } catch (Throwable ignored) {
            }
        }
    }

    private static String summarizeError(Throwable t) {
        Throwable curr = t;
        while (curr.getCause() != null && (curr instanceof CompletionException || curr.getMessage() == null)) {
            curr = curr.getCause();
        }
        String msg = curr.getMessage();
        return msg == null || msg.trim().isEmpty() ? curr.getClass().getSimpleName() : curr.getClass().getSimpleName() + ": " + msg;
    }

    private static Path extractAndLoadBundledNatives(Path configDir, NativePlatform platform) {
        Path baseConfig = configDir != null ? configDir : Paths.get("config");
        Path configNatives = baseConfig.resolve("natives").resolve("2").resolve(platform.key());
        Path cacheDir = Paths.get("cache", "e4mc", "natives", platform.key(), "natives");

        // 1. Iroh Native (và All-in-one native dll)
        String irohTargetName;
        if ("windows".equals(platform.os())) {
            irohTargetName = "aarch64".equalsIgnoreCase(platform.arch())
                    ? "e4all-native-2-windows-aarch64.dll"
                    : "e4all-native-2-windows-x64.dll";
        } else if ("macos".equals(platform.os())) {
            irohTargetName = "aarch64".equalsIgnoreCase(platform.arch())
                    ? "e4all-native-2-macos-aarch64.dylib"
                    : "libiroh_java_osx_x86_64_b296210.dylib";
        } else {
            irohTargetName = "aarch64".equalsIgnoreCase(platform.arch())
                    ? "e4all-native-2-linux-aarch64.so"
                    : "libiroh_java_linux_x86_64_b296210.so";
        }

        String familyIroh = DesktopNativeFamily.INSTANCE.artifactFilename(platform.key());
        String[] irohCandidates = {
                "e4all-native-2-windows-x64.dll",
                "e4all-native-2-windows-x86_64.dll",
                irohTargetName,
                familyIroh,
                "e4all-native-2-" + platform.key() + ("windows".equals(platform.os()) ? ".dll" : "macos".equals(platform.os()) ? ".dylib" : ".so"),
                "iroh_java_windows_x86_64_b296210.dll",
                "e4all-native-2-windows-aarch64.dll",
                "iroh_java_windows_aarch_64_b296210.dll",
                "libiroh_java_linux_x86_64_b296210.so",
                "libiroh_java_linux_aarch_64_b296210.so",
                "libiroh_java_darwin_x86_64_b296210.dylib",
                "libiroh_java_darwin_aarch_64_b296210.dylib"
        };

        Path extractedIroh = extractFile(irohCandidates, platform.key(), configNatives, cacheDir, irohTargetName);
        if (extractedIroh != null) {
            NATIVE_STATUS.put("iroh_desktop", "bundled extracted -> " + extractedIroh.toAbsolutePath());
            System.setProperty("link.e4mc.dialtone.native_path", extractedIroh.toAbsolutePath().toString());
            try {
                System.load(extractedIroh.toAbsolutePath().toString());
            } catch (Throwable ignored) {}
        }

        // 2. Quiche Native (Hỗ trợ cả DLL riêng biệt và all-in-one DLL)
        String quicheTargetName;
        if ("windows".equals(platform.os())) {
            quicheTargetName = "aarch64".equalsIgnoreCase(platform.arch())
                    ? "e4all-quiche-2-windows-aarch64.dll"
                    : "netty_quiche_windows_x86_64.dll";
        } else if ("macos".equals(platform.os())) {
            quicheTargetName = "aarch64".equalsIgnoreCase(platform.arch())
                    ? "libnetty_quiche_osx_aarch_64.dylib"
                    : "libnetty_quiche_osx_x86_64.dylib";
        } else {
            quicheTargetName = "aarch64".equalsIgnoreCase(platform.arch())
                    ? "libnetty_quiche_linux_aarch_64.so"
                    : "libnetty_quiche_linux_x86_64.so";
        }

        String familyQuiche = DesktopNativeFamily.INSTANCE.quicheFilename(platform.key());
        String[] quicheCandidates = {
                "e4all-quiche-2-" + platform.key() + ("windows".equals(platform.os()) ? ".dll" : "macos".equals(platform.os()) ? ".dylib" : ".so"),
                "e4all-quiche-2-windows-aarch64.dll",
                "e4all-quiche-2-windows-x86_64.dll",
                "e4all-quiche-2-windows-x64.dll",
                quicheTargetName,
                familyQuiche,
                "e4all-native-2-windows-x64.dll",
                "e4all-native-2-windows-x86_64.dll",
                "libnetty_quiche.so"
        };

        Path extractedQuiche = extractFile(quicheCandidates, platform.key(), configNatives, cacheDir, quicheTargetName);
        if (extractedQuiche == null && extractedIroh != null) {
            try {
                Path staged = cacheDir.resolve(quicheTargetName);
                Files.copy(extractedIroh, staged, StandardCopyOption.REPLACE_EXISTING);
                extractedQuiche = staged;
            } catch (Throwable ignored) {
                extractedQuiche = extractedIroh;
            }
        }

        if (extractedQuiche != null) {
            NATIVE_STATUS.put("quiche_desktop", "bundled extracted -> " + extractedQuiche.toAbsolutePath());
            System.setProperty("link.e4mc.native_path", extractedQuiche.toAbsolutePath().toString());
            System.setProperty("io.netty.native.workdir", cacheDir.toAbsolutePath().toString());
            System.setProperty("dev.xhyrom.e4mc.shadow.io.netty.native.workdir", cacheDir.toAbsolutePath().toString());
            addLibraryDir(cacheDir);
            if ("windows".equals(platform.os()) && !"aarch64".equalsIgnoreCase(platform.arch())) {
                try {
                    Path shadowAlias = cacheDir.resolve("dev_xhyrom_e4mc_shadow_netty_quiche_windows_x86_64.dll");
                    Files.copy(extractedQuiche, shadowAlias, StandardCopyOption.REPLACE_EXISTING);
                } catch (Throwable ignored) {}
            } else if ("windows".equals(platform.os()) && "aarch64".equalsIgnoreCase(platform.arch())) {
                try {
                    Path nettyArmAlias = cacheDir.resolve("netty_quiche_windows_aarch_64_74.dll");
                    Files.copy(extractedQuiche, nettyArmAlias, StandardCopyOption.REPLACE_EXISTING);
                } catch (Throwable ignored) {}
            }
            try {
                System.load(extractedQuiche.toAbsolutePath().toString());
            } catch (Throwable ignored) {}
            quicheLoaded = true;
        }

        return extractedIroh != null ? extractedIroh : extractedQuiche;
    }

    private static Path extractFile(String[] candidateNames, String platformKey, Path configDir, Path cacheDir, String finalName) {
        for (String name : candidateNames) {
            if (name == null) continue;
            String[] searchPaths = {
                    "/assets/natives/desktop/" + name,
                    "/assets/natives/desktop/" + platformKey + "/" + name,
                    "/assets/natives/" + name,
                    "/META-INF/native/" + name,
                    "/natives/" + name,
                    "/natives/" + platformKey + "/" + name,
                    "/" + name
            };
            for (String res : searchPaths) {
                try (InputStream in = openStream(res)) {
                    if (in != null) {
                        Files.createDirectories(configDir);
                        Path configTarget = configDir.resolve(finalName);
                        try {
                            Files.copy(in, configTarget, StandardCopyOption.REPLACE_EXISTING);
                        } catch (Throwable ignored) {}

                        Files.createDirectories(cacheDir);
                        Path loadTarget = cacheDir.resolve(finalName);
                        try {
                            Files.copy(configTarget, loadTarget, StandardCopyOption.REPLACE_EXISTING);
                        } catch (Throwable ignored) {}
                        return loadTarget.toAbsolutePath();
                    }
                } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    static Path stageQuicheForLoad(Path verifiedQuiche) throws java.io.IOException {
        String fileName = verifiedQuiche.getFileName().toString();
        if (fileName.contains("netty_quiche")) {
            return verifiedQuiche.toAbsolutePath();
        }
        Path target = verifiedQuiche.resolveSibling("netty_quiche_windows_aarch_64_74.dll");
        long expectedSize = Files.size(verifiedQuiche);
        if (!Files.isRegularFile(target) || Files.size(target) != expectedSize) {
            Files.copy(verifiedQuiche, target, StandardCopyOption.REPLACE_EXISTING);
        }
        return target.toAbsolutePath();
    }

    private static Path findFile(Map<String, Path> files, String name) {
        if (files == null || name == null) return null;
        Path p = files.get(name);
        if (p != null) return p;
        for (Map.Entry<String, Path> e : files.entrySet()) {
            if (e.getKey().endsWith(name) || name.endsWith(e.getKey())) {
                return e.getValue();
            }
        }
        return null;
    }

    public static CompletableFuture<Path> preparation() {
        return preparation;
    }

    private static InputStream openStream(String path) {
        String clean = path.startsWith("/") ? path.substring(1) : path;
        String withSlash = "/" + clean;
        InputStream in = DesktopNatives.class.getResourceAsStream(withSlash);
        if (in != null) return in;
        ClassLoader cl = DesktopNatives.class.getClassLoader();
        if (cl != null) {
            in = cl.getResourceAsStream(clean);
            if (in != null) return in;
        }
        ClassLoader ccl = Thread.currentThread().getContextClassLoader();
        if (ccl != null) {
            in = ccl.getResourceAsStream(clean);
            if (in != null) return in;
        }
        return ClassLoader.getSystemResourceAsStream(clean);
    }

    private static void addLibraryDir(Path dir) {
        try {
            String path = dir.toAbsolutePath().toString();
            String current = System.getProperty("java.library.path");
            if (current == null || current.isEmpty()) {
                System.setProperty("java.library.path", path);
            } else if (!current.contains(path)) {
                System.setProperty("java.library.path", path + File.pathSeparator + current);
            }
            try {
                java.lang.reflect.Field field = ClassLoader.class.getDeclaredField("usr_paths");
                field.setAccessible(true);
                String[] paths = (String[]) field.get(null);
                if (paths != null) {
                    for (String p : paths) {
                        if (path.equals(p)) return;
                    }
                    String[] newPaths = new String[paths.length + 1];
                    System.arraycopy(paths, 0, newPaths, 0, paths.length);
                    newPaths[paths.length] = path;
                    field.set(null, newPaths);
                }
            } catch (Throwable ignored) {}
            try {
                java.lang.reflect.Field field = ClassLoader.class.getDeclaredField("sys_paths");
                field.setAccessible(true);
                field.set(null, null);
            } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
    }
}
