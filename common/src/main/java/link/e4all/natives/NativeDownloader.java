package link.e4all.natives;

import link.e4all.Agnos;
import link.e4all.AndroidDetector;
import link.e4all.E4allClient;
import link.e4all.NetDns;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public final class NativeDownloader {
    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int READ_TIMEOUT_MS = 20000;
    private static final int PROBE_CONNECT_TIMEOUT_MS = 4000;
    private static final int PROBE_READ_TIMEOUT_MS = 5000;
    private static final Properties NATIVE_CONFIG = loadPropertiesResource("/e4all-native-config.properties");
    private static final ExecutorService PROBE_EXECUTOR = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "e4all-probe");
        t.setDaemon(true);
        return t;
    });
    private static volatile String lastError = "none";
    private static volatile String lastHashResult = "not checked";
    private static volatile String lastHostResults = "not checked";
    private NativeDownloader() {}

    public static CompletableFuture<Path> prepare(NativeFamily family, NativePlatform platform) {
        return prepareFiles(family, platform).thenApply(files -> files.get(family.artifactFilename(platform.key())));
    }

    public static CompletableFuture<Map<String, Path>> prepareFiles(NativeFamily family, NativePlatform platform) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                Map<String, Path> files = acquire(family, platform);
                lastError = "none";
                return files;
            }
            catch (Throwable failure) {
                lastError = failure.toString();
                E4allClient.LOGGER.warn("e4mc remapped: {} native unavailable: {}", family.id(), failure.toString());
                throw new java.util.concurrent.CompletionException(failure);
            }
        }, task -> {
            Thread thread = new Thread(task, "e4all-native-extract");
            thread.setDaemon(true);
            thread.start();
        });
    }

    private static Map<String, Path> acquire(NativeFamily family, NativePlatform platform) throws Exception {
        if (!platform.isSupported() || !family.platformKeys().contains(platform.key())) throw new IllegalStateException("Unsupported native platform: " + platform);
        Path cacheDir = cacheDir(family, platform.key());
        Files.createDirectories(cacheDir);
        Path loadDir = loadDir(family, platform.key());
        if (AndroidDetector.isAndroid() && !isAccessibleAndroidDir(loadDir)) {
            throw new IllegalStateException("No accessible app-internal Android directory found for native libraries (resolved " + loadDir + ")");
        }
        Files.createDirectories(loadDir);
        List<String> registeredNames = family.artifactFilenames(platform.key());
        Map<String, Path> ready = new LinkedHashMap<>();
        List<String> extractedStates = new ArrayList<>();
        for (String filename : registeredNames) {
            Path cached = cacheDir.resolve(filename);
            try (InputStream in = findResourceStream(family, platform, filename)) {
                if (in != null) {
                    if (!Files.isRegularFile(cached) || Files.size(cached) == 0) {
                        Path temp = Files.createTempFile(cacheDir, ".extract-", ".tmp");
                        try {
                            Files.copy(in, temp, StandardCopyOption.REPLACE_EXISTING);
                            moveAtomic(temp, cached);
                        } finally {
                            Files.deleteIfExists(temp);
                        }
                    }
                } else if (!Files.isRegularFile(cached)) {
                    throw new IllegalStateException("Bundled native resource not found for " + family.id() + "/" + filename
                            + " (expected in /assets/natives/" + family.id() + "/)");
                }
            }
            Path loaded = copyForLoad(cached, loadDir, filename);
            ready.put(filename, loaded);
            registerAliases(ready, filename, platform.key(), loaded);
            extractedStates.add(filename + "=bundled (" + Files.size(loaded) + " bytes)");
        }
        lastHashResult = String.join(", ", extractedStates);
        lastHostResults = "bundled assets (/assets/natives/" + family.id() + "/)";
        return ready;
    }

    private static InputStream findResourceStream(NativeFamily family, NativePlatform platform, String filename) {
        List<String> candidates = new ArrayList<>();
        List<String> nameVariants = new ArrayList<>();
        addNameAndVariants(nameVariants, filename);

        String stripped = filename.replaceFirst("^(?:e4all|e4mc)-(?:native|quiche)-\\d+-", "");
        addNameAndVariants(nameVariants, stripped);

        String platKey = platform.key();
        if (platKey != null && !platKey.isEmpty() && stripped.startsWith(platKey + "-")) {
            addNameAndVariants(nameVariants, stripped.substring(platKey.length() + 1));
        }

        if (filename.contains("quiche")) {
            addNameAndVariants(nameVariants, "libnetty_quiche.so");
            addNameAndVariants(nameVariants, "netty_quiche.so");
            addNameAndVariants(nameVariants, "quiche.so");
            if (platKey != null && !platKey.isEmpty()) {
                addNameAndVariants(nameVariants, platKey + ".so");
                addNameAndVariants(nameVariants, platKey + "." + platform.extension());
            }
        }

        List<String> prefixes = new ArrayList<>();
        prefixes.add("");
        prefixes.add("e4all-native-1-");
        prefixes.add("e4all-native-2-");
        prefixes.add("e4all-quiche-1-");
        prefixes.add("e4all-quiche-2-");
        if (family.nativeVersion() != null && !family.nativeVersion().isEmpty()) {
            prefixes.add("e4all-native-" + family.nativeVersion() + "-");
            prefixes.add("e4all-quiche-" + family.nativeVersion() + "-");
        }
        prefixes.add("e4mc-native-1-");
        prefixes.add("e4mc-quiche-1-");

        List<String> dirs = new ArrayList<>();
        String famId = family.id();
        if (famId != null && !famId.isEmpty()) {
            if (platKey != null && !platKey.isEmpty()) {
                dirs.add("/assets/natives/" + famId + "/" + platKey + "/");
            }
            dirs.add("/assets/natives/" + famId + "/");
        }
        if (platKey != null && !platKey.isEmpty()) {
            dirs.add("/assets/natives/" + platKey + "/");
        }
        dirs.add("/assets/natives/");
        dirs.add("/natives/");

        for (String dir : dirs) {
            for (String name : nameVariants) {
                for (String prefix : prefixes) {
                    if (platKey != null && !platKey.isEmpty() && !name.startsWith(platKey + "-") && !name.startsWith(platKey + ".")) {
                        InputStream in = openStream(dir + prefix + platKey + "-" + name);
                        if (in != null) return in;
                    }
                    InputStream in = openStream(dir + prefix + name);
                    if (in != null) return in;
                }
            }
        }
        return null;
    }

    private static void addNameAndVariants(List<String> list, String name) {
        if (name == null || name.isEmpty() || list.contains(name)) return;
        list.add(name);
        if (name.contains("libc++")) {
            String alt = name.replace("libc++", "libcxx");
            if (!list.contains(alt)) list.add(alt);
        }
        if (name.contains("libcxx")) {
            String alt = name.replace("libcxx", "libc++");
            if (!list.contains(alt)) list.add(alt);
        }
    }

    private static InputStream openStream(String path) {
        if (path == null) return null;
        InputStream in = NativeDownloader.class.getResourceAsStream(path);
        if (in != null) return in;
        String noSlash = path.startsWith("/") ? path.substring(1) : path;
        ClassLoader cl = NativeDownloader.class.getClassLoader();
        if (cl != null) {
            in = cl.getResourceAsStream(noSlash);
            if (in != null) {
                return in;
            }
        }
        ClassLoader ccl = Thread.currentThread().getContextClassLoader();
        if (ccl != null) {
            return ccl.getResourceAsStream(noSlash);
        }
        return null;
    }

    private static void registerAliases(Map<String, Path> map, String filename, String platformKey, Path path) {
        map.putIfAbsent(filename, path);
        String stripped = filename.replaceFirst("^(?:e4all|e4mc)-(?:native|quiche)-\\d+-", "");
        map.putIfAbsent(stripped, path);
        if (platformKey != null && !platformKey.isEmpty() && stripped.startsWith(platformKey + "-")) {
            String base = stripped.substring(platformKey.length() + 1);
            map.putIfAbsent(base, path);
            if (base.contains("libcxx")) {
                map.putIfAbsent(base.replace("libcxx", "libc++"), path);
            } else if (base.contains("libc++")) {
                map.putIfAbsent(base.replace("libc++", "libcxx"), path);
            }
        }
        if (filename.contains("libcxx")) {
            map.putIfAbsent(filename.replace("libcxx", "libc++"), path);
        } else if (filename.contains("libc++")) {
            map.putIfAbsent(filename.replace("libc++", "libcxx"), path);
        }
        if (filename.contains("quiche")
                || (platformKey != null && !platformKey.isEmpty() && (stripped.equals(platformKey + ".so")
                || (filename.contains(platformKey) && !filename.contains("iroh") && !filename.contains("libc"))))) {
            map.putIfAbsent("libnetty_quiche.so", path);
            map.putIfAbsent("netty_quiche.so", path);
        }
    }

    private static Properties loadPropertiesResource(String resourcePath) {
        Properties properties = new Properties();
        try (InputStream in = NativeDownloader.class.getResourceAsStream(resourcePath)) {
            if (in != null) {
                properties.load(in);
            }
        } catch (IOException ignored) {
        }
        return properties;
    }

    public static String nativeConfigProperty(String key) {
        return NATIVE_CONFIG.getProperty(key);
    }

    public static ExecutorService probeExecutor() {
        return PROBE_EXECUTOR;
    }

    private static Path copyForLoad(Path cached, Path dir, String filename) throws Exception {
        Path target = dir.resolve(filename);
        if (Files.isRegularFile(target) && Files.size(target) == Files.size(cached)) {
            try {
                Files.setPosixFilePermissions(target, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
            } catch (UnsupportedOperationException ignored) { }
            return target.toAbsolutePath();
        }
        if (target.equals(cached)) {
            try {
                Files.setPosixFilePermissions(target, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
            } catch (UnsupportedOperationException ignored) { }
            return target.toAbsolutePath();
        }
        String extension = filename.contains(".") ? filename.substring(filename.lastIndexOf('.')) : ".so";
        Path temp = Files.createTempFile(dir, ".load-", extension);
        try {
            Files.copy(cached, temp, StandardCopyOption.REPLACE_EXISTING);
            try {
                Files.setPosixFilePermissions(temp, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
            } catch (UnsupportedOperationException ignored) { }
            try {
                moveAtomic(temp, target);
            } catch (Exception moveError) {
                Files.copy(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
        try {
            Files.setPosixFilePermissions(target, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        } catch (UnsupportedOperationException ignored) { }
        return target.toAbsolutePath();
    }

    public static Path cacheDir(NativeFamily family, String key) {
        return Agnos.configDir().resolve("e4all").resolve("natives").resolve(family.nativeVersion()).resolve(key);
    }

    public static Path loadDir(NativeFamily family, String key) {
        if (AndroidDetector.isAndroid() || "android".equals(family.id())) {
            Path execBase = pickAndroidExecDir();
            if (execBase != null) {
                return execBase.resolve("e4all-natives").resolve(family.nativeVersion()).resolve(key);
            }
        }
        return cacheDir(family, key);
    }

    public static Path pickAndroidExecDir() {
        List<String> rawCandidates = new ArrayList<>();
        addIfNonEmpty(rawCandidates, System.getProperty("java.io.tmpdir"));
        addIfNonEmpty(rawCandidates, System.getenv("TMPDIR"));
        addIfNonEmpty(rawCandidates, System.getenv("MOD_ANDROID_RUNTIME"));
        addWithParent(rawCandidates, System.getProperty("jna.tmpdir"));
        addWithParent(rawCandidates, System.getProperty("io.netty.native.workdir"));
        addWithParent(rawCandidates, System.getProperty("org.lwjgl.system.SharedLibraryExtractPath"));

        String ldPath = System.getenv("LD_LIBRARY_PATH");
        if (ldPath != null && !ldPath.isBlank()) {
            for (String entry : ldPath.split(File.pathSeparator)) {
                if (entry != null && !entry.isBlank()) {
                    rawCandidates.add(entry.trim());
                    try {
                        Path p = Path.of(entry.trim()).getParent();
                        if (p != null) rawCandidates.add(p.toString());
                    } catch (Throwable ignored) {}
                }
            }
        }

        for (String raw : rawCandidates) {
            try {
                Path candidate = Path.of(raw);
                if (!isAccessibleAndroidDir(candidate)) {
                    continue;
                }
                Files.createDirectories(candidate);
                if (!Files.isWritable(candidate)) {
                    continue;
                }
                Path testDir = candidate.resolve("e4all-natives");
                Files.createDirectories(testDir);
                if (Files.isWritable(testDir)) {
                    return candidate;
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static void addIfNonEmpty(List<String> list, String value) {
        if (value != null && !value.isBlank()) {
            list.add(value.trim());
        }
    }

    private static void addWithParent(List<String> list, String value) {
        if (value != null && !value.isBlank()) {
            String trimmed = value.trim();
            try {
                Path p = Path.of(trimmed).getParent();
                if (p != null) list.add(p.toString());
            } catch (Throwable ignored) {}
            list.add(trimmed);
        }
    }

    public static boolean isAccessibleAndroidDir(Path path) {
        if (path == null) return false;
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
        if (!abs.startsWith("/data/") && !abs.startsWith("/data")
                && !abs.startsWith("/mnt/expand/") && !abs.startsWith("/mnt/expand")) {
            return false;
        }
        return true;
    }

    private static void moveAtomic(Path source, Path target) throws Exception {
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    public static Path cacheDir(NativeFamily family, NativePlatform platform) {
        return cacheDir(family, platform.key() == null ? "unsupported-" + platform.os() + "-" + platform.arch() : platform.key());
    }

    public static Path loadDir(NativeFamily family, NativePlatform platform) {
        return loadDir(family, platform.key() == null ? "unsupported-" + platform.os() + "-" + platform.arch() : platform.key());
    }
    public static String lastError() { return lastError; }
    public static String lastHashResult() { return lastHashResult; }
    public static String lastHostResults() { return lastHostResults; }
    static void recordLoadError(Throwable error) { lastError = error.toString(); }

    public static boolean hasBundledResource(NativeFamily family, NativePlatform platform, String filename) {
        try (InputStream in = findResourceStream(family, platform, filename)) {
            return in != null;
        } catch (Exception ignored) {
            return false;
        }
    }

    public static String bundledStatus(NativeFamily family, NativePlatform platform) {
        if (!platform.isSupported() || !family.platformKeys().contains(platform.key())) return "unsupported platform";
        List<String> results = new ArrayList<>();
        for (String filename : family.artifactFilenames(platform.key())) {
            boolean exists = hasBundledResource(family, platform, filename);
            results.add(filename + "=" + (exists ? "bundled(in-jar)" : "MISSING(not-in-jar)"));
        }
        return String.join(", ", results);
    }

    public static String cacheHashStatus(NativeFamily family, NativePlatform platform) {
        if (!platform.isSupported() || !family.platformKeys().contains(platform.key())) return "unsupported platform";
        try {
            List<String> results = new ArrayList<>();
            List<String> names = family.artifactFilenames(platform.key());
            for (String filename : names) {
                Path cache = cacheDir(family, platform.key()).resolve(filename);
                if (!Files.isRegularFile(cache)) results.add(filename + "=absent");
                else {
                    results.add(filename + "=present (" + Files.size(cache) + " bytes)");
                }
            }
            return String.join(", ", results);
        } catch (Exception error) { return "check failed: " + error; }
    }

    public static String probeHosts(NativeFamily family, NativePlatform platform) {
        lastHostResults = "bundled assets (/assets/natives/" + family.id() + "/)";
        return lastHostResults;
    }

    public static String probeHost(String raw) {
        try {
            URL url = new URL(raw);
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(PROBE_CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(PROBE_READ_TIMEOUT_MS);
            connection.setInstanceFollowRedirects(true);
            connection.setRequestMethod("HEAD");
            try {
                int status = connection.getResponseCode();
                if ("https".equalsIgnoreCase(connection.getURL().getProtocol()) && status >= 200 && status < 400) return url.getHost() + "=reachable";
                return url.getHost() + "=unreachable(HTTP " + status + ")";
            } finally { connection.disconnect(); }
        } catch (Exception error) {
            String host;
            try { host = new java.net.URL(raw).getHost(); } catch (Exception ignored) { host = raw; }
            return host + "=unreachable(" + error.getClass().getSimpleName() + ")";
        }
    }

}
