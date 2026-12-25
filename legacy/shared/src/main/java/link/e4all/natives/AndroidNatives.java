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

public final class AndroidNatives {
    private static final TaggedLogger LOGGER = Logger.tag("e4mc_remapped");
    public static final Map<String, String> LOAD_STATUS = new LinkedHashMap<>();
    public static volatile Path activeLoadDir;
    public static volatile String lastError = "none";

    private AndroidNatives() {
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
                    LOGGER.info("e4mc remapped: [Android Doctor] loaded native {} -> {}", finalLibName, extracted);
                    if (finalLibName.contains("quiche")) {
                        System.setProperty("link.e4mc.native_path", extracted.toAbsolutePath().toString());
                    }
                    if (finalLibName.contains("iroh")) {
                        primary = extracted;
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
        return primary != null ? primary : (targetDir != null ? targetDir : null);
    }
}