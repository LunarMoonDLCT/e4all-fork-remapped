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
            Path cxx = required(files, "libc++_shared.so");
            Path shim = required(files, "libcxxpreload.so");
            required(files, "libiroh_java.so");
            Path quiche = stageQuicheForLoad(required(files, "libnetty_quiche.so"));

            try { System.load(cxx.toAbsolutePath().toString()); }
            catch (Throwable alreadyLoadedOrUnavailable) {
                LOGGER.debug("e4mc remapped: libc++ runtime was already loaded or will be loaded by the shim", alreadyLoadedOrUnavailable);
            }
            System.load(shim.toAbsolutePath().toString());
            if (!preloadCxx0(cxx.toAbsolutePath().toString())) {
                throw new UnsatisfiedLinkError("Android libc++ runtime could not be made visible to dependent libraries");
            }

            System.setProperty("link.e4mc.native_path", quiche.toAbsolutePath().toString());
            quicheNativeAvailable = true;
            irohNativeAvailable = false;
            lastError = "none";
            LOGGER.info("e4mc remapped: verified Android QUIC native is ready; iroh P2P remains unavailable in launcher JVMs");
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
