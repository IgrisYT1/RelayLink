package io.relaylink;
import io.relaylink.mixin.LoginListenerAccessor;

import io.relaylink.compat.PlatformCompat;
import io.relaylink.config.RelayLinkData;
import io.relaylink.mixin.ConnectScreenAccessor;
import io.relaylink.protocol.BrandConfig;
import io.relaylink.protocol.HostGate;
import io.relaylink.protocol.HostGate.Decision;
import io.relaylink.protocol.auth.PasswordAuthGate;
import io.relaylink.protocol.auth.PasswordHandshake;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import net.fabricmc.fabric.api.networking.v1.ServerLoginConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerLoginNetworking;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import org.jspecify.annotations.Nullable;

/**
 * Host-side login gate enforcing RelayLink challenge-response proofs, optional password HMAC
 * authentication, capacity (up to 100), roles, bans, friend trust/block rules, invites, and rejoin recovery.
 */
public final class LoginGate {
    public static final Identifier CHALLENGE = Identifier.fromNamespaceAndPath(BrandConfig.MOD_ID, "challenge");
    public static final Identifier WAITING = Identifier.fromNamespaceAndPath(BrandConfig.MOD_ID, "waiting");

    private static final int KEEP_ALIVE_TICKS = 5 * 20;
    private static final int GIVE_UP_TICKS = 5 * 60 * 20;

    private static final Map<ServerLoginPacketListenerImpl, Knock> KNOCKS = new ConcurrentHashMap<>();

    private LoginGate() {}

    private static final class Knock {
        final HostGate gate;
        final String name;
        final String peerKey;
        final byte[] nonce = HostGate.newNonce();
        final @Nullable PasswordAuthGate passwordGate;
        final @Nullable byte[] passwordNonce;
        final CompletableFuture<Void> entry = new CompletableFuture<>();
        final AtomicInteger ticksWaiting = new AtomicInteger();
        volatile @Nullable CompletableFuture<Decision> request;

        Knock(HostGate gate, String name, String peerKey, @Nullable PasswordAuthGate passwordGate) {
            this.gate = gate;
            this.name = name;
            this.peerKey = peerKey;
            this.passwordGate = passwordGate;
            this.passwordNonce = passwordGate != null ? PasswordHandshake.newNonce() : null;
        }
    }

    public static void register() {
        ServerLoginConnectionEvents.QUERY_START.register((login, server, sender, synchronizer) -> {
            LoginListenerAccessor access = (LoginListenerAccessor) login;
            HostSession session = HostSession.current();
            if (access.relaylink$connection().isMemoryConnection()) {
                return;
            }
            if (session == null) {
                if (!server.isPublished()) {
                    synchronizer.waitFor(new CompletableFuture<>());
                    login.disconnect(refusal(Decision.WORLD_CLOSED));
                }
                return;
            }
            if (RelayLinkData.isSkinFixerEnabled()) {
                io.relaylink.util.SkinFixer.prefetchAsync(access.relaylink$name());
            }
            String peerKey = remotePeerKey(access);
            Knock knock = new Knock(session.gate, access.relaylink$name(), peerKey, session.passwordGate());
            KNOCKS.put(login, knock);
            synchronizer.waitFor(knock.entry);
            FriendlyByteBuf buf = PlatformCompat.createBuf();
            buf.writeVarInt(BrandConfig.LOGIN_PROTOCOL_VERSION);
            buf.writeByteArray(knock.nonce);
            boolean pwRequired = knock.passwordGate != null && knock.passwordNonce != null;
            buf.writeBoolean(pwRequired);
            if (pwRequired) {
                buf.writeByteArray(knock.passwordNonce);
            }
            buf.writeUtf(server.getServerVersion(), 64);
            buf.writeUtf(BrandConfig.MOD_VERSION, 64);
            sender.sendPacket(CHALLENGE, buf);
        });

        ServerLoginNetworking.registerGlobalReceiver(CHALLENGE, (server, login, understood, buf, synchronizer, sender) -> {
            if (!understood) {
                KNOCKS.remove(login);
                login.disconnect(Component.literal(
                        "You need " + BrandConfig.BRAND_NAME + " v" + BrandConfig.MOD_VERSION
                                + " for Minecraft " + server.getServerVersion() + " to join this world."));
                return;
            }
            final byte[] answer;
            final byte[] passwordAnswer;
            try {
                answer = buf.readByteArray(64);
                passwordAnswer = buf.isReadable() ? buf.readByteArray(64) : new byte[0];
            } catch (RuntimeException e) {
                KNOCKS.remove(login);
                login.disconnect(refusal(Decision.WRONG_ID));
                return;
            }
            server.execute(() -> answered(server, login, answer, passwordAnswer));
        });

        ServerLoginNetworking.registerGlobalReceiver(WAITING, (server, login, understood, buf, synchronizer, sender) -> {});

        ServerLoginConnectionEvents.DISCONNECT.register((login, server) -> {
            Knock knock = KNOCKS.remove(login);
            if (knock != null && knock.request != null) {
                knock.gate.cancel(knock.name, knock.request);
            }
        });
    }

    private static String remotePeerKey(LoginListenerAccessor access) {
        try {
            java.net.SocketAddress addr = access.relaylink$connection().getRemoteAddress();
            if (addr instanceof java.net.InetSocketAddress inet && inet.getAddress() != null) {
                return "ip:" + inet.getAddress().getHostAddress();
            }
            if (addr != null) {
                return "addr:" + addr;
            }
        } catch (Throwable ignored) {}
        return "name:" + access.relaylink$name().toLowerCase(Locale.ROOT);
    }

    private static void answered(
            MinecraftServer server, ServerLoginPacketListenerImpl login, byte[] answer, byte[] passwordAnswer) {
        Knock knock = KNOCKS.get(login);
        if (knock == null || knock.request != null) {
            return;
        }
        // Verify cracked-player password challenge before invoking HostGate approval/auto-accept.
        // Throttle by remote IP/address so rotating usernames cannot bypass the failure limit.
        if (knock.passwordGate != null && knock.passwordNonce != null && !knock.passwordGate.isDestroyed()) {
            String nameKey = "name:" + knock.name.toLowerCase(Locale.ROOT);
            if (!knock.passwordGate.canAttempt(knock.peerKey) || !knock.passwordGate.canAttempt(nameKey)) {
                KNOCKS.remove(login);
                login.disconnect(refusal(Decision.PASSWORD_RATE_LIMITED));
                return;
            }
            if (passwordAnswer.length == 0) {
                KNOCKS.remove(login);
                login.disconnect(refusal(Decision.PASSWORD_REQUIRED));
                return;
            }
            if (!knock.passwordGate.verify(knock.peerKey, knock.passwordNonce, passwordAnswer)) {
                knock.passwordGate.recordFailure(nameKey);
                KNOCKS.remove(login);
                login.disconnect(refusal(Decision.WRONG_PASSWORD));
                return;
            }
        }

        boolean nameOnline = server.getPlayerList().getPlayerByName(knock.name) != null;
        int onlineCount = server.getPlayerList().getPlayerCount();
        CompletableFuture<Decision> request = knock.gate.request(knock.name, knock.nonce, answer, nameOnline, onlineCount);
        knock.request = request;
        if (!request.isDone()) {
            sendWaiting(login);
            RelayLinkMod.onRequest(knock.name);
        }
        request.thenAccept(decision -> {
            KNOCKS.remove(login);
            if (decision == Decision.ALLOWED) {
                RelayLinkData.savePermissionsAsync();
                knock.entry.complete(null);
            } else {
                login.disconnect(refusal(decision));
            }
        });
    }

    public static void tick() {
        KNOCKS.forEach((login, knock) -> {
            if (knock.request == null) {
                return;
            }
            ((LoginListenerAccessor) login).relaylink$setTick(0);
            int waited = knock.ticksWaiting.incrementAndGet();
            if (waited >= GIVE_UP_TICKS) {
                KNOCKS.remove(login);
                knock.gate.cancel(knock.name, knock.request);
                login.disconnect(Component.translatable("relaylink.refused.no_answer"));
            } else if (waited % KEEP_ALIVE_TICKS == 0) {
                sendWaiting(login);
            }
        });
    }

    public static void clear() {
        KNOCKS.clear();
    }

    private static void sendWaiting(ServerLoginPacketListenerImpl login) {
        try {
            ServerLoginNetworking.getSender(login).sendPacket(WAITING, PlatformCompat.createBuf());
        } catch (RuntimeException ignored) {
            // Connection already closed.
        }
    }

    private static Component refusal(Decision decision) {
        return Component.translatable("relaylink.refused." + decision.name().toLowerCase(Locale.ROOT));
    }
}
