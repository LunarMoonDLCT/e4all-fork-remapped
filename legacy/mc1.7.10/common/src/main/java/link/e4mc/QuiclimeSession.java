package link.e4mc;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.EventLoopGroup;
import link.e4all.dialtone.DialtoneAddress;
import link.e4all.dialtone.DialtoneServerChannel;
import link.e4all.natives.DesktopNatives;
import link.e4mc.platform.Services;
import net.minecraft.event.ClickEvent;
import net.minecraft.event.HoverEvent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.ChatStyle;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IChatComponent;

import java.util.concurrent.atomic.AtomicBoolean;

public class QuiclimeSession {
    public volatile State state = State.STARTING;
    public volatile Throwable failureCause = null;
    public volatile String assignedDomain = null;

    public enum State {
        STARTING,
        STARTED,
        UNHEALTHY,
        STOPPING,
        STOPPED
    }

    private final ChannelHandler mcChildHandler;
    private final EventLoopGroup mcGroup;
    private final MinecraftServer ownerServer;

    public volatile String targetRelayHost;
    public volatile int targetRelayPort;
    private volatile DialtoneServerChannel dialtoneChannel;
    private final AtomicBoolean stopInitiated = new AtomicBoolean(false);
    private final AtomicBoolean announced = new AtomicBoolean(false);

    public QuiclimeSession() {
        this(null, null, null);
    }

    public QuiclimeSession(ChannelHandler mcChildHandler, EventLoopGroup mcGroup, MinecraftServer ownerServer) {
        this.mcChildHandler = mcChildHandler;
        this.mcGroup = mcGroup;
        this.ownerServer = ownerServer;
    }

    public MinecraftServer ownerServer() {
        return ownerServer;
    }

    public boolean ownsServer(MinecraftServer server) {
        return server != null && server == ownerServer;
    }

    public boolean isDialtoneActive() {
        return dialtoneChannel != null && dialtoneChannel.isActive();
    }

    public void startAsync() {
        Thread thread = new Thread(this::start, "e4all_direct-init");
        thread.setDaemon(true);
        thread.start();
    }

    public void start() {
        try {
            if (stopInitiated.get()) {
                return;
            }
            if (!Config.INSTANCE.hostEnabled.value()) {
                throw new IllegalStateException("e4mc hosting is disabled in config (hostEnabled=false).");
            }
            if (mcChildHandler == null || mcGroup == null) {
                throw new IllegalStateException("Missing Minecraft NetworkSystem handler/group for direct P2P hosting.");
            }
            resolveRelay();
            E4mcClient.LOGGER.info("e4all: connecting to QUIC relay at {}:{}", targetRelayHost, targetRelayPort);
            if (!DesktopNatives.ensureIrohLoaded()) {
                throw new UnsupportedOperationException("iroh native library could not be loaded: " + DesktopNatives.lastError());
            }

            new ServerBootstrap()
                    .channel(DialtoneServerChannel.class)
                    .handler(new ChannelInboundHandlerAdapter() {
                        @Override
                        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
                            super.userEventTriggered(ctx, evt);
                            if (evt instanceof DialtoneAddress) {
                                onDomainAssigned(((DialtoneAddress) evt).actualAddress);
                            }
                        }

                        @Override
                        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                            E4mcClient.LOGGER.warn("e4all: relay channel error", cause);
                        }
                    })
                    .childHandler(mcChildHandler)
                    .group(mcGroup)
                    .localAddress(new DialtoneAddress(targetRelayHost + ":" + targetRelayPort))
                    .bind()
                    .addListener((ChannelFutureListener) future -> {
                        if (!future.isSuccess()) {
                            fail(future.cause());
                            return;
                        }
                        if (stopInitiated.get()) {
                            future.channel().close();
                            return;
                        }
                        dialtoneChannel = (DialtoneServerChannel) future.channel();
                        E4mcClient.LOGGER.info("e4all: QUIC relay tunnel bound, awaiting domain assignment");
                    });
        } catch (Throwable e) {
            fail(e);
        }
    }

    private void resolveRelay() {
        if (!Config.INSTANCE.useBroker.value()) {
            this.targetRelayHost = Config.INSTANCE.relayHost.value();
            this.targetRelayPort = Config.INSTANCE.relayPort.value();
            return;
        }
        try {
            java.net.URL url = new java.net.URL(Config.INSTANCE.brokerUrl.value());
            java.net.HttpURLConnection conn = (java.net.HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(Config.INSTANCE.relayConnectTimeoutMs.value());
            conn.setReadTimeout(Config.INSTANCE.relayConnectTimeoutMs.value());
            conn.setRequestMethod("GET");
            if (conn.getResponseCode() == 200) {
                try (java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(conn.getInputStream()))) {
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = reader.readLine()) != null) sb.append(line);
                    String resp = sb.toString().trim();
                    if (resp.contains("\"host\"")) {
                        int hIdx = resp.indexOf("\"host\"");
                        int colon = resp.indexOf(':', hIdx);
                        int q1 = resp.indexOf('"', colon);
                        int q2 = resp.indexOf('"', q1 + 1);
                        this.targetRelayHost = resp.substring(q1 + 1, q2);
                        this.targetRelayPort = Config.INSTANCE.relayPort.value();
                        return;
                    }
                }
            }
        } catch (Throwable t) {
            E4mcClient.LOGGER.warn("e4all: failed to resolve relay from broker, using fallback relay", t);
        }
        this.targetRelayHost = Config.INSTANCE.relayHost.value();
        this.targetRelayPort = Config.INSTANCE.relayPort.value();
    }

    private void onDomainAssigned(String domain) {
        if (stopInitiated.get() || domain == null || domain.trim().isEmpty()) {
            return;
        }
        domain = domain.trim();
        assignedDomain = domain;
        state = State.STARTED;

        if (announced.compareAndSet(false, true) && Services.AGNOS.isClient()) {
            String display = Config.INSTANCE.hideDomainInChat.value() ? "(domain hidden — click to copy)" : domain;
            IChatComponent codeComp = new ChatComponentText(display);
            codeComp.setChatStyle(new ChatStyle()
                    .setColor(EnumChatFormatting.GREEN)
                    .setUnderlined(true)
                    .setChatClickEvent(new ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, domain))
                    .setChatHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                            new ChatComponentText("Click to copy domain"))));

            IChatComponent stopBtn = new ChatComponentText(" [Stop]");
            stopBtn.setChatStyle(new ChatStyle()
                    .setColor(EnumChatFormatting.RED)
                    .setChatClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/lan4i stop"))
                    .setChatHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                            new ChatComponentText("Click to stop hosting"))));

            IChatComponent msg = new ChatComponentText("[e4mc] World hosted at: ");
            msg.appendSibling(codeComp);
            msg.appendSibling(stopBtn);

            if (Config.INSTANCE.offlineMode.value()) {
                if (Config.INSTANCE.uuidFixer.value()) {
                    msg.appendSibling(new ChatComponentText("\n\u00A7e\u26A0 Offline mode + UUID Fix enabled.\u00A7r"));
                } else {
                    msg.appendSibling(new ChatComponentText("\n\u00A7e\u26A0 Offline mode enabled.\u00A7r"));
                }
            }
            E4mcClient.sendClientMessage(msg);
        }
    }

    private void fail(Throwable e) {
        if (stopInitiated.get() || state == State.STOPPED) {
            return;
        }
        state = State.UNHEALTHY;
        failureCause = e;
        cleanupChannels();
        String detail = e == null ? "unknown error" : (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        E4mcClient.LOGGER.error(e, "e4all: QUIC relay session failed: {}", detail);
        E4mcClient.sendClientMessage(new ChatComponentText(
                "\u00A7c[e4all]\u00A7r Hosting failed: " + detail));
    }

    private void cleanupChannels() {
        DialtoneServerChannel ch = dialtoneChannel;
        dialtoneChannel = null;
        if (ch != null) {
            try {
                ch.close();
            } catch (Throwable ignored) {
            }
        }
    }

    public void stop() {
        if (!stopInitiated.compareAndSet(false, true)) {
            return;
        }
        state = State.STOPPING;
        cleanupChannels();
        state = State.STOPPED;
    }
}
