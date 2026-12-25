package link.e4all;

import link.e4all.natives.AndroidNativeFamily;
import link.e4all.natives.NativeDownloader;
import link.e4all.natives.NativePlatform;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

public final class AndroidNatives {
    private static final Logger LOGGER = LoggerFactory.getLogger(E4allClient.MOD_ID);
    private static final AtomicBoolean USER_NOTIFIED = new AtomicBoolean();
    private static volatile boolean quicheNativeAvailable;
    private static volatile boolean irohNativeAvailable;
    private static volatile CompletableFuture<Boolean> preparation;
    private static volatile String lastError = "none";

    private AndroidNatives() {}

    public static synchronized void prepare() {
        if (!AndroidDetector.isAndroid() || preparation != null) return;
        String abi = AndroidPlatform.abi();
        if (!AndroidPlatform.isSupported(abi)) {
            lastError = "unsupported Android ABI: " + abi;
            LOGGER.warn("e4mc remapped: Android ABI {} is not present in the native release", abi);
            notifyOnce(Mirror.translatable("text.e4all_minecraft.android.unsupportedAbi", abi));
            preparation = CompletableFuture.completedFuture(false);
            return;
        }
        NativePlatform platform = platform();
        preparation = NativeDownloader.prepareFiles(AndroidNativeFamily.INSTANCE, platform).thenApply(AndroidNatives::load)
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
            Path nativeLib = findNativeLibrary(files);
            Path quiche = stageQuicheForLoad(nativeLib);

            System.load(nativeLib.toAbsolutePath().toString());

            System.setProperty("link.e4mc.native_path", quiche.toAbsolutePath().toString());
            System.setProperty("link.e4mc.dialtone.native_path", nativeLib.toAbsolutePath().toString());
            quicheNativeAvailable = true;
            irohNativeAvailable = true;
            lastError = "none";
            LOGGER.info("e4mc remapped: verified Android native (QUIC + Iroh) is ready at {}", nativeLib);
            return true;
        } catch (Throwable error) {
            lastError = error.toString();
            quicheNativeAvailable = false;
            irohNativeAvailable = false;
            LOGGER.warn("e4mc remapped: Android native library load failed", error);
            reportUnavailable();
            return false;
        }
    }

    private static Path findNativeLibrary(Map<String, Path> files) {
        String expected = AndroidNativeFamily.INSTANCE.artifactFilename(platform().key());
        Path path = files.get(expected);
        if (path != null) return path;
        for (Map.Entry<String, Path> entry : files.entrySet()) {
            String key = entry.getKey();
            if (key.contains("android-arm64-v8a") || key.contains("e4all-native") || key.endsWith(".so")) {
                return entry.getValue();
            }
        }
        if (!files.isEmpty()) {
            return files.values().iterator().next();
        }
        throw new IllegalStateException("Android manifest did not provide native library (available: " + files.keySet() + ")");
    }

    private static Path stageQuicheForLoad(Path quiche) throws java.io.IOException {
        if (quiche.getFileName().toString().contains("netty_quiche")) {
            return quiche.toAbsolutePath();
        }
        Path target = quiche.resolveSibling("libnetty_quiche.so");
        long expectedSize = java.nio.file.Files.size(quiche);
        if (!java.nio.file.Files.isRegularFile(target) || java.nio.file.Files.size(target) != expectedSize) {
            java.nio.file.Files.copy(quiche, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        return target.toAbsolutePath();
    }

    private static void notifyOnce(net.minecraft.network.chat.Component message) {
        if (Agnos.isClient() && Mirror.isInWorld() && USER_NOTIFIED.compareAndSet(false, true)) {
            Mirror.addMessage(message);
        }
    }

    public static void reportUnavailable() {
        notifyOnce(Mirror.translatable("text.e4all_minecraft.android.nativesUnavailable"));
    }

    public static boolean hasQuicheNative() { return quicheNativeAvailable; }
    public static boolean hasIrohNative() { return irohNativeAvailable; }
    public static CompletableFuture<Boolean> preparation() { return preparation; }
    public static String lastError() { return lastError; }
    public static NativePlatform platform() { return detectedPlatform(); }
    private static NativePlatform detectedPlatform() {
        String abi = AndroidPlatform.abi();
        return NativePlatform.registered("android", abi, "android-" + abi, "so");
    }
    public static Path cachePath() { return NativeDownloader.cacheDir(AndroidNativeFamily.INSTANCE, detectedPlatform()); }
    public static Path loadPath() { return NativeDownloader.loadDir(AndroidNativeFamily.INSTANCE, detectedPlatform()); }
    public static String hashStatus() { return NativeDownloader.cacheHashStatus(AndroidNativeFamily.INSTANCE, detectedPlatform()); }
    public static String hostStatus() { return NativeDownloader.probeHosts(AndroidNativeFamily.INSTANCE, detectedPlatform()); }
}
