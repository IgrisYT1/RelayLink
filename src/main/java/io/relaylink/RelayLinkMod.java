package io.relaylink;

import static io.relaylink.compat.PlatformCompat.argument;
import static io.relaylink.compat.PlatformCompat.literal;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import io.relaylink.compat.PlatformCompat;
import io.relaylink.config.RelayLinkData;
import io.relaylink.protocol.BrandConfig;
import io.relaylink.protocol.FriendEntry;
import io.relaylink.protocol.Permission;
import io.relaylink.ui.BaseRelayScreen;
import io.relaylink.ui.RelayLinkScreen;
import io.relaylink.util.RelayLinkDoctor;
import io.relaylink.util.SkinFixer;
import io.relaylink.util.UuidFixer;
import java.util.Locale;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.SpriteIconButton;
import net.minecraft.client.gui.components.WidgetSprites;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Main client entrypoint for RelayLink (by IgrisGaming).
 */
public final class RelayLinkMod implements ClientModInitializer {
    public static final Logger LOGGER = LoggerFactory.getLogger(BrandConfig.BRAND_NAME);
    private static final SystemToast.SystemToastId REQUEST_TOAST = new SystemToast.SystemToastId(10_000L);
    private static final WidgetSprites BUTTON_SPRITES = new WidgetSprites(
            Identifier.fromNamespaceAndPath(BrandConfig.MOD_ID, "icon/relaylink"),
            Identifier.fromNamespaceAndPath(BrandConfig.MOD_ID, "icon/relaylink"),
            Identifier.fromNamespaceAndPath(BrandConfig.MOD_ID, "icon/relaylink_hover"));
    private static final WidgetSprites BUTTON_ALERT_SPRITES = new WidgetSprites(
            Identifier.fromNamespaceAndPath(BrandConfig.MOD_ID, "icon/relaylink_alert"),
            Identifier.fromNamespaceAndPath(BrandConfig.MOD_ID, "icon/relaylink_alert"),
            Identifier.fromNamespaceAndPath(BrandConfig.MOD_ID, "icon/relaylink_alert_hover"));

    private static boolean hostNextWorld;
    private static int lastMenuPending = -1;
    private static @Nullable Screen lastMenuScreen;
    private static @Nullable Button lastMenuButton;

    public static boolean isCrackedPasswordEnabled() {
        return RelayLinkData.isPasswordActive();
    }

    public static void setCrackedPasswordEnabled(boolean enabled) {
        RelayLinkData.setPasswordEnabled(enabled);
        HostSession session = HostSession.current();
        if (session != null) {
            session.refreshPasswordGate();
        }
    }

    public static String getCrackedPassword() {
        return RelayLinkData.password();
    }

    public static void setCrackedPassword(String password) {
        RelayLinkData.setPassword(password);
        HostSession session = HostSession.current();
        if (session != null) {
            session.refreshPasswordGate();
        }
    }

    public static boolean isFastP2pEnabled() {
        return RelayLinkData.isFastP2pEnabled();
    }

    public static void setFastP2pEnabled(boolean enabled) {
        RelayLinkData.setFastP2pEnabled(enabled);
    }

    @Override
    public void onInitializeClient() {
        LoginGate.register();
        Guest.register();

        Identifier late = Identifier.fromNamespaceAndPath(BrandConfig.MOD_ID, "late");
        ScreenEvents.AFTER_INIT.addPhaseOrdering(Event.DEFAULT_PHASE, late);
        ScreenEvents.AFTER_INIT.register(late, (client, screen, width, height) -> {
            if (screen instanceof TitleScreen || screen instanceof PauseScreen pause && pause.showsPauseMenu()) {
                Button iconBtn = createRelayLinkButton(client, screen, width, height);
                lastMenuScreen = screen;
                lastMenuButton = iconBtn;
                HostSession session = HostSession.current();
                lastMenuPending = session != null ? session.gate.pending().size() : 0;
                PlatformCompat.addScreenButton(screen, iconBtn);
            } else {
                lastMenuScreen = null;
                lastMenuButton = null;
                lastMenuPending = -1;
            }
            if (screen instanceof TitleScreen || screen instanceof RelayLinkScreen) {
                hostNextWorld = false;
            }
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> LoginGate.tick());
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            if (HostSession.current() != null) {
                HostSession.disconnectAllGuestsNow(server,
                        Component.literal("Host is offline — the host closed this world."));
            }
            HostSession.stop();
            LoginGate.clear();
        });
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            HostSession active = HostSession.current();
            if (active != null && !server.isSingleplayerOwner(handler.player.nameAndId())) {
                String playerName = handler.player.getGameProfile().name();
                RelayLinkData.recordFriendJoin(playerName);
                HostSession.syncFriendStatusForRole(playerName, active.permissions.roleOf(playerName));
                active.syncOpForJoin(handler.player);
            }
        });

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> Guest.onJoinedWorld());
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> Guest.onUnexpectedDisconnect());

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            HostSession session = HostSession.current();
            if (session != null) {
                session.tick();
            }
            // Live-update alert badge if a player knocks while PauseScreen/TitleScreen is already open.
            Screen currentScreen = PlatformCompat.getScreen(client);
            if (currentScreen != null && currentScreen == lastMenuScreen && lastMenuButton != null) {
                int pending = session != null ? session.gate.pending().size() : 0;
                if (pending != lastMenuPending) {
                    lastMenuPending = pending;
                    int bx = lastMenuButton.getX();
                    int by = lastMenuButton.getY();
                    Button replacement = createRelayLinkButton(client, currentScreen, currentScreen.width, currentScreen.height);
                    replacement.setX(bx);
                    replacement.setY(by);
                    PlatformCompat.replaceScreenButton(currentScreen, lastMenuButton, replacement);
                    lastMenuButton = replacement;
                }
            }
            Guest.tickAutoReconnect(client);
            if (hostNextWorld && client.hasSingleplayerServer() && client.player != null && currentScreen == null) {
                hostNextWorld = false;
                HostSession.start(client);
                PlatformCompat.setScreen(client, RelayLinkScreen.openTab(RelayLinkScreen.Tab.HOST));
            }
        });

        registerCommands();
    }

    private static Button createRelayLinkButton(Minecraft client, Screen screen, int width, int height) {
        HostSession session = HostSession.current();
        int pending = session != null ? session.gate.pending().size() : 0;
        int btnWidth = 20;
        int btnHeight = 20;
        int btnX = 6;
        int btnY = Math.max(6, height - 26);
        if (screen instanceof TitleScreen) {
            btnX = Math.min(width - btnWidth - 4, width / 2 + 104);
            btnY = Math.max(4, height / 4 + 48);
        }
        Component tooltip = pending > 0
                ? Component.literal(BrandConfig.BRAND_NAME + " (" + pending + " pending!)")
                        .withStyle(ChatFormatting.YELLOW)
                : Component.literal(BrandConfig.BRAND_NAME).withStyle(ChatFormatting.AQUA);
        Button iconBtn = SpriteIconButton.builder(
                        tooltip,
                        button -> PlatformCompat.setScreen(client, new RelayLinkScreen(screen)),
                        true)
                .sprite(pending > 0 ? BUTTON_ALERT_SPRITES : BUTTON_SPRITES, 16, 16)
                .withTootip()
                .size(btnWidth, btnHeight)
                .build();
        iconBtn.setX(btnX);
        iconBtn.setY(btnY);
        return iconBtn;
    }

    private void registerCommands() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> dispatcher.register(
                literal("relaylink")
                        .then(literal("accept").then(argument("name", StringArgumentType.word()).executes(c -> {
                            answer(StringArgumentType.getString(c, "name"), true);
                            return 1;
                        })))
                        .then(literal("deny").then(argument("name", StringArgumentType.word()).executes(c -> {
                            answer(StringArgumentType.getString(c, "name"), false);
                            return 1;
                        })))
                        .then(literal("trust").then(argument("name", StringArgumentType.word()).executes(c -> {
                            String name = StringArgumentType.getString(c, "name");
                            RelayLinkData.upsertFriend(name, FriendEntry.Status.TRUSTED);
                            HostSession.syncRoleForFriendStatus(name, FriendEntry.Status.TRUSTED, HostSession.current());
                            answer(name, true);
                            feedback("Trusted & accepted " + name);
                            return 1;
                        })))
                        .then(literal("kick").then(argument("name", StringArgumentType.word()).executes(c -> {
                            HostSession s = HostSession.current();
                            String name = StringArgumentType.getString(c, "name");
                            if (s != null) {
                                if (s.isOwner(name)) {
                                    feedback("You cannot kick the world owner.");
                                    return 0;
                                }
                                s.kick(name, "You were kicked from this world by the host.");
                                feedback("Kicked " + name);
                            }
                            return 1;
                        })))
                        .then(literal("ban").then(argument("name", StringArgumentType.word()).executes(c -> {
                            HostSession s = HostSession.current();
                            String name = StringArgumentType.getString(c, "name");
                            if (s != null) {
                                if (s.isOwner(name)) {
                                    feedback("You cannot ban the world owner.");
                                    return 0;
                                }
                                s.ban(name, "Banned by host");
                                feedback("Banned " + name);
                            }
                            return 1;
                        })))
                        .then(literal("unban").then(argument("name", StringArgumentType.word()).executes(c -> {
                            String name = StringArgumentType.getString(c, "name");
                            HostSession s = HostSession.current();
                            if (s != null) {
                                s.unban(name);
                            } else {
                                RelayLinkData.permissions().unban(name);
                                RelayLinkData.savePermissionsAsync();
                            }
                            feedback("Unbanned " + name);
                            return 1;
                        })))
                        .then(literal("cap").then(argument("players", IntegerArgumentType.integer(
                                BrandConfig.MIN_PLAYER_CAP, BrandConfig.MAX_PLAYER_CAP)).executes(c -> {
                            int cap = IntegerArgumentType.getInteger(c, "players");
                            HostSession s = HostSession.current();
                            if (s != null) {
                                s.applyPlayerCap(cap);
                            } else {
                                RelayLinkData.permissions().setMaxPlayers(cap);
                                RelayLinkData.savePermissionsAsync();
                            }
                            feedback("Player capacity set to " + cap);
                            return 1;
                        })))
                        .then(literal("role")
                                .then(argument("name", StringArgumentType.word())
                                        .then(argument("role", StringArgumentType.word()).executes(c -> {
                                            String name = StringArgumentType.getString(c, "name");
                                            String rawRole = StringArgumentType.getString(c, "role");
                                            Permission.Role role = Permission.Role.parseOptional(rawRole);
                                            if (role == null || role == Permission.Role.OWNER) {
                                                feedback("Unknown role '" + rawRole + "'. Use: guest, member, trusted, mod, cohost, or banned.");
                                                return 0;
                                            }
                                            HostSession s = HostSession.current();
                                            if (s != null) {
                                                if (s.isOwner(name)) {
                                                    feedback("Cannot change the world owner's role.");
                                                    return 0;
                                                }
                                                s.setPlayerRole(name, role);
                                            } else {
                                                RelayLinkData.permissions().setRole(name, role);
                                                HostSession.syncFriendStatusForRole(name, role);
                                                RelayLinkData.savePermissionsAsync();
                                            }
                                            feedback("Set " + name + " role to " + role.displayName());
                                            return 1;
                                        }))))
                        .then(literal("op").then(argument("name", StringArgumentType.word()).executes(c -> {
                            HostSession s = HostSession.current();
                            String name = StringArgumentType.getString(c, "name");
                            if (s == null) {
                                feedback("Start hosting first to manage OP.");
                                return 0;
                            }
                            if (s.isOwner(name)) {
                                feedback(name + " is already the world owner.");
                                return 0;
                            }
                            if (!s.isPlayerOnline(name)) {
                                feedback(name + " must be online to grant OP (or set their role to Co-Host).");
                                return 0;
                            }
                            s.grantOp(name, true);
                            feedback("Granted OP to " + name);
                            return 1;
                        })))
                        .then(literal("deop").then(argument("name", StringArgumentType.word()).executes(c -> {
                            HostSession s = HostSession.current();
                            String name = StringArgumentType.getString(c, "name");
                            if (s == null) {
                                feedback("Start hosting first to manage OP.");
                                return 0;
                            }
                            if (s.isOwner(name)) {
                                feedback("Cannot remove OP from the world owner.");
                                return 0;
                            }
                            if (!s.isPlayerOnline(name)) {
                                feedback(name + " must be online to revoke OP.");
                                return 0;
                            }
                            s.revokeOp(name, true);
                            feedback("Revoked OP from " + name);
                            return 1;
                        })))
                        .then(literal("password")
                                .then(literal("on").executes(c -> {
                                    if (RelayLinkData.password().isEmpty()) {
                                        feedback("Set a password first: /relaylink password set <password>");
                                        return 0;
                                    }
                                    setCrackedPasswordEnabled(true);
                                    feedback("Password protection: ON");
                                    return 1;
                                }))
                                .then(literal("off").executes(c -> {
                                    setCrackedPasswordEnabled(false);
                                    feedback("Password protection: OFF");
                                    return 1;
                                }))
                                .then(literal("clear").executes(c -> {
                                    setCrackedPassword("");
                                    feedback("Password cleared and protection turned OFF.");
                                    return 1;
                                }))
                                .then(literal("status").executes(c -> {
                                    String state = isCrackedPasswordEnabled() ? "ON" : "OFF";
                                    String setInfo = getCrackedPassword().isEmpty() ? " (not set)" : " (password set)";
                                    feedback("Guest password protection: " + state + setInfo);
                                    return 1;
                                }))
                                .then(literal("set").then(argument("password", StringArgumentType.greedyString()).executes(c -> {
                                    String pw = StringArgumentType.getString(c, "password").trim();
                                    if (pw.isEmpty()) {
                                        feedback("Password cannot be empty.");
                                        return 0;
                                    }
                                    setCrackedPassword(pw);
                                    setCrackedPasswordEnabled(true);
                                    feedback("Guest password updated and turned ON.");
                                    return 1;
                                }))))
                        .then(literal("doctor").executes(c -> {
                            feedback("Running diagnostics...");
                            RelayLinkDoctor.runReportAsync().thenAccept(report -> {
                                for (String line : report.split("\n")) {
                                    if (!line.isBlank()) {
                                        feedback(line);
                                    }
                                }
                            });
                            return 1;
                        }))
                        .then(literal("route").executes(c -> {
                            HostSession s = HostSession.current();
                            if (s != null) {
                                String perf = String.format(Locale.ROOT, "%.1f TPS (%.1fms)",
                                        s.serverTps(), s.serverMspt());
                                feedback("Host: " + s.directRouteSummary()
                                        + " | " + perf
                                        + " | Cloud: " + (s.cloudDomain() != null ? "Online" : s.linkStatus().name()));
                            } else {
                                String route = Guest.lastRouteSummary();
                                feedback(route.isEmpty()
                                        ? "Not connected via a RelayLink invite yet."
                                        : "Active/last route: " + route);
                            }
                            return 1;
                        }))
                        .then(literal("uuid").then(argument("name", StringArgumentType.word()).executes(c -> {
                            String name = StringArgumentType.getString(c, "name");
                            UuidFixer.resolveAsync(name).thenAccept(uuid ->
                                    feedback("UUID for " + name + ": " + uuid));
                            return 1;
                        })))
                        .then(literal("skin")
                                .then(literal("set")
                                        .then(argument("player", StringArgumentType.word())
                                                .then(argument("mojangName", StringArgumentType.word()).executes(c -> {
                                                    String player = StringArgumentType.getString(c, "player");
                                                    String mojangName = StringArgumentType.getString(c, "mojangName");
                                                    if (!SkinFixer.setOverride(player, mojangName)) {
                                                        feedback("Invalid Minecraft username(s). Use 1-16 letters, numbers, or underscores.");
                                                        return 0;
                                                    }
                                                    feedback("Mapped " + player + "'s skin to " + mojangName + ". Rejoin to see it live!");
                                                    return 1;
                                                }))))
                                .then(literal("clear")
                                        .then(argument("player", StringArgumentType.word()).executes(c -> {
                                            String player = StringArgumentType.getString(c, "player");
                                            if (SkinFixer.clearOverride(player)) {
                                                feedback("Cleared skin override for " + player + ". Rejoin to apply.");
                                                return 1;
                                            }
                                            feedback("No skin override was set for " + player + ".");
                                            return 0;
                                        })))
                                .then(literal("list").executes(c -> {
                                    var overrides = SkinFixer.allOverrides();
                                    if (overrides.isEmpty()) {
                                        feedback("No custom skin overrides configured.");
                                    } else {
                                        feedback("Skin overrides (" + overrides.size() + "):");
                                        overrides.forEach((player, mojangName) ->
                                                feedback("  " + player + " -> " + mojangName));
                                    }
                                    return 1;
                                })))
                        .then(literal("clearcache").executes(c -> {
                            int uuids = UuidFixer.clearCache();
                            int skins = SkinFixer.clearCache();
                            feedback("Cleared " + uuids + " UUID and " + skins + " skin cache entries.");
                            return 1;
                        }))
                        .then(literal("stop").executes(c -> {
                            HostSession.stopHosting();
                            feedback("Stopped hosting.");
                            return 1;
                        }))
                        .then(literal("reconnect").executes(c -> {
                            Minecraft mc = Minecraft.getInstance();
                            mc.execute(() -> Guest.rejoinLast(mc, PlatformCompat.getScreen(mc)));
                            return 1;
                        }))));
    }

    public static void hostNextWorld() {
        hostNextWorld = true;
    }

    public static void answer(String name, boolean accept) {
        HostSession session = HostSession.current();
        if (session == null) {
            return;
        }
        if (accept) {
            session.gate.accept(name);
        } else {
            session.gate.deny(name);
        }
    }

    static void onRequest(String name) {
        Minecraft client = Minecraft.getInstance();
        client.execute(() -> {
            Component text = Component.translatable("relaylink.request.chat", name);
            MutableComponent message = Component.literal("[RelayLink] ").withStyle(ChatFormatting.AQUA)
                    .append(text.copy().withStyle(ChatFormatting.WHITE))
                    .append(" ").append(chatButton("accept", name, ChatFormatting.GREEN))
                    .append(" ").append(chatButton("trust", name, ChatFormatting.AQUA))
                    .append(" ").append(chatButton("deny", name, ChatFormatting.RED))
                    .append(" ").append(chatButton("ban", name, ChatFormatting.DARK_RED));
            PlatformCompat.addChatMessage(client, message);
            PlatformCompat.showToast(client, REQUEST_TOAST,
                    Component.literal(BrandConfig.BRAND_NAME),
                    Component.translatable("relaylink.request.toast", name));
            BaseRelayScreen.playNotificationSound(client);
        });
    }

    private static Component chatButton(String action, String name, ChatFormatting color) {
        return Component.literal("[" + action.substring(0, 1).toUpperCase() + action.substring(1) + "]")
                .withStyle(style -> style.withColor(color).withBold(true)
                        .withClickEvent(new ClickEvent.RunCommand("/relaylink " + action + " " + name)));
    }

    private static void feedback(String msg) {
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> PlatformCompat.addChatMessage(mc,
                Component.literal("[RelayLink] ").withStyle(ChatFormatting.AQUA)
                        .append(Component.literal(msg).withStyle(ChatFormatting.WHITE))));
    }
}
