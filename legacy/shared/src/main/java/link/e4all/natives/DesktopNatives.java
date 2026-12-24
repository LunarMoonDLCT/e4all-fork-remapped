package link.e4all.natives;

import dev.dirs.ProjectDirectories;
import link.e4mc.iroh.Native;
import org.tinylog.Logger;
import org.tinylog.TaggedLogger;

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

    public static synchronized void prepare(final Path configDir, final Consumer<String> notifier) {
        if (notifier != null) {
            userNotifier = notifier;
        }
        if (preparation != null) {
            return;
        }
        if (AndroidDetector.isAndroid()) {
            Path androidNative = AndroidNatives.loadBundledLibraries();
            if (androidNative != null || System.getProperty("link.e4mc.native_path") != null) {
                loaded = true;
                quicheLoaded = System.getProperty("link.e4mc.native_path") != null;
                preparation = CompletableFuture.completedFuture(androidNative);
                return;
            }
        }

        final NativePlatform platform = platform();
        if (!platform.isSupported() && !AndroidDetector.isAndroid()) {
            LOGGER.warn("e4all: unsupported desktop platform for iroh natives: {}", platform);
            preparation = CompletableFuture.completedFuture(null);
            return;
        }

        Path bundledIroh = extractBundledIroh(platform);
        if (bundledIroh != null) {
            NATIVE_STATUS.put("iroh_desktop", "bundled extracted -> " + bundledIroh.toAbsolutePath());
            System.setProperty("link.e4mc.dialtone.native_path", bundledIroh.toAbsolutePath().toString());
            String quicheName = DesktopNativeFamily.INSTANCE.quicheFilename(platform.key());
            if (quicheName != null) {
                Path bundledQuiche = extractResourceFile(quicheName, platform.key());
                if (bundledQuiche != null) {
                    NATIVE_STATUS.put("quiche_desktop", "bundled extracted -> " + bundledQuiche.toAbsolutePath());
                    System.setProperty("link.e4mc.native_path", bundledQuiche.toAbsolutePath().toString());
                    quicheLoaded = true;
                }
            }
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
        preparation = CompletableFuture.completedFuture(null);
    }

    public static boolean ensureIrohLoaded() {
        if (loaded || Native.isLoaded()) {
            loaded = true;
            return true;
        }
        if (AndroidDetector.isAndroid()) {
            Path androidNative = AndroidNatives.loadBundledLibraries();
            if (androidNative != null || System.getProperty("link.e4mc.native_path") != null) {
                loaded = true;
                return true;
            }
        }

        NativePlatform platform = platform();
        if (!platform.isSupported()) {
            NativeDownloader.recordLoadError(new UnsupportedOperationException("Unsupported platform: " + platform));
            return false;
        }
        Path bundled = extractBundledIroh(platform);
        if (bundled != null) {
            System.setProperty("link.e4mc.dialtone.native_path", bundled.toAbsolutePath().toString());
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
        return ensureIrohLoaded();
    }

    public static boolean requiresQuicheNative() {
        NativePlatform platform = platform();
        return platform.isSupported() && DesktopNativeFamily.INSTANCE.quicheFilename(platform.key()) != null;
    }

    public static boolean hasQuicheNative() {
        if (!requiresQuicheNative()) {
            return true;
        }
        if (quicheLoaded) {
            return true;
        }
        CompletableFuture<Path> prep = preparation;
        if (prep != null && !prep.isDone()) {
            try {
                prep.get(20, TimeUnit.SECONDS);
            } catch (Throwable ignored) {
            }
        }
        return quicheLoaded;
    }

    public static boolean usesUpstreamLoader() {
        NativePlatform platform = platform();
        return platform.isSupported() && "x86_64".equals(platform.arch());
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
        boolean isAndroid = AndroidDetector.isAndroid();
        sb.append("  android: ").append(isAndroid)
          .append(" (").append(AndroidDetector.reason()).append(")\n\n");

        sb.append("[Native Libraries]\n");
        if (isAndroid) {
            Path loadDir = AndroidNatives.activeLoadDir != null ? AndroidNatives.activeLoadDir : AndroidNatives.pickExecDirectory();
            sb.append("  source:         jar/assets/natives/android/\n");
            sb.append("  android abi:    arm64-v8a\n");
            sb.append("  load dir:       ").append(loadDir != null ? loadDir.toAbsolutePath().toString() : "(none)").append("\n");
            sb.append("  quiche native:  ").append(quicheLoaded || System.getProperty("link.e4mc.native_path") != null ? "READY" : "UNAVAILABLE").append("\n");
            sb.append("  iroh native:    ").append(loaded || Native.isLoaded() ? "READY" : "UNAVAILABLE").append("\n");
            sb.append("  last error:     ").append(AndroidNatives.lastError).append("\n");
            sb.append("  files status:\n");
            for (Map.Entry<String, String> entry : AndroidNatives.LOAD_STATUS.entrySet()) {
                sb.append("    ").append(entry.getKey()).append(": ").append(entry.getValue()).append("\n");
            }
        } else {
            NativePlatform p = platform();
            sb.append("  source:         jar/assets/natives/desktop/\n");
            sb.append("  platform key:   ").append(p).append("\n");
            sb.append("  dialtone (p2p): ").append(isLoaded() ? "LOADED" : "UNAVAILABLE").append("\n");
            if (requiresQuicheNative()) {
                sb.append("  quiche (win-arm64): ").append(hasQuicheNative() ? "READY" : "MISSING").append("\n");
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
        if (usesUpstreamLoader()) {
            try {
                String dir = ProjectDirectories.from("link", "e4mc", "e4mc").cacheDir;
                if (dir != null && !dir.isEmpty()) {
                    return Paths.get(dir);
                }
            } catch (Throwable ignored) {
            }
            return Paths.get(System.getProperty("user.home", "."), ".e4mc_cache");
        }
        return NativeDownloader.cacheDir(configDir, DesktopNativeFamily.INSTANCE, platform());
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

    private static Path extractBundledIroh(NativePlatform platform) {
        String familyName = DesktopNativeFamily.INSTANCE.artifactFilename(platform.key());
        Path extracted = extractResourceFile(familyName, platform.key());
        if (extracted != null) {
            return extracted;
        }
        String[] modernNames = {
                "iroh_java_windows_x86_64_b296210.dll",
                "iroh_java_windows_aarch_64_b296210.dll",
                "libiroh_java_linux_x86_64_b296210.so",
                "libiroh_java_linux_aarch_64_b296210.so",
                "libiroh_java_darwin_x86_64_b296210.dylib",
                "libiroh_java_darwin_aarch_64_b296210.dylib"
        };
        for (String candidate : modernNames) {
            extracted = extractResourceFile(candidate, platform.key());
            if (extracted != null) {
                return extracted;
            }
        }
        return null;
    }

    private static Path extractResourceFile(String filename, String platformKey) {
        if (filename == null) return null;
        String[] paths = {
                "/assets/natives/desktop/" + filename,
                "/assets/natives/desktop/" + platformKey + "/" + filename,
                "/assets/natives/android/" + filename,
                "/assets/natives/android/" + platformKey + "/" + filename,
                "/natives/" + filename,
                "/natives/" + platformKey + "/" + filename,
                "/" + filename
        };
        for (String path : paths) {
            try (InputStream in = DesktopNatives.class.getResourceAsStream(path)) {
                if (in != null) {
                    Path tempDir = Files.createTempDirectory("e4mc_bundled_");
                    tempDir.toFile().deleteOnExit();
                    Path target = tempDir.resolve(filename);
                    target.toFile().deleteOnExit();
                    Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
                    return target.toAbsolutePath();
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }
}
