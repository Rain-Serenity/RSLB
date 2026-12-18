package com.rserene.chosen.server.login;

import com.rserene.chosen.server.RSLB;
import com.rserene.chosen.server.auth.AuthResult;
import com.rserene.chosen.server.auth.LoginAuthResult;
import com.rserene.chosen.server.config.PluginConfig;
import com.rserene.chosen.server.main.RSLBCore;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import net.minecraft.network.Connection;
import net.minecraft.network.HandlerNames;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundChatSessionUpdatePacket;
import net.minecraft.network.protocol.login.ClientboundApplyOptionsPacket;
import net.minecraft.network.protocol.login.ClientboundLoginDisconnectPacket;
import net.minecraft.network.protocol.login.ConnectionOptionsPacket;
import net.minecraft.network.protocol.login.ServerboundKeyPacket;
import net.minecraft.network.protocol.login.ServerboundOptionsAppliedPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import net.minecraft.util.SignatureValidator;
import net.minecraft.util.crypto.PublicPeerInfo;
import net.minecraft.util.crypto.SessionKeyExchange;
import net.minecraft.util.crypto.SessionKeys;
import net.minecraft.util.crypto.StreamCryptoUtils;
import org.bukkit.Bukkit;

/**
 * 纯 NMS 多 Yggdrasil 登录拦截器（Paper / Folia 26.4 / 26.4.1）。
 *
 * 26.4 起原版登录握手由 RSA + 共享密钥的经典流程改为 X25519 会话密钥交换
 * （SessionKeyExchange / SessionKeys）：客户端 hello 之后服务端下发
 * ClientboundKeyPacket(salt, serverId, 公钥, shouldAuthenticate=true)，
 * 客户端回传 ServerboundKeyPacket(客户端公钥, 完整性摘要)，双方各自结合
 * salt 与公钥派生 AES 会话密钥与 HMAC 摘要，再经
 * ClientboundApplyOptionsPacket(FLAG_ENCRYPTION) / ServerboundOptionsAppliedPacket
 * 完成加密启用，最后才执行 hasJoined。
 *
 * 由于 shouldAuthenticate 在 26.4 已由原版固定为 true，本插件不再需要接管
 * ServerboundHelloPacket；只接管 ServerboundKeyPacket：
 *  - 从登录监听器取出原版创建的 SessionKeyExchange，用客户端公钥推导
 *    SessionKeys，校验完整性摘要（防中间人篡改），并取
 *    SessionKeys#computeKeysAuthenticationDigest 作为 hasJoined 的服务端标识；
 *  - 交给 RSLB 的 AuthHandler 对每个已配置的 Yggdrasil 服务校验，
 *    仅 ALLOW 时补发 AsyncPlayerPreLoginEvent、下发
 *    ClientboundApplyOptionsPacket(FLAG_ENCRYPTION)；
 *  - 客户端回传 ServerboundOptionsAppliedPacket 时再为连接安装 AES 编解码器，
 *    并把登录状态置为 VERIFYING，由原版 tick() 驱动压缩、重名检查与
 *    LoginFinished。未认证玩家在登录阶段即被断开，无法进入游戏。
 *
 * 同一拦截器贯穿到 play 阶段：按 settings.profile-key-verify 决定是否消费
 * ServerboundChatSessionUpdatePacket，跳过原版对会话公钥的签名校验，避免
 * 外置登录玩家因密钥非 Mojang 签发而被踢出。
 */
public final class LoginHandler {
    private static final String HANDLER_NAME = "rslb_login_handler";
    private static final String ACCEPTOR_CLASS = "io.netty.bootstrap.ServerBootstrap$ServerBootstrapAcceptor";
    private static final AtomicInteger AUTH_THREAD_ID = new AtomicInteger();

    private final RSLB plugin;
    private final MinecraftServer server;
    private final Map<Connection, LoginSession> sessions = new ConcurrentHashMap<>();
    private final Set<Object> wrappedAcceptors = ConcurrentHashMap.newKeySet();

    private Field sessionKeyExchangeField;
    private Method callPlayerPreLoginEventsMethod;

    private volatile io.papermc.paper.threadedregions.scheduler.ScheduledTask tickTask;

    public LoginHandler(RSLB plugin) {
        this.plugin = plugin;
        this.server = getMinecraftServer();
        try {
            this.sessionKeyExchangeField = ServerLoginPacketListenerImpl.class.getDeclaredField("sessionKeyExchange");
            this.sessionKeyExchangeField.setAccessible(true);
            this.callPlayerPreLoginEventsMethod =
                ServerLoginPacketListenerImpl.class.getDeclaredMethod("callPlayerPreLoginEvents", com.mojang.authlib.GameProfile.class);
            this.callPlayerPreLoginEventsMethod.setAccessible(true);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to resolve NMS fields for login interception", e);
        }
    }

    public void start() {
        this.wrapAcceptors();
        this.tickTask = Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, task -> injectAll(), 1L, 1L);
        plugin.getLogger().info("Login interceptor enabled - all logins will be verified against configured Yggdrasil services");
    }

    public void stop() {
        if (this.tickTask != null) {
            this.tickTask.cancel();
        }
    }

    private static MinecraftServer getMinecraftServer() {
        try {
            Object craftServer = Bukkit.getServer();
            Method getServer = craftServer.getClass().getMethod("getServer");
            return (MinecraftServer) getServer.invoke(craftServer);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to access MinecraftServer", e);
        }
    }

    private void injectAll() {
        wrapAcceptors();
        try {
            List<Connection> connections = this.server.getConnection().getConnections();
            for (Connection connection : connections) {
                if (connection.isMemoryConnection()) {
                    continue;
                }
                Channel channel = connection.channel;
                if (channel == null) {
                    continue;
                }
                if (channel.pipeline().get(HANDLER_NAME) != null) {
                    continue;
                }
                channel.eventLoop().execute(() -> inject(channel));
            }
        } catch (Exception e) {
            plugin.logDebug("Login interceptor scan failed: " + e.getMessage());
        }
    }

    /**
     * Wraps the ChannelInitializer of every server bootstrap acceptor so that
     * each newly accepted connection gets the login interceptor installed
     * inside initChannel(), i.e. before the first packet of the client is ever
     * processed. A plain per-tick scan loses the race against local clients
     * whose key packet arrives within milliseconds of the login start.
     */
    private void wrapAcceptors() {
        try {
            for (ChannelFuture future : getServerChannels()) {
                Channel serverChannel = future.channel();
                if (serverChannel == null) {
                    continue;
                }
                for (Map.Entry<String, ChannelHandler> entry : serverChannel.pipeline()) {
                    Class<?> acceptorType = findAcceptorType(entry.getValue().getClass());
                    if (acceptorType == null) {
                        continue;
                    }
                    ChannelHandler acceptor = entry.getValue();
                    if (this.wrappedAcceptors.contains(acceptor)) {
                        continue;
                    }
                    try {
                        Field childHandlerField = acceptorType.getDeclaredField("childHandler");
                        childHandlerField.setAccessible(true);
                        ChannelHandler original = (ChannelHandler) childHandlerField.get(acceptor);
                        if (original == null) {
                            continue;
                        }
                        ChannelInitializer<Channel> wrapper = new ChannelInitializer<Channel>() {
                            @Override
                            protected void initChannel(Channel ch) {
                                ch.pipeline().addLast(original);
                                inject(ch);
                            }
                        };
                        childHandlerField.set(acceptor, wrapper);
                        this.wrappedAcceptors.add(acceptor);
                        plugin.logDebug("Wrapped server bootstrap acceptor - login interception installed before first packet");
                    } catch (Exception e) {
                        plugin.logDebug("Failed to wrap server bootstrap acceptor: " + e.getMessage());
                    }
                }
            }
        } catch (Exception e) {
            plugin.logDebug("Acceptor wrap scan failed: " + e.getMessage());
        }
    }

    private List<ChannelFuture> getServerChannels() {
        try {
            Field channelsField = net.minecraft.server.network.ServerConnectionListener.class.getDeclaredField("channels");
            channelsField.setAccessible(true);
            return (List<ChannelFuture>) channelsField.get(this.server.getConnection());
        } catch (Exception e) {
            return List.of();
        }
    }

    private static Class<?> findAcceptorType(Class<?> clazz) {
        while (clazz != null && clazz != Object.class) {
            if (clazz.getName().equals(ACCEPTOR_CLASS)) {
                return clazz;
            }
            clazz = clazz.getSuperclass();
        }
        return null;
    }

    private void inject(Channel channel) {
        try {
            ChannelHandler packetHandler = channel.pipeline().get(HandlerNames.PACKET_HANDLER);
            if (!(packetHandler instanceof Connection connection)) {
                return;
            }
            if (connection.isMemoryConnection()) {
                return;
            }
            if (channel.pipeline().get(HANDLER_NAME) != null) {
                return;
            }
            channel.pipeline().addBefore(HandlerNames.PACKET_HANDLER, HANDLER_NAME, new Interceptor(connection));
            plugin.logDebug("Injected login interceptor for " + channel.remoteAddress());
        } catch (Exception e) {
            plugin.logDebug("Failed to inject login interceptor: " + e.getMessage());
        }
    }

    private final class Interceptor extends ChannelInboundHandlerAdapter {
        private final Connection connection;

        Interceptor(Connection connection) {
            this.connection = connection;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            // 26.4：ServerboundHelloPacket 交还原版处理，由原版创建
            // SessionKeyExchange 并下发 ClientboundKeyPacket(shouldAuthenticate=true)。
            if (msg instanceof ServerboundKeyPacket packet) {
                if (handleKey(packet)) {
                    return;
                }
            } else if (msg instanceof ServerboundOptionsAppliedPacket packet) {
                if (handleOptionsApplied(packet)) {
                    return;
                }
            } else if (msg instanceof ServerboundChatSessionUpdatePacket packet) {
                if (shouldDropChatSession(packet)) {
                    return;
                }
            }
            ctx.fireChannelRead(msg);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            sessions.remove(this.connection);
            ctx.fireChannelInactive();
        }

        /**
         * 接管 ServerboundKeyPacket：用原版协商中的 SessionKeyExchange 推导会话密钥，
         * 校验客户端回传的完整性摘要，并把 hasJoined 用的会话标识交给 RSLB 认证。
         *
         * @return true 表示该数据包已被本插件消费，不再交给原版处理
         */
        private boolean handleKey(ServerboundKeyPacket packet) {
            Object listener = this.connection.getPacketListener();
            if (!(listener instanceof ServerLoginPacketListenerImpl loginListener)) {
                return false;
            }
            if (loginListener.state != ServerLoginPacketListenerImpl.State.KEY) {
                // 非 26.4 标准握手（如代理转发场景），交还原版处理
                return false;
            }
            String username = loginListener.requestedUsername;
            SessionKeyExchange exchange = readSessionKeyExchange(loginListener);
            if (username == null || exchange == null) {
                plugin.logDebug("Key packet received without a negotiated session key exchange, handing back to vanilla");
                return false;
            }
            try {
                SessionKeys sessionKeys = exchange.createSessionKeys(new PublicPeerInfo(packet.clientKey(), username));
                byte[] integrityDigest = sessionKeys.computeIntegrityDigest();
                if (!MessageDigest.isEqual(integrityDigest, packet.signature())) {
                    plugin.getLogger().warning("Session integrity check failed for " + username + ", possibly a tampered handshake");
                    kick(username, "验证失败，请重新连接");
                    return true;
                }
                LoginSession session = new LoginSession(username, getIp());
                StreamCryptoUtils.IVPair ivPair = new StreamCryptoUtils.IVGenerator(integrityDigest).generatePair();
                session.setSessionKeys(sessionKeys);
                session.setIvPair(ivPair);
                session.setServerId(sessionKeys.computeKeysAuthenticationDigest());
                sessions.put(this.connection, session);
                clearSessionKeyExchange(loginListener);
                loginListener.state = ServerLoginPacketListenerImpl.State.AUTHENTICATING;
                plugin.logDebug(
                    "Verified session key exchange for " + username + ", serverId=" + session.getServerId()
                );
                authAsync(session);
                return true;
            } catch (Exception e) {
                plugin.getLogger().log(Level.SEVERE, "Failed to process key packet for " + username, e);
                kick(username, "认证过程发生错误，请重试");
                return true;
            }
        }

        /**
         * 客户端确认已按 ClientboundApplyOptionsPacket 准备加密后，为连接安装
         * AES 编解码器，并把登录状态推进到 VERIFYING 交还原版状态机。
         *
         * @return true 表示该数据包已被本插件消费
         */
        private boolean handleOptionsApplied(ServerboundOptionsAppliedPacket packet) {
            LoginSession session = sessions.get(this.connection);
            if (session == null) {
                return false;
            }
            SessionKeys sessionKeys = session.getSessionKeys();
            StreamCryptoUtils.IVPair ivPair = session.getIvPair();
            if (sessionKeys == null || ivPair == null) {
                return false;
            }
            Object listener = this.connection.getPacketListener();
            if (!(listener instanceof ServerLoginPacketListenerImpl loginListener)) {
                return false;
            }
            try {
                this.connection.setEncryptionKey(
                    sessionKeys.inboundStreamKey(SessionKeyExchange.DEFAULT_SERVER_SIDE),
                    ivPair.clientToServer(),
                    sessionKeys.outboundStreamKey(SessionKeyExchange.DEFAULT_SERVER_SIDE),
                    ivPair.serverToClient()
                );
                session.clearKeys();
                loginListener.state = ServerLoginPacketListenerImpl.State.VERIFYING;
                plugin.logDebug("Encryption enabled for " + session.getUsername());
            } catch (Exception e) {
                plugin.getLogger().log(Level.SEVERE, "Failed to enable encryption for " + session.getUsername(), e);
                kick(session.getUsername(), "认证过程发生错误，请重试");
            }
            return true;
        }

        private void authAsync(LoginSession session) {
            final String serverId = session.getServerId();
            new Thread(() -> {
                try {
                    LoginAuthResult authResult = (LoginAuthResult) plugin.getCoreAPI().getAuthHandler().auth(session.getUsername(), serverId, session.getIp());
                    if (authResult.getResult() == AuthResult.Result.ALLOW) {
                        com.rserene.chosen.server.profile.GameProfile profile = authResult.getResponse();
                        com.mojang.authlib.GameProfile mojangProfile = toMojangProfile(profile);
                        Object listener = this.connection.getPacketListener();
                        if (!(listener instanceof ServerLoginPacketListenerImpl loginListener)) {
                            plugin.getLogger().warning("Packet listener is not a login listener for " + session.getUsername() + ": " + listener);
                            return;
                        }
                        if (!this.connection.isConnected()) {
                            return;
                        }
                        try {
                            mojangProfile = firePlayerPreLoginEvents(loginListener, mojangProfile);
                        } catch (Exception e) {
                            plugin.getLogger().log(Level.SEVERE, "Failed to fire pre-login events for " + session.getUsername(), e);
                            kick(session.getUsername(), "认证过程发生错误，请重试");
                            return;
                        }
                        plugin.logDebug(
                            "Authenticated " + session.getUsername() + " -> " + mojangProfile.id() + " via RSLB"
                        );
                        completeLogin(loginListener, mojangProfile);
                    } else {
                        String reason = authResult.getKickMessage();
                        com.rserene.chosen.server.util.MessageUtil.sendLegacy(Bukkit.getConsoleSender(), reason);
                        kick(session.getUsername(), reason);
                    }
                } catch (Exception e) {
                    plugin.getLogger().log(Level.SEVERE, "Auth error for " + session.getUsername(), e);
                    kick(session.getUsername(), "认证过程发生错误，请重试");
                }
            }, "RSLB Auth #" + AUTH_THREAD_ID.incrementAndGet()).start();
        }

        /**
         * 认证通过后进入 26.4 的加密启用阶段：写入 resolvedUserProfile，
         * 下发 ClientboundApplyOptionsPacket(FLAG_ENCRYPTION)，
         * 等客户端回传 ServerboundOptionsAppliedPacket 后由 handleOptionsApplied 收尾。
         */
        private void completeLogin(ServerLoginPacketListenerImpl loginListener, com.mojang.authlib.GameProfile profile) {
            try {
                loginListener.resolvedUserProfile = profile;
                loginListener.state = ServerLoginPacketListenerImpl.State.APPLYING_ENCRYPTION;
                this.connection.send(new ClientboundApplyOptionsPacket(ConnectionOptionsPacket.FLAG_ENCRYPTION));
                plugin.logDebug(
                    "Login for " + profile.name() + " [" + profile.id() + "] handed to vanilla encryption setup"
                );
            } catch (Exception e) {
                plugin.getLogger().log(Level.SEVERE, "Failed to set login listener state for " + profile.name(), e);
            }
        }

        private void kick(String username, String message) {
            try {
                Component reason = Component.literal(
                    message.replaceAll("&([0-9a-fk-or])", "\u00a7$1")
                );
                this.connection.send(new ClientboundLoginDisconnectPacket(reason));
                this.connection.disconnect(reason);
            } catch (Exception e) {
                plugin.getLogger().log(Level.SEVERE, "Failed to kick " + username, e);
            }
        }

        private com.mojang.authlib.GameProfile firePlayerPreLoginEvents(
            ServerLoginPacketListenerImpl loginListener, com.mojang.authlib.GameProfile profile
        ) throws Exception {
            return (com.mojang.authlib.GameProfile) LoginHandler.this.callPlayerPreLoginEventsMethod.invoke(loginListener, profile);
        }

        private String getIp() {
            if (this.connection.getRemoteAddress() instanceof InetSocketAddress inet) {
                return inet.getAddress().getHostAddress();
            }
            return "";
        }

        /**
         * 判断是否丢弃客户端的聊天会话公钥更新包（ServerboundChatSessionUpdatePacket）。
         *
         * settings.profile-key-verify 关闭（默认）时一律丢弃，跳过原版对公钥签名的校验，
         * 效仿 Lophine 等分支"不校验公钥"的行为，避免外置登录（如 LittleSkin）玩家的
         * 密钥因非 Mojang 签发而被原版校验踢出（"Invalid signature for profile public key"）。
         * 开启后则先自行验签：签名合法（正版玩家）照常放行并保留安全聊天，
         * 仅丢弃验签失败的会话更新。无法取得档案或校验器时放行，交由原版处理。
         */
        private boolean shouldDropChatSession(ServerboundChatSessionUpdatePacket packet) {
            if (!isProfileKeyVerifyEnabled()) {
                return true;
            }
            try {
                SignatureValidator validator = server.services().profileKeySignatureValidator();
                if (validator == null) {
                    return false;
                }
                Object listener = this.connection.getPacketListener();
                if (!(listener instanceof ServerGamePacketListenerImpl gameListener) || gameListener.player == null) {
                    return false;
                }
                packet.chatSession().validate(gameListener.player.getGameProfile(), validator);
                return false;
            } catch (Exception e) {
                return true;
            }
        }

        private boolean isProfileKeyVerifyEnabled() {
            if (plugin.getCoreAPI() instanceof RSLBCore core) {
                PluginConfig config = core.getPluginConfig();
                return config != null && config.isProfileKeyVerify();
            }
            return false;
        }
    }

    private SessionKeyExchange readSessionKeyExchange(ServerLoginPacketListenerImpl loginListener) {
        try {
            return (SessionKeyExchange) this.sessionKeyExchangeField.get(loginListener);
        } catch (Exception e) {
            plugin.logDebug("Failed to read session key exchange: " + e.getMessage());
            return null;
        }
    }

    private void clearSessionKeyExchange(ServerLoginPacketListenerImpl loginListener) {
        try {
            this.sessionKeyExchangeField.set(loginListener, null);
        } catch (Exception ignored) {
        }
    }

    private static com.mojang.authlib.GameProfile toMojangProfile(com.rserene.chosen.server.profile.GameProfile profile) {
        com.google.common.collect.ImmutableMultimap.Builder<String, com.mojang.authlib.properties.Property> builder =
            com.google.common.collect.ImmutableMultimap.builder();
        Map<String, com.rserene.chosen.server.profile.Property> source = profile.getPropertyMap();
        if (source != null) {
            for (Map.Entry<String, com.rserene.chosen.server.profile.Property> entry : source.entrySet()) {
                com.rserene.chosen.server.profile.Property p = entry.getValue();
                if (p == null) {
                    continue;
                }
                if (p.getSignature() != null && !p.getSignature().isEmpty()) {
                    builder.put(entry.getKey(), new com.mojang.authlib.properties.Property(p.getName(), p.getValue(), p.getSignature()));
                } else {
                    builder.put(entry.getKey(), new com.mojang.authlib.properties.Property(p.getName(), p.getValue()));
                }
            }
        }
        return new com.mojang.authlib.GameProfile(profile.getId(), profile.getName(), new com.mojang.authlib.properties.PropertyMap(builder.build()));
    }
}
