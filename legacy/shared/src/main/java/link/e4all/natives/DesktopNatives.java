package link.e4all.natives;

import dev.dirs.ProjectDirectories;
import link.e4mc.iroh.Native;
import org.tinylog.Logger;
import org.tinylog.TaggedLogger;

import java.io.InputStream;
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

    private DesktopNatives() {
    }

    public static synchronized void prepare(final Path configDir, final Consumer<String> notifier) {
        if (notifier != null) {
            userNotifier = notifier;
        }
        if (preparation != null) {
            return;
        }
        final NativePlatform platform = platform();
        if (!platform.isSupported()) {
            LOGGER.warn("e4all: unsupported desktop platform for iroh natives: {}", platform);
            preparation = CompletableFuture.completedFuture(null);
            return;
        }

        Path bundledIroh = extractBundledIroh(platform);
        if (bundledIroh != null) {
            System.setProperty("link.e4mc.dialtone.native_path", bundledIroh.toAbsolutePath().toString());
            String quicheName = DesktopNativeFamily.INSTANCE.quicheFilename(platform.key());
            if (quicheName != null) {
                Path bundledQuiche = extractResourceFile(quicheName, platform.key());
                if (bundledQuiche != null) {
                    System.setProperty("link.e4mc.native_path", bundledQuiche.toAbsolutePath().toString());
                    quicheLoaded = true;
                }
            }
            try {
                Native.ensureLoadedOrThrow();
                loaded = true;
                LOGGER.info("e4mc remapped: loaded bundled native from JAR for {}", platform);
                preparation = CompletableFuture.completedFuture(bundledIroh);
                return;
            } catch (Throwable t) {
                LOGGER.warn("e4mc remapped: bundled native in JAR failed to load, falling back", t);
            }
        }

        if (usesUpstreamLoader()) {
            preparation = CompletableFuture.completedFuture(null);
            return;
        }
        preparation = NativeDownloader.prepareFiles(configDir, DesktopNativeFamily.INSTANCE, platform)
                .thenApply(files -> {
                    try {
                        String quicheName = DesktopNativeFamily.INSTANCE.quicheFilename(platform.key());
                        if (quicheName != null) {
                            Path quiche = files.get(quicheName);
                            if (quiche == null) {
                                throw new IllegalStateException("Desktop manifest did not provide " + quicheName);
                            }
                            System.setProperty("link.e4mc.native_path", quiche.toAbsolutePath().toString());
                            quicheLoaded = true;
                            LOGGER.info("e4all: verified QUIC native for {}", platform);
                        }
                        String irohName = DesktopNativeFamily.INSTANCE.artifactFilename(platform.key());
                        Path path = files.get(irohName);
                        if (path == null) {
                            throw new IllegalStateException("Desktop manifest did not provide " + irohName);
                        }
                        System.setProperty("link.e4mc.dialtone.native_path", path.toAbsolutePath().toString());
                        Native.ensureLoadedOrThrow();
                        loaded = true;
                        LOGGER.info("e4all: loaded verified iroh native for {}", platform);
                        return path;
                    } catch (Throwable error) {
                        NativeDownloader.recordLoadError(error);
                        throw new CompletionException(error);
                    }
                })
                .whenComplete((path, failure) -> {
                    if (failure != null) {
                        notifyUser("§c[e4mc remapped]§r Native P2P library could not be loaded ("
                                + summarizeError(failure)
                                + "). Falling back to relay mode.");
                    }
                });
    }

    public static boolean ensureIrohLoaded() {
        if (loaded || Native.isLoaded()) {
            loaded = true;
            return true;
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
                return true;
            } catch (Throwable t) {
                LOGGER.warn("e4mc remapped: failed loading extracted bundled native", t);
            }
        }
        if (usesUpstreamLoader()) {
            try {
                Native.ensureLoadedOrThrow();
                loaded = true;
                return true;
            } catch (Throwable t) {
                NativeDownloader.recordLoadError(t);
                LOGGER.warn("e4all: failed to load desktop iroh native library", t);
                return false;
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
