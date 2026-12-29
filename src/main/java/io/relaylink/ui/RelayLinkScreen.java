package io.relaylink.ui;

import io.relaylink.Guest;
import io.relaylink.HostSession;
import io.relaylink.RelayLinkMod;
import io.relaylink.config.RelayLinkData;
import io.relaylink.protocol.BrandConfig;
import io.relaylink.protocol.FriendEntry;
import io.relaylink.protocol.HostPermissions;
import io.relaylink.protocol.InviteCode;
import io.relaylink.protocol.InviteRecord;
import io.relaylink.protocol.Permission;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.storage.LevelStorageException;
import net.minecraft.world.level.storage.LevelSummary;
import org.jspecify.annotations.Nullable;

/**
 * Custom branded RelayLink control center featuring 5 tabs:
 * Host, Invites, Join, Friends, and Settings (up to 100 players).
 * Connects via built-in free cloud relay (e4mc) and/or Direct / LAN.
 */
public final class RelayLinkScreen extends BaseRelayScreen {
    public enum Tab { HOST, INVITES, JOIN, FRIENDS, PERMS }

    private static final int COLOR_BG_DIM = 0x99050B16;
    private static final int COLOR_PANEL = 0xE60F172A;
    private static final int COLOR_PANEL_BORDER = 0xFF334155;
    private static final int COLOR_ACCENT = 0xFF38BDF8;
    private static final int COLOR_BADGE_BG = 0xFF1E293B;

    private static final int ROW = 22;
    private static final int PANEL_MAX_WIDTH = 440;
    private static final int COPIED_TICKS = 40;

    private static final int[] USE_PRESETS = {1, 5, 10, 25, 0};
    private static final long[] TTL_PRESETS_MS = {0L, 15 * 60_000L, 60 * 60_000L, 24 * 60 * 60_000L};
    private static final String[] TTL_LABELS = {"Never", "15m", "1h", "24h"};
    private static final int[] COMPRESSION_PRESETS = {128, 256, 512, 1024, -1};
    private static final String[] GAMEMODE_PRESETS = {"SURVIVAL", "CREATIVE", "ADVENTURE", "SPECTATOR"};

    private static Tab lastTab = Tab.HOST;

    private final @Nullable Screen parent;

    private Tab tab = lastTab;
    private int page;
    private int settingsPage;
    private int copiedTicks;
    private String typedId = "";
    private String typedFriend = "";
    private String typedPassword = RelayLinkMod.getCrackedPassword();
    private String typedJoinPassword = Guest.joinPassword();
    private boolean showPassword;
    private boolean showPasswordError;
    private boolean preferDirect = true;
    private boolean showIdError;
    private boolean hostFailed;
    private int usePresetIndex;
    private int ttlPresetIndex;
    private Permission.Role inviteRole = Permission.Role.MEMBER;
    private @Nullable CompletableFuture<List<LevelSummary>> worlds;
    private long lastStateHash;

    private int panelLeft;
    private int panelTop;
    private int panelWidth;
    private int panelHeight;
    private int y;

    public RelayLinkScreen(@Nullable Screen parent) {
        super(Component.literal(BrandConfig.BRAND_NAME));
        this.parent = parent;
    }

    public static RelayLinkScreen openTab(Tab target) {
        lastTab = target;
        return new RelayLinkScreen(null);
    }

    @Override
    protected void init() {
        panelWidth = Math.min(PANEL_MAX_WIDTH, width - 16);
        panelHeight = Math.min(286, height - 12);
        panelLeft = (width - panelWidth) / 2;
        panelTop = Math.max(6, (height - panelHeight) / 2);

        lastStateHash = computeStateHash();

        int count = Tab.values().length;
        int gap = 4;
        int tabWidth = (panelWidth - 20 - gap * (count - 1)) / count;
        int tx = panelLeft + 10;
        int tabY = panelTop + 30;
        HostSession session = HostSession.current();
        for (Tab t : Tab.values()) {
            String label = tabLabel(t);
            if (t == Tab.JOIN && session != null && !session.gate.pending().isEmpty()) {
                label += " (" + session.gate.pending().size() + ")";
            }
            Component text = t == tab
                    ? Component.literal(label).withStyle(ChatFormatting.AQUA, ChatFormatting.BOLD)
                    : Component.literal(label).withStyle(ChatFormatting.GRAY);
            addRenderableWidget(Button.builder(text, b -> switchTab(t))
                    .bounds(tx, tabY, tabWidth, 18).build());
            tx += tabWidth + gap;
        }

        y = panelTop + 56;
        switch (tab) {
            case HOST -> initHostTab();
            case INVITES -> initInvitesTab();
            case JOIN -> initJoinTab();
            case FRIENDS -> initFriendsTab();
            case PERMS -> initPermsTab();
        }

        addRenderableWidget(Button.builder(CommonComponents.GUI_BACK, b -> onClose())
                .bounds(width / 2 - 70, panelTop + panelHeight - 24, 140, 18).build());
    }

    @Override
    protected void drawPanel(Canvas canvas) {
        canvas.fill(0, 0, width, height, COLOR_BG_DIM);
        canvas.fill(panelLeft, panelTop, panelLeft + panelWidth, panelTop + panelHeight, COLOR_PANEL);
        canvas.fill(panelLeft, panelTop, panelLeft + panelWidth, panelTop + 2, COLOR_ACCENT);
        canvas.outline(panelLeft, panelTop, panelWidth, panelHeight, COLOR_PANEL_BORDER);

        canvas.text(font, Component.literal(BrandConfig.BRAND_NAME).withStyle(ChatFormatting.BOLD, ChatFormatting.AQUA),
                panelLeft + 12, panelTop + 11, 0xFFFFFFFF);
        HostSession session = HostSession.current();
        String badge;
        int badgeColor;
        if (session != null) {
            HostSession.LinkStatus st = session.linkStatus();
            badge = switch (st) {
                case CLOUD_ONLINE -> "CLOUD " + session.onlinePlayerCount() + "/" + session.maxPlayers();
                case DIRECT_ONLY -> "DIRECT " + session.onlinePlayerCount() + "/" + session.maxPlayers();
                case CONNECTING -> "CONNECTING...";
                case OFFLINE -> "OFFLINE (LAN OK)";
            };
            badgeColor = switch (st) {
                case CLOUD_ONLINE -> 0xFF34D399;
                case DIRECT_ONLY -> 0xFF38BDF8;
                case CONNECTING -> 0xFFFBBF24;
                case OFFLINE -> 0xFFF87171;
            };
        } else {
            badge = "CAP " + RelayLinkData.permissions().maxPlayers() + " | CLOUD";
            badgeColor = 0xFF94A3B8;
        }
        int bw = font.width(badge) + 10;
        int bx = panelLeft + panelWidth - bw - 10;
        if (panelLeft + 68 + font.width("v" + BrandConfig.MOD_VERSION + " • " + BrandConfig.OWNER_NAME) + 8 < bx) {
            canvas.text(font, Component.literal("v" + BrandConfig.MOD_VERSION + " • " + BrandConfig.OWNER_NAME)
                            .withStyle(ChatFormatting.DARK_GRAY),
                    panelLeft + 68, panelTop + 11, 0xFFFFFFFF);
        }
        canvas.fill(bx, panelTop + 8, bx + bw, panelTop + 22, COLOR_BADGE_BG);
        canvas.text(font, badge, bx + 5, panelTop + 11, badgeColor);
    }

    // ---- TAB 1: HOST ----

    private void initHostTab() {
        HostSession session = HostSession.current();
        HostPermissions perms = RelayLinkData.permissions();

        if (session != null) {
            wrappedText(Component.translatable("relaylink.host.hosting", session.worldName()).withStyle(ChatFormatting.GREEN));
            String cloudInfo = session.cloudDomain() != null
                    ? "Cloud OK"
                    : session.linkStatus() == HostSession.LinkStatus.CONNECTING
                    ? "Cloud..."
                    : "LAN/Direct";
            String perf = String.format(java.util.Locale.ROOT, "%.1f TPS (%.1fms)",
                    session.serverTps(), session.serverMspt());
            wrappedText(Component.literal(session.onlinePlayerCount() + "/" + session.maxPlayers()
                    + " | " + perf + " | " + cloudInfo + " | " + session.directRouteSummary()).withStyle(ChatFormatting.GRAY));

            String code = session.primaryInviteEncoded();
            wrappedText(Component.literal(font.plainSubstrByWidth(code, panelWidth - 40)).withStyle(ChatFormatting.AQUA));

            int bw = Math.min(110, (panelWidth - 40) / 3);
            int sx = width / 2 - (bw * 3 + 8) / 2;
            addRenderableWidget(Button.builder(
                            Component.translatable(copiedTicks > 0 ? "relaylink.copied" : "Copy Invite"),
                            b -> copy(session.buildInviteCode(session.gate.primaryInvite())
                                    .formatShareMessage(session.worldName(), session.hostName(),
                                            perms.defaultInviteRole().displayName())))
                    .bounds(sx, y, bw, 20).build());
            addRenderableWidget(Button.builder(Component.literal("Manage Invites"), b -> switchTab(Tab.INVITES))
                    .bounds(sx + bw + 4, y, bw, 20).build());
            addRenderableWidget(Button.builder(Component.translatable("relaylink.host.stop").withStyle(ChatFormatting.RED), b -> {
                HostSession.stopHosting();
                rebuildWidgets();
            }).bounds(sx + (bw + 4) * 2, y, bw, 20).build());
            y += ROW + 2;

            if (session.linkStatus() == HostSession.LinkStatus.OFFLINE) {
                wrappedText(Component.literal("Cloud relay unreachable — Direct/LAN active. Retrying...").withStyle(ChatFormatting.YELLOW));
            }
            addRenderableWidget(Button.builder(
                            Component.literal("Mode: " + perms.connectionMode().displayName()),
                            b -> {
                                perms.setConnectionMode(perms.connectionMode().next());
                                RelayLinkData.savePermissionsAsync();
                                rebuildWidgets();
                            })
                    .bounds(width / 2 - 120, y, 240, 18).build());
            y += ROW;

            // Password toggle + masked input + Show/Hide + Set
            int pwRowLeft = panelLeft + 16;
            int pwToggleW = 88;
            int pwEyeW = 42;
            int pwSetW = 40;
            int pwBoxW = Math.max(80, panelWidth - 32 - pwToggleW - pwEyeW - pwSetW - 12);
            boolean pwOn = RelayLinkMod.isCrackedPasswordEnabled();
            addRenderableWidget(Button.builder(
                            Component.literal("Pass: ")
                                    .append(Component.literal(pwOn ? "ON" : "OFF")
                                            .withStyle(pwOn ? ChatFormatting.GREEN : ChatFormatting.RED)),
                            b -> {
                                if (!pwOn && RelayLinkMod.getCrackedPassword().isEmpty()) {
                                    showPasswordError = true;
                                    showPassword = true;
                                } else {
                                    showPasswordError = false;
                                    RelayLinkMod.setCrackedPasswordEnabled(!pwOn);
                                }
                                rebuildWidgets();
                            })
                    .bounds(pwRowLeft, y, pwToggleW, 18).build());

            EditBox pwBox = new EditBox(font, pwRowLeft + pwToggleW + 4, y, pwBoxW, 18, Component.literal("Guest Password"));
            pwBox.setMaxLength(128);
            pwBox.setEditable(showPassword);
            pwBox.setHint(Component.literal(showPassword ? "Set guest password..."
                    : (typedPassword.isEmpty() ? "Click Show to type..." : "Hidden (click Show)"))
                    .withStyle(ChatFormatting.DARK_GRAY));
            pwBox.setValue(showPassword ? typedPassword : maskText(typedPassword));
            if (showPassword) {
                pwBox.setResponder(v -> typedPassword = v);
            }
            addRenderableWidget(pwBox);

            addRenderableWidget(Button.builder(Component.literal(showPassword ? "Hide" : "Show"), b -> {
                showPassword = !showPassword;
                rebuildWidgets();
            }).bounds(pwRowLeft + pwToggleW + 4 + pwBoxW + 4, y, pwEyeW, 18).build());

            addRenderableWidget(Button.builder(
                            Component.literal("Set").withStyle(ChatFormatting.AQUA),
                            b -> {
                                String clean = typedPassword.trim();
                                if (clean.isEmpty()) {
                                    showPasswordError = true;
                                } else {
                                    showPasswordError = false;
                                    typedPassword = clean;
                                    RelayLinkMod.setCrackedPassword(clean);
                                    RelayLinkMod.setCrackedPasswordEnabled(true);
                                }
                                rebuildWidgets();
                            })
                    .bounds(pwRowLeft + pwToggleW + 4 + pwBoxW + 4 + pwEyeW + 4, y, pwSetW, 18).build());
            y += ROW;

            if (showPasswordError) {
                wrappedText(Component.literal("Enter a non-empty password before turning protection ON.")
                        .withStyle(ChatFormatting.RED));
            } else {
                wrappedText(Component.literal("⚠ Account checks are disabled while hosting. Only approve trusted players.")
                        .withStyle(ChatFormatting.DARK_GRAY));
            }
            return;
        }

        if (inFriendsWorld()) {
            wrappedText(Component.translatable("relaylink.guest_in_world").withStyle(ChatFormatting.YELLOW));
            return;
        }

        if (minecraft.hasSingleplayerServer()) {
            if (hostFailed || minecraft.getSingleplayerServer().isPublished()) {
                wrappedText(Component.translatable("relaylink.host.already_lan").withStyle(ChatFormatting.YELLOW));
                return;
            }
            wrappedText(Component.translatable("relaylink.host.this_help"));
            wideButton(Component.literal("Mode: " + perms.connectionMode().displayName()), b -> {
                perms.setConnectionMode(perms.connectionMode().next());
                RelayLinkData.savePermissionsAsync();
                rebuildWidgets();
            });
            wideButton(Component.translatable("relaylink.host.this").withStyle(ChatFormatting.AQUA), b -> {
                hostFailed = !HostSession.start(minecraft);
                rebuildWidgets();
            });
            return;
        }

        if (worlds == null) {
            worlds = loadWorlds();
        }
        if (!worlds.isDone()) {
            wrappedText(Component.translatable("relaylink.host.loading"));
            return;
        }
        List<LevelSummary> list = worlds.join();
        wrappedText(Component.translatable(list.isEmpty() ? "relaylink.host.no_worlds" : "relaylink.host.pick"));
        wideButton(Component.translatable("relaylink.host.create"), b -> {
            CreateWorldScreen.openFresh(minecraft, () -> io.relaylink.compat.PlatformCompat.setScreen(minecraft, this));
            RelayLinkMod.hostNextWorld();
        });
        int perPage = rowsLeft();
        int from = firstOnPage(list.size(), perPage);
        for (LevelSummary world : list.subList(from, Math.min(list.size(), from + perPage))) {
            String name = font.plainSubstrByWidth(world.getLevelName(), panelWidth - 130);
            row(Component.literal(name), null, null, Component.translatable("relaylink.host.start"), () -> {
                RelayLinkMod.hostNextWorld();
                minecraft.createWorldOpenFlows().openWorld(world.getLevelId(), () -> io.relaylink.compat.PlatformCompat.setScreen(minecraft, this));
            });
        }
    }

    // ---- TAB 2: INVITES ----

    private void initInvitesTab() {
        HostSession session = HostSession.current();
        if (session == null) {
            wrappedText(Component.literal("Host a world first to create custom single-use, multi-use, expiring, or friend-locked invites.")
                    .withStyle(ChatFormatting.GRAY));
            return;
        }

        int bx = panelLeft + 16;
        int avail = panelWidth - 32 - 12;
        int w1 = Math.max(66, avail * 22 / 100);
        int w2 = Math.max(66, avail * 22 / 100);
        int w3 = Math.max(76, avail * 25 / 100);
        int w4 = avail - w1 - w2 - w3;
        int uses = USE_PRESETS[usePresetIndex];
        String usesLabel = uses == 0 ? "Uses: ∞" : "Uses: " + uses;
        addRenderableWidget(Button.builder(Component.literal(usesLabel), b -> {
            usePresetIndex = (usePresetIndex + 1) % USE_PRESETS.length;
            rebuildWidgets();
        }).bounds(bx, y, w1, 18).build());

        addRenderableWidget(Button.builder(Component.literal("TTL: " + TTL_LABELS[ttlPresetIndex]), b -> {
            ttlPresetIndex = (ttlPresetIndex + 1) % TTL_PRESETS_MS.length;
            rebuildWidgets();
        }).bounds(bx + w1 + 4, y, w2, 18).build());

        addRenderableWidget(Button.builder(Component.literal("Role: " + inviteRole.displayName()), b -> {
            inviteRole = inviteRole.nextAssignable();
            rebuildWidgets();
        }).bounds(bx + w1 + w2 + 8, y, w3, 18).build());

        addRenderableWidget(Button.builder(Component.literal("+ Create & Copy").withStyle(ChatFormatting.GREEN), b -> {
            String label = uses == 1 ? "Single" : (uses == 0 ? "Open" : uses + "-use");
            InviteRecord rec = session.invites.create(
                    label, session.hostName(), uses, TTL_PRESETS_MS[ttlPresetIndex], inviteRole, "");
            copy(session.buildInviteCode(rec).formatShareMessage(session.worldName(), session.hostName(), inviteRole.displayName()));
            rebuildWidgets();
        }).bounds(bx + w1 + w2 + w3 + 12, y, w4, 18).build());
        y += ROW + 2;

        List<InviteRecord> active = session.invites.active();
        long now = System.currentTimeMillis();
        addRenderableWidget(new StringWidget(panelLeft + 16, y + 3, 160, 12,
                Component.literal("Active Invites (" + active.size() + ")").withStyle(ChatFormatting.AQUA), font));
        addRenderableWidget(Button.builder(Component.literal("Rotate Primary"), b -> {
            session.gate.renew();
            rebuildWidgets();
        }).bounds(panelLeft + panelWidth - 196, y, 92, 16).build());
        addRenderableWidget(Button.builder(Component.literal("Revoke All").withStyle(ChatFormatting.RED), b -> {
            session.invites.revokeAll();
            rebuildWidgets();
        }).bounds(panelLeft + panelWidth - 100, y, 84, 16).build());
        y += 20;

        int perPage = rowsLeft();
        int from = firstOnPage(active.size(), perPage);
        for (InviteRecord rec : active.subList(from, Math.min(active.size(), from + perPage))) {
            String target = rec.targetFriend.isEmpty() ? "" : " @" + rec.targetFriend;
            String info = rec.id + " | " + rec.usesSummary() + " | " + rec.expirySummary(now)
                    + " | " + rec.grantedRole.displayName() + target;
            row(Component.literal(font.plainSubstrByWidth(info, Math.max(60, panelWidth - 165))),
                    Component.literal("Copy"), () -> copy(session.buildInviteCode(rec).encode()),
                    Component.translatable("relaylink.revoke"), () -> {
                        session.invites.revoke(rec.id);
                        rebuildWidgets();
                    });
        }
    }

    // ---- TAB 3: JOIN ----

    private void initJoinTab() {
        HostSession session = HostSession.current();
        if (session != null) {
            List<String> names = session.gate.pending();
            wrappedText(Component.translatable(names.isEmpty() ? "relaylink.request.none" : "relaylink.request.list"));
            int perPage = rowsLeft();
            int from = firstOnPage(names.size(), perPage);
            for (String name : names.subList(from, Math.min(names.size(), from + perPage))) {
                int rx = panelLeft + panelWidth - 246;
                int maxNameW = Math.max(40, rx - (panelLeft + 20));
                addRenderableWidget(new StringWidget(panelLeft + 16, y + 5, maxNameW, 12,
                        Component.literal(font.plainSubstrByWidth(name, maxNameW)).withStyle(ChatFormatting.WHITE), font));
                addRenderableWidget(Button.builder(Component.translatable("relaylink.accept").withStyle(ChatFormatting.GREEN), b -> {
                    RelayLinkMod.answer(name, true);
                    rebuildWidgets();
                }).bounds(rx, y, 56, 18).build());
                addRenderableWidget(Button.builder(Component.translatable("relaylink.trust").withStyle(ChatFormatting.AQUA), b -> {
                    RelayLinkData.upsertFriend(name, FriendEntry.Status.TRUSTED);
                    RelayLinkMod.answer(name, true);
                    rebuildWidgets();
                }).bounds(rx + 60, y, 56, 18).build());
                addRenderableWidget(Button.builder(Component.translatable("relaylink.deny").withStyle(ChatFormatting.RED), b -> {
                    RelayLinkMod.answer(name, false);
                    rebuildWidgets();
                }).bounds(rx + 120, y, 56, 18).build());
                addRenderableWidget(Button.builder(Component.literal("Ban").withStyle(ChatFormatting.DARK_RED), b -> {
                    session.ban(name, "Banned by host");
                    rebuildWidgets();
                }).bounds(rx + 180, y, 50, 18).build());
                y += ROW;
            }
            return;
        }

        if (minecraft.level != null) {
            wrappedText(Component.translatable("relaylink.join.in_world").withStyle(ChatFormatting.YELLOW));
            String route = Guest.lastRouteSummary();
            if (!route.isEmpty()) {
                wrappedText(Component.literal("Active route: " + route).withStyle(ChatFormatting.AQUA));
            }
            return;
        }

        wrappedText(Component.translatable("relaylink.join.help"));
        EditBox box = new EditBox(font, panelLeft + 16, y, panelWidth - 96, 18, Component.literal("Invite Code"));
        box.setMaxLength(1000);
        box.setHint(Component.translatable("relaylink.join.hint").withStyle(ChatFormatting.DARK_GRAY));
        box.setValue(typedId);
        box.setResponder(v -> typedId = v);
        addRenderableWidget(box);
        addRenderableWidget(Button.builder(Component.translatable("relaylink.join.paste"), b -> {
            String clip = minecraft.keyboardHandler.getClipboard();
            typedId = InviteCode.decode(clip).map(InviteCode::encode).orElse(clip);
            showIdError = false;
            rebuildWidgets();
        }).bounds(panelLeft + panelWidth - 76, y, 60, 18).build());
        y += ROW + 2;

        // Optional password box for joining password-protected hosts (masked with Show/Hide)
        int jpwEyeW = 42;
        int jpwBoxW = panelWidth - 32 - jpwEyeW - 4;
        EditBox joinPwBox = new EditBox(font, panelLeft + 16, y, jpwBoxW, 18, Component.literal("Join Password"));
        joinPwBox.setMaxLength(128);
        joinPwBox.setEditable(showPassword);
        joinPwBox.setHint(Component.literal(showPassword ? "Host password (optional)..."
                : (typedJoinPassword.isEmpty() ? "Password (click Show to type)" : "Hidden (click Show)"))
                .withStyle(ChatFormatting.DARK_GRAY));
        joinPwBox.setValue(showPassword ? typedJoinPassword : maskText(typedJoinPassword));
        if (showPassword) {
            joinPwBox.setResponder(v -> {
                typedJoinPassword = v;
                Guest.setJoinPassword(v);
            });
        }
        addRenderableWidget(joinPwBox);
        addRenderableWidget(Button.builder(Component.literal(showPassword ? "Hide" : "Show"), b -> {
            showPassword = !showPassword;
            rebuildWidgets();
        }).bounds(panelLeft + 16 + jpwBoxW + 4, y, jpwEyeW, 18).build());
        y += ROW + 2;

        addRenderableWidget(Button.builder(
                        Component.literal("Route: " + (preferDirect ? "Lowest Ping" : "Cloud Only")),
                        b -> {
                            preferDirect = !preferDirect;
                            rebuildWidgets();
                        })
                .bounds(width / 2 - 134, y, 130, 18).build());
        addRenderableWidget(Button.builder(Component.translatable("relaylink.join.send").withStyle(ChatFormatting.GREEN), b -> {
            Optional<InviteCode> parsed = InviteCode.decode(typedId);
            if (parsed.isPresent()) {
                typedId = "";
                showIdError = false;
                Guest.setJoinPassword(typedJoinPassword);
                Guest.join(minecraft, this, parsed.get(), preferDirect);
            } else {
                showIdError = true;
                rebuildWidgets();
            }
        }).bounds(width / 2 + 4, y, 130, 18).build());
        y += ROW + 2;

        if (showIdError) {
            wrappedText(Component.translatable("relaylink.join.bad_id").withStyle(ChatFormatting.RED));
        }

        RelayLinkData.LastWorld last = RelayLinkData.lastWorld();
        if (last != null) {
            y += 6;
            wrappedText(Component.literal("Last world: " + last.label()).withStyle(ChatFormatting.GRAY));
            wideButton(Component.translatable("relaylink.join.rejoin").withStyle(ChatFormatting.AQUA),
                    b -> {
                        Guest.setJoinPassword(typedJoinPassword);
                        Guest.rejoinLast(minecraft, this);
                    });
        }
    }

    // ---- TAB 4: FRIENDS ----

    private void initFriendsTab() {
        EditBox addBox = new EditBox(font, panelLeft + 16, y, panelWidth - 104, 18, Component.literal("Add Friend"));
        addBox.setMaxLength(32);
        addBox.setHint(Component.literal("Player username...").withStyle(ChatFormatting.DARK_GRAY));
        addBox.setValue(typedFriend);
        addBox.setResponder(v -> typedFriend = v);
        addRenderableWidget(addBox);
        addRenderableWidget(Button.builder(Component.literal("+ Add").withStyle(ChatFormatting.GREEN), b -> {
            if (!typedFriend.isBlank()) {
                RelayLinkData.upsertFriend(typedFriend.trim(), FriendEntry.Status.FRIEND);
                typedFriend = "";
                rebuildWidgets();
            }
        }).bounds(panelLeft + panelWidth - 84, y, 68, 18).build());
        y += ROW + 2;

        HostSession session = HostSession.current();
        List<String> online = onlineNames();
        List<FriendEntry> friends = RelayLinkData.friends();
        if (friends.isEmpty()) {
            wrappedText(Component.literal("No friends saved yet. Add a friend above or host a world to record players automatically.")
                    .withStyle(ChatFormatting.GRAY));
            return;
        }

        int perPage = rowsLeft();
        int from = firstOnPage(friends.size(), perPage);
        for (FriendEntry f : friends.subList(from, Math.min(friends.size(), from + perPage))) {
            boolean here = session != null && online.contains(f.name);
            String star = f.favorite ? "★ " : "";
            ChatFormatting nameColor = f.isBlocked() ? ChatFormatting.DARK_RED
                    : f.isTrusted() ? ChatFormatting.AQUA
                    : here ? ChatFormatting.GREEN : ChatFormatting.WHITE;
            String tag;
            if (here) {
                int ping = session.playerLatency(f.name);
                tag = ping >= 0 ? " [" + ping + "ms]" : " [ON]";
            } else {
                tag = " [" + f.status.displayName() + "]";
            }
            int rx = panelLeft + panelWidth - 232;
            int maxNameW = Math.max(40, rx - (panelLeft + 20));
            addRenderableWidget(new StringWidget(panelLeft + 16, y + 5, maxNameW, 12,
                    Component.literal(font.plainSubstrByWidth(star + f.name + tag, maxNameW)).withStyle(nameColor), font));

            addRenderableWidget(Button.builder(Component.literal(f.favorite ? "Un★" : "★"), b -> {
                RelayLinkData.toggleFriendFavorite(f.name);
                rebuildWidgets();
            }).bounds(rx, y, 28, 18).build());

            addRenderableWidget(Button.builder(
                    Component.literal(f.isTrusted() ? "Block" : f.isBlocked() ? "Unblk" : "Trust"),
                    b -> {
                        FriendEntry.Status next = f.isTrusted() ? FriendEntry.Status.BLOCKED
                                : f.isBlocked() ? FriendEntry.Status.FRIEND
                                : FriendEntry.Status.TRUSTED;
                        RelayLinkData.setFriendStatus(f.name, next);
                        rebuildWidgets();
                    }).bounds(rx + 32, y, 48, 18).build());

            if (session != null && !here) {
                addRenderableWidget(Button.builder(Component.literal("Invite"), b -> {
                    InviteRecord rec = session.invites.createForFriend(
                            session.hostName(), f.name,
                            f.isTrusted() ? Permission.Role.TRUSTED : Permission.Role.MEMBER,
                            60 * 60_000L);
                    copy(session.buildInviteCode(rec).formatShareMessage(
                            session.worldName(), session.hostName(), rec.grantedRole.displayName()));
                }).bounds(rx + 84, y, 52, 18).build());
            } else {
                addRenderableWidget(Button.builder(
                        Component.literal(here ? "Kick" : "Del"),
                        b -> {
                            if (here) {
                                session.kick(f.name, "Removed by host");
                            } else {
                                RelayLinkData.removeFriend(f.name);
                            }
                            rebuildWidgets();
                        }).bounds(rx + 84, y, 52, 18).build());
            }

            addRenderableWidget(Button.builder(Component.literal(here ? "Ban" : "Rem").withStyle(ChatFormatting.RED), b -> {
                if (here) {
                    session.ban(f.name, "Banned from friends list");
                } else {
                    RelayLinkData.removeFriend(f.name);
                }
                rebuildWidgets();
            }).bounds(rx + 140, y, 46, 18).build());
            addRenderableWidget(Button.builder(Component.literal("Role"), b -> {
                Permission.Role next = RelayLinkData.permissions().roleOf(f.name).nextAssignable();
                if (session != null) {
                    session.setPlayerRole(f.name, next);
                } else {
                    RelayLinkData.permissions().setRole(f.name, next);
                    RelayLinkData.savePermissionsAsync();
                }
                rebuildWidgets();
            }).bounds(rx + 190, y, 36, 18).build());
            y += ROW;
        }
    }

    // ---- TAB 5: SETTINGS ----

    private void initPermsTab() {
        HostPermissions perms = RelayLinkData.permissions();
        HostSession session = HostSession.current();

        // Compact 2-page switcher inside Settings so dedicated-host controls never overflow.
        int subW = (panelWidth - 36) / 2;
        addRenderableWidget(Button.builder(
                        Component.literal("Access & Cap")
                                .withStyle(settingsPage == 0 ? ChatFormatting.AQUA : ChatFormatting.GRAY),
                        b -> {
                            settingsPage = 0;
                            rebuildWidgets();
                        })
                .bounds(panelLeft + 16, y, subW, 16).build());
        addRenderableWidget(Button.builder(
                        Component.literal("Server & Network")
                                .withStyle(settingsPage == 1 ? ChatFormatting.AQUA : ChatFormatting.GRAY),
                        b -> {
                            settingsPage = 1;
                            rebuildWidgets();
                        })
                .bounds(panelLeft + 16 + subW + 4, y, subW, 16).build());
        y += 20;

        if (settingsPage == 1) {
            initServerNetworkSettings(session);
            return;
        }

        addRenderableWidget(new StringWidget(panelLeft + 16, y + 5, 160, 12,
                Component.literal("Max Players: " + perms.maxPlayers() + " / " + BrandConfig.MAX_PLAYER_CAP)
                        .withStyle(ChatFormatting.AQUA), font));
        int px = panelLeft + panelWidth - 196;
        addRenderableWidget(Button.builder(Component.literal("-10"), b -> updateCap(session, perms.maxPlayers() - 10)).bounds(px, y, 36, 18).build());
        addRenderableWidget(Button.builder(Component.literal("-1"), b -> updateCap(session, perms.maxPlayers() - 1)).bounds(px + 39, y, 30, 18).build());
        addRenderableWidget(Button.builder(Component.literal("+1"), b -> updateCap(session, perms.maxPlayers() + 1)).bounds(px + 72, y, 30, 18).build());
        addRenderableWidget(Button.builder(Component.literal("+10"), b -> updateCap(session, perms.maxPlayers() + 10)).bounds(px + 105, y, 36, 18).build());
        addRenderableWidget(Button.builder(Component.literal("100"), b -> updateCap(session, BrandConfig.MAX_PLAYER_CAP)).bounds(px + 144, y, 36, 18).build());
        y += ROW;

        addRenderableWidget(new StringWidget(panelLeft + 16, y + 5, 200, 12,
                Component.literal("Reserved Trusted Slots: " + perms.reservedSlots()).withStyle(ChatFormatting.WHITE), font));
        addRenderableWidget(Button.builder(Component.literal("-"), b -> {
            perms.setReservedSlots(perms.reservedSlots() - 1);
            RelayLinkData.savePermissionsAsync();
            rebuildWidgets();
        }).bounds(panelLeft + panelWidth - 88, y, 34, 18).build());
        addRenderableWidget(Button.builder(Component.literal("+"), b -> {
            perms.setReservedSlots(perms.reservedSlots() + 1);
            RelayLinkData.savePermissionsAsync();
            rebuildWidgets();
        }).bounds(panelLeft + panelWidth - 50, y, 34, 18).build());
        y += ROW + 2;

        int colW = (panelWidth - 38) / 2;
        int col1 = panelLeft + 16;
        int col2 = col1 + colW + 6;
        toggle(col1, y, colW, "Auto-Accept Trusted", perms.autoAcceptTrusted(), () -> {
            perms.setAutoAcceptTrusted(!perms.autoAcceptTrusted());
            RelayLinkData.savePermissionsAsync();
        });
        toggle(col2, y, colW, "Auto-Accept Multi-Invite", perms.autoAcceptValidInvites(), () -> {
            perms.setAutoAcceptValidInvites(!perms.autoAcceptValidInvites());
            RelayLinkData.savePermissionsAsync();
        });
        y += ROW;
        toggle(col1, y, colW, "Allow Direct/LAN", perms.allowDirectConnections(), () -> {
            perms.setAllowDirectConnections(!perms.allowDirectConnections());
            RelayLinkData.savePermissionsAsync();
        });
        toggle(col2, y, colW, "Guest Auto-Reconnect", perms.autoReconnect(), () -> {
            perms.setAutoReconnect(!perms.autoReconnect());
            RelayLinkData.savePermissionsAsync();
        });
        y += ROW;
        toggle(col1, y, colW, "Whitelist (Friends)", perms.friendOnlyMode(), () -> {
            perms.setFriendOnlyMode(!perms.friendOnlyMode());
            RelayLinkData.savePermissionsAsync();
        });
        toggle(col2, y, colW, "Allow Rejoin Recovery", perms.allowGuestRejoin(), () -> {
            perms.setAllowGuestRejoin(!perms.allowGuestRejoin());
            RelayLinkData.savePermissionsAsync();
        });
        y += ROW;
        toggle(col1, y, panelWidth - 32, "Fast P2P (Direct IP in Dialtone — lower ping)", RelayLinkMod.isFastP2pEnabled(), () -> {
            RelayLinkMod.setFastP2pEnabled(!RelayLinkMod.isFastP2pEnabled());
        });
        y += ROW + 2;

        Map<String, HostPermissions.BanEntry> bans = perms.allBans();
        if (!bans.isEmpty()) {
            addRenderableWidget(new StringWidget(panelLeft + 16, y + 3, 200, 12,
                    Component.literal("Banned (" + bans.size() + ")").withStyle(ChatFormatting.RED), font));
            y += 18;
            int shown = 0;
            for (HostPermissions.BanEntry ban : bans.values()) {
                if (shown >= Math.max(1, rowsLeft())) {
                    break;
                }
                row(Component.literal(ban.name() + " — " + ban.reason()).withStyle(ChatFormatting.GRAY),
                        null, null,
                        Component.translatable("relaylink.unban"), () -> {
                            if (session != null) {
                                session.unban(ban.name());
                            } else {
                                perms.unban(ban.name());
                                RelayLinkData.savePermissionsAsync();
                            }
                            rebuildWidgets();
                        });
                shown++;
            }
        }
    }

    private void initServerNetworkSettings(@Nullable HostSession session) {
        int colW = (panelWidth - 38) / 2;
        int col1 = panelLeft + 16;
        int col2 = col1 + colW + 6;

        // View & Simulation Distance controls (key for lowering upload bufferbloat ping spikes)
        int vd = RelayLinkData.viewDistance();
        addRenderableWidget(new StringWidget(col1, y + 5, colW - 60, 12,
                Component.literal("View Dist: " + vd).withStyle(ChatFormatting.AQUA), font));
        addRenderableWidget(Button.builder(Component.literal("-"), b -> {
            if (session != null) session.applyViewDistance(vd - 1);
            else RelayLinkData.setViewDistance(vd - 1);
            rebuildWidgets();
        }).bounds(col1 + colW - 56, y, 26, 18).build());
        addRenderableWidget(Button.builder(Component.literal("+"), b -> {
            if (session != null) session.applyViewDistance(vd + 1);
            else RelayLinkData.setViewDistance(vd + 1);
            rebuildWidgets();
        }).bounds(col1 + colW - 26, y, 26, 18).build());

        int sd = RelayLinkData.simulationDistance();
        addRenderableWidget(new StringWidget(col2, y + 5, colW - 60, 12,
                Component.literal("Sim Dist: " + sd).withStyle(ChatFormatting.AQUA), font));
        addRenderableWidget(Button.builder(Component.literal("-"), b -> {
            if (session != null) session.applySimulationDistance(sd - 1);
            else RelayLinkData.setSimulationDistance(sd - 1);
            rebuildWidgets();
        }).bounds(col2 + colW - 56, y, 26, 18).build());
        addRenderableWidget(Button.builder(Component.literal("+"), b -> {
            if (session != null) session.applySimulationDistance(sd + 1);
            else RelayLinkData.setSimulationDistance(sd + 1);
            rebuildWidgets();
        }).bounds(col2 + colW - 26, y, 26, 18).build());
        y += ROW;

        // Compression threshold & Default Gamemode
        int comp = RelayLinkData.compressionThreshold();
        String compLabel = comp < 0 ? "Off (LAN)" : comp + " B";
        addRenderableWidget(Button.builder(Component.literal("Compress: " + compLabel), b -> {
            int nextIdx = 0;
            for (int i = 0; i < COMPRESSION_PRESETS.length; i++) {
                if (COMPRESSION_PRESETS[i] == comp) {
                    nextIdx = (i + 1) % COMPRESSION_PRESETS.length;
                    break;
                }
            }
            RelayLinkData.setCompressionThreshold(COMPRESSION_PRESETS[nextIdx]);
            rebuildWidgets();
        }).bounds(col1, y, colW, 18).build());

        String mode = RelayLinkData.defaultGameMode();
        String modeLabel = mode.substring(0, 1) + mode.substring(1).toLowerCase(java.util.Locale.ROOT);
        addRenderableWidget(Button.builder(Component.literal("Mode: " + modeLabel), b -> {
            int nextIdx = 0;
            for (int i = 0; i < GAMEMODE_PRESETS.length; i++) {
                if (GAMEMODE_PRESETS[i].equals(mode)) {
                    nextIdx = (i + 1) % GAMEMODE_PRESETS.length;
                    break;
                }
            }
            String nextMode = GAMEMODE_PRESETS[nextIdx];
            if (session != null) session.applyDefaultGameMode(nextMode);
            else RelayLinkData.setDefaultGameMode(nextMode);
            rebuildWidgets();
        }).bounds(col2, y, colW, 18).build());
        y += ROW;

        // PvP & Auto-Save
        toggle(col1, y, colW, "PvP", RelayLinkData.isPvpEnabled(), () ->
                RelayLinkData.setPvpEnabled(!RelayLinkData.isPvpEnabled()));
        toggle(col2, y, colW, "Auto-Save", RelayLinkData.isAutoSaveEnabled(), () -> {
            boolean next = !RelayLinkData.isAutoSaveEnabled();
            if (session != null) session.applyAutoSave(next);
            else RelayLinkData.setAutoSaveEnabled(next);
        });
        y += ROW;

        // Online Mode & Hotspot Keep-Alive (60s)
        toggle(col1, y, colW, "Online Mode", RelayLinkData.isOnlineMode(), () -> {
            boolean next = !RelayLinkData.isOnlineMode();
            if (session != null) session.applyOnlineMode(next);
            else RelayLinkData.setOnlineMode(next);
        });
        toggle(col2, y, colW, "Hotspot Keep-Alive", RelayLinkData.isHotspotKeepAlive(), () ->
                RelayLinkData.setHotspotKeepAlive(!RelayLinkData.isHotspotKeepAlive()));
        y += ROW;

        // Offline Skin Fixer & Clear Cache
        toggle(col1, y, colW, "Offline Skin Fixer", RelayLinkData.isSkinFixerEnabled(), () ->
                RelayLinkData.setSkinFixerEnabled(!RelayLinkData.isSkinFixerEnabled()));
        addRenderableWidget(Button.builder(Component.literal("Clear Skin/UUID Cache"), b -> {
            io.relaylink.util.UuidFixer.clearCache();
            io.relaylink.util.SkinFixer.clearCache();
            rebuildWidgets();
        }).bounds(col2, y, colW, 18).build());
        y += ROW + 2;

        if (!RelayLinkData.isOnlineMode()) {
            wrappedText(Component.literal("Online Mode OFF allows cracked/offline accounts (use Password + Whitelist). Tip: View/Sim 6–8 lowers ping spikes.")
                    .withStyle(ChatFormatting.YELLOW));
        } else {
            wrappedText(Component.literal("Online Mode ON verifies Mojang accounts. Tip: View/Sim 6–8 & Compress Off (LAN) give lowest latency.")
                    .withStyle(ChatFormatting.DARK_GRAY));
        }
    }

    private void updateCap(@Nullable HostSession session, int newCap) {
        if (session != null) {
            session.applyPlayerCap(newCap);
        } else {
            RelayLinkData.permissions().setMaxPlayers(newCap);
            RelayLinkData.savePermissionsAsync();
        }
        rebuildWidgets();
    }

    private void toggle(int x, int rowY, int w, String label, boolean on, Runnable action) {
        Component text = Component.literal(label + ": ")
                .append(Component.literal(on ? "ON" : "OFF").withStyle(on ? ChatFormatting.GREEN : ChatFormatting.RED));
        addRenderableWidget(Button.builder(text, b -> {
            action.run();
            rebuildWidgets();
        }).bounds(x, rowY, w, 18).build());
    }

    // ---- Helpers ----

    private CompletableFuture<List<LevelSummary>> loadWorlds() {
        try {
            return minecraft.getLevelSource().loadLevelSummaries(minecraft.getLevelSource().findLevelCandidates())
                    .thenApply(all -> all.stream().filter(LevelSummary::primaryActionActive).sorted().toList())
                    .exceptionally(e -> {
                        RelayLinkMod.LOGGER.warn("Could not load world list", e);
                        return List.of();
                    });
        } catch (LevelStorageException e) {
            RelayLinkMod.LOGGER.warn("Could not load world list", e);
            return CompletableFuture.completedFuture(List.of());
        }
    }

    private List<String> onlineNames() {
        return minecraft.getConnection() == null ? List.of()
                : minecraft.getConnection().getOnlinePlayers().stream()
                .map(p -> p.getProfile().name()).sorted().toList();
    }

    @Override
    public void tick() {
        if (copiedTicks > 0) {
            copiedTicks--;
        }
        long currentHash = computeStateHash();
        if (currentHash != lastStateHash) {
            lastStateHash = currentHash;
            rebuildWidgets();
        }
    }

    /** Zero-allocation state fingerprint to avoid rebuilding lists/streams 20 times per second. */
    private long computeStateHash() {
        long h = 17L;
        h = 31L * h + (copiedTicks > 0 ? 1L : 0L);
        h = 31L * h + (minecraft.getConnection() == null ? 0L : minecraft.getConnection().getOnlinePlayers().size());
        h = 31L * h + (worlds != null && worlds.isDone() ? 1L : 0L);
        h = 31L * h + (RelayLinkMod.isCrackedPasswordEnabled() ? 1L : 0L);
        h = 31L * h + Guest.lastRouteLabel().hashCode();
        h = 31L * h + Long.hashCode(Guest.lastRouteRttMs());
        HostSession session = HostSession.current();
        if (session != null) {
            h = 31L * h + session.linkStatus().ordinal();
            String domain = session.cloudDomain();
            h = 31L * h + (domain == null ? 0L : domain.hashCode());
            h = 31L * h + session.directRouteSummary().hashCode();
            h = 31L * h + session.gate.pending().size();
            h = 31L * h + session.onlinePlayerCount();
            h = 31L * h + session.maxPlayers();
            if (tab == Tab.HOST) {
                // Quantize TPS/MSPT to avoid thrashing widgets every tick.
                h = 31L * h + Math.round(session.serverTps());
                h = 31L * h + (Math.round(session.serverMspt()) / 5);
            }
        }
        return h;
    }

    private static String maskText(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        return "•".repeat(text.length());
    }

    private void switchTab(Tab next) {
        tab = next;
        lastTab = next;
        page = 0;
        copiedTicks = 0;
        showIdError = false;
        showPassword = false;
        showPasswordError = false;
        rebuildWidgets();
    }

    private void copy(String text) {
        minecraft.keyboardHandler.setClipboard(text);
        copiedTicks = COPIED_TICKS;
    }

    private void wrappedText(Component text) {
        MultiLineTextWidget widget = new MultiLineTextWidget(text, font)
                .setMaxWidth(panelWidth - 32).setCentered(true);
        widget.setPosition(width / 2 - widget.getWidth() / 2, y);
        addRenderableWidget(widget);
        y += widget.getHeight() + 6;
    }

    private void wideButton(Component label, Button.OnPress action) {
        addRenderableWidget(Button.builder(label, action).bounds(width / 2 - 110, y, 220, 18).build());
        y += ROW;
    }

    private void row(Component name, @Nullable Component first, @Nullable Runnable firstAction,
            Component second, Runnable secondAction) {
        addRenderableWidget(new StringWidget(panelLeft + 16, y + 5, Math.max(40, panelWidth - 160), 12, name, font));
        if (first != null && firstAction != null) {
            addRenderableWidget(Button.builder(first, b -> firstAction.run())
                    .bounds(panelLeft + panelWidth - 140, y, 58, 18).build());
        }
        addRenderableWidget(Button.builder(second, b -> secondAction.run())
                .bounds(panelLeft + panelWidth - 78, y, 62, 18).build());
        y += ROW;
    }

    private int firstOnPage(int size, int perPage) {
        int pages = Math.max(1, (size + perPage - 1) / perPage);
        page %= pages;
        if (pages > 1) {
            addRenderableWidget(Button.builder(Component.literal((page + 1) + "/" + pages + " >"), b -> {
                page++;
                rebuildWidgets();
            }).bounds(panelLeft + panelWidth - 62, panelTop + panelHeight - 24, 52, 18).build());
        }
        return page * perPage;
    }

    private boolean inFriendsWorld() {
        return minecraft.level != null && !minecraft.hasSingleplayerServer();
    }

    private int rowsLeft() {
        return Math.max(1, (panelTop + panelHeight - 30 - y) / ROW);
    }

    private static String tabLabel(Tab t) {
        return switch (t) {
            case HOST -> "Host";
            case INVITES -> "Invites";
            case JOIN -> "Join";
            case FRIENDS -> "Friends";
            case PERMS -> "Settings";
        };
    }

    @Override
    public void onClose() {
        io.relaylink.compat.PlatformCompat.setScreen(minecraft, parent);
    }
}
