package link.e4all;

import com.google.gson.Gson;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import link.e4all.natives.AndroidNativeFamily;
import link.e4all.natives.DesktopNatives;
import link.e4all.natives.DesktopNativeFamily;
import link.e4all.natives.NativeDownloader;

public class Doctor {
    private static final Duration DOCTOR_HTTP_TIMEOUT = Duration.ofSeconds(5);

    private static String formatException(Throwable t) {
        var baos = new ByteArrayOutputStream();
        t.printStackTrace(new PrintStream(baos, true, StandardCharsets.UTF_8));
        return baos.toString(StandardCharsets.UTF_8);
    }

    private static String resolveDnsSection(String dnsHost) {
        var sb = new StringBuilder();
        sb.append("dns test results:\n");
        sb.append("  ").append(NetDns.describeResolver()).append("\n");
        try {
            long dnsStart = System.nanoTime();
            var dnsAddress = NetDns.resolve(dnsHost);
            long dnsMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - dnsStart);
            sb.append("  resolved ").append(dnsHost).append(" to ").append(dnsAddress)
                    .append(" in ").append(dnsMillis).append("ms\n");
        } catch (Throwable t) {
            sb.append("  resolving ").append(dnsHost).append(" failed:\n");
            sb.append(formatException(t)).append("\n");
        }
        return sb.toString();
    }

    private static String fetchCdnTestSection() {
        var sb = new StringBuilder();
        sb.append("natives CDN test results:\n");
        try {
            var response = NetDns.httpFetch(new URI("https://natives.e4mc.link/doctor-test-target"), DOCTOR_HTTP_TIMEOUT);
            var exceptional = false;
            if (response.status != 200) {
                exceptional = true;
                sb.append("status code was not 200, it was: ").append(response.status).append("\n");
            }
            if (!"if you can read this, e4mc natives are available. qmqj8c13nzdr0kd10gihcila".equals(response.body)) {
                exceptional = true;
                sb.append("response was unexpected, got: ").append(response.body).append("\n");
            }
            if (!exceptional) {
                sb.append("no issues found.\n");
            }
        } catch (Exception e) {
            sb.append("exception during request:\n").append(formatException(e)).append("\n");
        }
        return sb.toString();
    }

    private static String fetchBrokerAndRelaySection() {
        var sb = new StringBuilder();
        sb.append("broker API test results:\n");
        QuiclimeSession.BrokerResponse brokerResponse = null;
        try {
            if (Config.INSTANCE.useBroker.value()) {
                sb.append("using broker ").append(Config.INSTANCE.brokerUrl.value()).append("\n");
                var response = NetDns.httpFetch(new URI(Config.INSTANCE.brokerUrl.value()), DOCTOR_HTTP_TIMEOUT);
                var exceptional = false;
                if (response.status != 200) {
                    exceptional = true;
                    sb.append("status code was not 200, it was: ").append(response.status).append("\n");
                }
                brokerResponse = new Gson().fromJson(response.body, QuiclimeSession.BrokerResponse.class);
                if (!exceptional) {
                    sb.append("no issues found.\n");
                }
            } else {
                sb.append("not using broker.\n");
                var resp = new QuiclimeSession.BrokerResponse();
                resp.id = "custom";
                resp.host = Config.INSTANCE.relayHost.value();
                resp.port = Config.INSTANCE.relayPort.value();
                brokerResponse = resp;
            }
        } catch (Exception e) {
            sb.append("exception during request:\n").append(formatException(e)).append("\n");
        }
        sb.append("broker response:\n");
        if (brokerResponse == null) {
            sb.append("none successfully received.\n");
        } else {
            sb.append(String.format("relay id is %s, host is %s, port is %d.\n",
                    brokerResponse.id, brokerResponse.host, brokerResponse.port));
        }
        sb.append("relay HTTP test results:\n");
        if (brokerResponse == null) {
            sb.append("no broker response.\n");
        } else if (brokerResponse.host == null || !brokerResponse.host.endsWith(".e4mc.link")) {
            sb.append("host is not standard. not attempting ping.\n");
        } else {
            try {
                var response = NetDns.httpFetch(
                        new URI(String.format("https://%s/ping", brokerResponse.host)), DOCTOR_HTTP_TIMEOUT);
                var exceptional = false;
                if (response.status != 200) {
                    exceptional = true;
                    sb.append("status code was not 200, it was: ").append(response.status).append("\n");
                }
                if (!"OK".equals(response.body)) {
                    exceptional = true;
                    sb.append("response was unexpected, got: ").append(response.body).append("\n");
                }
                if (!exceptional) {
                    sb.append("no issues found.\n");
                }
            } catch (Exception e) {
                sb.append("exception during request:\n").append(formatException(e)).append("\n");
            }
        }
        return sb.toString();
    }

    public static String doctor() {
        var androidResult = AndroidDetector.detect();
        String dnsHost = "broker.e4mc.link";
        try {
            var brokerHost = new URI(Config.INSTANCE.brokerUrl.value()).getHost();
            if (brokerHost != null && !brokerHost.isEmpty()) {
                dnsHost = brokerHost;
            }
        } catch (Exception ignored) {}

        // Run independent network probes concurrently so unreachable hosts don't stack timeouts
        var probeExec = NativeDownloader.probeExecutor();
        CompletableFuture<String> nativeHostFuture = CompletableFuture.supplyAsync(() -> {
            if (androidResult.isAndroid()) {
                return AndroidNatives.hostStatus();
            }
            if (DesktopNatives.usesUpstreamLoader()) {
                return NativeDownloader.probeHost("https://natives.e4mc.link/");
            }
            return NativeDownloader.probeHosts(DesktopNativeFamily.INSTANCE, DesktopNatives.platform());
        }, probeExec);
        final String resolvedDnsHost = dnsHost;
        CompletableFuture<String> dnsFuture = CompletableFuture.supplyAsync(
                () -> resolveDnsSection(resolvedDnsHost), probeExec);
        CompletableFuture<String> cdnFuture = CompletableFuture.supplyAsync(
                Doctor::fetchCdnTestSection, probeExec);
        CompletableFuture<String> brokerRelayFuture = CompletableFuture.supplyAsync(
                Doctor::fetchBrokerAndRelaySection, probeExec);

        var result = new StringBuilder();
        result.append("=== e4mc-remapped Doctor Report ===\n");
        result.append("mod sha512: ");
        try {
            var path = Agnos.jarPath();
            if (path != null && Files.isRegularFile(path)) {
                var bytes = Files.readAllBytes(path);
                var md = MessageDigest.getInstance("SHA-512");
                var digest = md.digest(bytes);
                result.append(HexFormat.of().formatHex(digest));
            } else {
                result.append("(dev environment / not a jar)");
            }
        } catch (Exception e) {
            result.append("(digest error: ").append(e.getMessage()).append(")");
        }
        result.append("\n\n[Platform]\n");
        result.append("  os: ").append(System.getProperty("os.name", "unknown"))
              .append(" (").append(System.getProperty("os.arch", "unknown")).append(")\n");
        result.append("  vm: ").append(System.getProperty("java.vm.name", "unknown")).append("\n");
        result.append("  android: ").append(androidResult.isAndroid())
              .append(androidResult.isAndroid() ? " (" + androidResult.reason() + ")" : "").append("\n");

        result.append("\n[Native Libraries]\n");
        if (!androidResult.isAndroid()) {
            var platform = DesktopNatives.platform();
            result.append("  platform key:   ").append(platform).append("\n");
            result.append("  bundled in jar: ").append(NativeDownloader.bundledStatus(DesktopNativeFamily.INSTANCE, platform)).append("\n");
            result.append("  extracted dir:  ").append(DesktopNatives.cachePath()).append("\n");
            result.append("  load dir:       ").append(NativeDownloader.loadDir(DesktopNativeFamily.INSTANCE, platform)).append("\n");
            result.append("  disk cache:     ").append(NativeDownloader.cacheHashStatus(DesktopNativeFamily.INSTANCE, platform)).append("\n");
            result.append("  dialtone (p2p): ").append(DesktopNatives.isLoaded() ? "LOADED" : "UNAVAILABLE").append("\n");
            if (DesktopNatives.requiresQuicheNative()) {
                result.append("  quiche (win-arm64): ").append(DesktopNatives.hasQuicheNative() ? "READY" : "MISSING").append("\n");
            }
            try {
                boolean quicOk = io.netty.incubator.codec.quic.Quic.isAvailable();
                result.append("  netty quic:     ").append(quicOk ? "AVAILABLE" : "UNAVAILABLE");
                if (!quicOk && io.netty.incubator.codec.quic.Quic.unavailabilityCause() != null) {
                    result.append(" (").append(io.netty.incubator.codec.quic.Quic.unavailabilityCause().getMessage()).append(")");
                }
                result.append("\n");
            } catch (Throwable t) {
                result.append("  netty quic:     error (").append(t.getMessage()).append(")\n");
            }
            result.append("  last error:     ").append(NativeDownloader.lastError()).append("\n");
        } else {
            var platform = AndroidNatives.platform();
            result.append("  android abi:    ").append(AndroidPlatform.abi()).append(" (").append(platform.key()).append(")\n");
            result.append("  bundled in jar: ").append(NativeDownloader.bundledStatus(AndroidNativeFamily.INSTANCE, platform)).append("\n");
            result.append("  extracted dir:  ").append(AndroidNatives.cachePath()).append("\n");
            result.append("  load dir:       ").append(AndroidNatives.loadPath()).append("\n");
            result.append("  disk cache:     ").append(AndroidNatives.hashStatus()).append("\n");
            result.append("  quiche native:  ").append(AndroidNatives.hasQuicheNative() ? "READY" : "UNAVAILABLE").append("\n");
            result.append("  iroh native:    ").append(AndroidNatives.hasIrohNative() ? "READY" : "UNAVAILABLE").append("\n");
            result.append("  last error:     ").append(AndroidNatives.lastError()).append("; ").append(NativeDownloader.lastError()).append("\n");
        }
        String nativePath = System.getProperty("link.e4mc.native_path");
        String dialtoneNativePath = System.getProperty("link.e4mc.dialtone.native_path");
        if (nativePath != null || dialtoneNativePath != null) {
            result.append("  active system properties:\n");
            if (nativePath != null) result.append("    link.e4mc.native_path: ").append(nativePath).append("\n");
            if (dialtoneNativePath != null) result.append("    link.e4mc.dialtone.native_path: ").append(dialtoneNativePath).append("\n");
        }

        result.append("\n[Session & Relay]\n");
        var session = SessionManager.current();
        if (session != null) {
            result.append("  state:  ").append(session.state).append("\n");
            result.append("  domain: ").append(session.assignedDomain != null ? session.assignedDomain : "(none)").append("\n");
            if (session.failureCause != null) {
                result.append("  failure:\n").append(formatException(session.failureCause)).append("\n");
            }
        } else {
            result.append("  state:  no active session\n");
        }

        result.append("\n[Network Diagnostics]\n");
        result.append(awaitProbe(dnsFuture).trim()).append("\n");
        result.append(awaitProbe(brokerRelayFuture).trim()).append("\n");
        result.append(awaitProbe(cdnFuture).trim()).append("\n");
        return result.toString();
    }

    private static String awaitProbe(CompletableFuture<String> future) {
        try {
            return future.get(15, TimeUnit.SECONDS);
        } catch (Exception e) {
            return "probe timed out or failed: " + e + "\n";
        }
    }
}
