package io.relaylink.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import io.relaylink.RelayLinkMod;
import io.relaylink.protocol.BrandConfig;
import io.relaylink.protocol.FriendEntry;
import io.relaylink.protocol.HostPermissions;
import io.relaylink.protocol.Permission;
import io.relaylink.protocol.auth.PasswordAuthGate;
import io.relaylink.util.RelayLinkIo;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import net.fabricmc.loader.api.FabricLoader;
import org.jspecify.annotations.Nullable;

/**
 * Persistent JSON configuration and state store for RelayLink ({@code config/relaylink.json}).
 * Uses atomic writes and debounced background flushes so high player counts never stall game ticks.
 */
public final class RelayLinkData {
    public record LastWorld(
            String inviteEncoded,
            String rejoinKey,
            String label,
            long lastJoinedAtMs
    ) {}

    public static final class PersistedPermissions {
        public int maxPlayers = BrandConfig.DEFAULT_PLAYER_CAP;
        public int reservedSlots = 2;
        public boolean autoAcceptTrusted = true;
        public boolean autoAcceptValidInvites = false;
        public boolean allowDirectConnections = true;
        public boolean allowGuestRejoin = true;
        public boolean grantOpToCoHosts = true;
        public boolean autoReconnect = true;
        public boolean friendOnlyMode = false;
        public int maxKnocksPerMinute = 10;
        public String defaultInviteRole = Permission.Role.MEMBER.name();
        public String connectionMode = HostPermissions.ConnectionMode.CLOUD_AND_DIRECT.name();
        public Map<String, String> playerRoles = new LinkedHashMap<>();
        public Map<String, HostPermissions.BanEntry> bans = new LinkedHashMap<>();
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("relaylink.json");
    private static final AtomicBoolean SAVE_SCHEDULED = new AtomicBoolean(false);
    private static final Object FILE_LOCK = new Object();

    static {
        RelayLinkIo.registerFlushHook(() -> {
            if (SAVE_SCHEDULED.getAndSet(false)) {
                saveNow();
            }
        });
    }

    private List<FriendEntry> friends = new ArrayList<>();
    private @Nullable LastWorld lastWorld;
    private PersistedPermissions permissions = new PersistedPermissions();
    private boolean crackedPasswordEnabled;
    private String crackedPassword = "";
    private boolean fastP2pEnabled;
    private boolean adaptiveDistance = true;
    private boolean pvpEnabled = true;
    private String defaultGameMode = "SURVIVAL";
    private boolean onlineMode;
    private boolean autoSaveEnabled = true;
    private int viewDistance = 8;
    private int simulationDistance = 6;
    private int compressionThreshold = 256;
    private boolean hotspotKeepAlive = true;
    private boolean skinFixerEnabled = true;

    private static volatile RelayLinkData instance = load();
    private static volatile @Nullable HostPermissions runtimePermissions;

    private RelayLinkData() {}

    public static synchronized boolean isAdaptiveDistance() {
        return instance.adaptiveDistance;
    }

    public static synchronized void setAdaptiveDistance(boolean enabled) {
        instance.adaptiveDistance = enabled;
        scheduleSave();
    }

    public static synchronized boolean isFastP2pEnabled() {
        return instance.fastP2pEnabled;
    }

    public static synchronized void setFastP2pEnabled(boolean enabled) {
        instance.fastP2pEnabled = enabled;
        scheduleSave();
    }

    public static synchronized boolean isPvpEnabled() {
        return instance.pvpEnabled;
    }

    public static synchronized void setPvpEnabled(boolean enabled) {
        instance.pvpEnabled = enabled;
        scheduleSave();
    }

    public static synchronized String defaultGameMode() {
        return instance.defaultGameMode == null ? "SURVIVAL" : instance.defaultGameMode;
    }

    public static synchronized void setDefaultGameMode(String mode) {
        if (mode != null && !mode.isBlank()) {
            instance.defaultGameMode = mode.trim().toUpperCase(Locale.ROOT);
            scheduleSave();
        }
    }

    public static synchronized boolean isOnlineMode() {
        return instance.onlineMode;
    }

    public static synchronized void setOnlineMode(boolean enabled) {
        instance.onlineMode = enabled;
        scheduleSave();
    }

    public static synchronized boolean isAutoSaveEnabled() {
        return instance.autoSaveEnabled;
    }

    public static synchronized void setAutoSaveEnabled(boolean enabled) {
        instance.autoSaveEnabled = enabled;
        scheduleSave();
    }

    public static synchronized int viewDistance() {
        return Math.max(4, Math.min(16, instance.viewDistance));
    }

    public static synchronized void setViewDistance(int distance) {
        instance.viewDistance = Math.max(4, Math.min(16, distance));
        scheduleSave();
    }

    public static synchronized int simulationDistance() {
        return Math.max(4, Math.min(12, instance.simulationDistance));
    }

    public static synchronized void setSimulationDistance(int distance) {
        instance.simulationDistance = Math.max(4, Math.min(12, distance));
        scheduleSave();
    }

    public static synchronized int compressionThreshold() {
        int v = instance.compressionThreshold;
        return v < 0 ? -1 : Math.max(64, Math.min(2048, v));
    }

    public static synchronized void setCompressionThreshold(int threshold) {
        instance.compressionThreshold = threshold < 0 ? -1 : Math.max(64, Math.min(2048, threshold));
        scheduleSave();
    }

    public static synchronized boolean isHotspotKeepAlive() {
        return instance.hotspotKeepAlive;
    }

    public static synchronized void setHotspotKeepAlive(boolean enabled) {
        instance.hotspotKeepAlive = enabled;
        scheduleSave();
    }

    public static synchronized boolean isSkinFixerEnabled() {
        return instance.skinFixerEnabled;
    }

    public static synchronized void setSkinFixerEnabled(boolean enabled) {
        instance.skinFixerEnabled = enabled;
        scheduleSave();
    }

    public static synchronized HostPermissions permissions() {
        if (runtimePermissions == null) {
            runtimePermissions = toRuntime(instance.permissions);
        }
        return runtimePermissions;
    }

    public static synchronized void savePermissions() {
        if (runtimePermissions != null) {
            instance.permissions = fromRuntime(runtimePermissions);
            saveNow();
        }
    }

    /** Non-blocking save for hot paths (player joins/updates under up to 100 players). */
    public static synchronized void savePermissionsAsync() {
        if (runtimePermissions != null) {
            instance.permissions = fromRuntime(runtimePermissions);
            scheduleSave();
        }
    }

    // ---- Password Protection (offline/cracked guests) ----

    public static synchronized boolean isPasswordEnabled() {
        return instance.crackedPasswordEnabled;
    }

    public static synchronized boolean isPasswordActive() {
        return instance.crackedPasswordEnabled && instance.crackedPassword != null && !instance.crackedPassword.isEmpty();
    }

    public static synchronized String password() {
        return instance.crackedPassword == null ? "" : instance.crackedPassword;
    }

    public static synchronized void setPasswordEnabled(boolean enabled) {
        instance.crackedPasswordEnabled = enabled && instance.crackedPassword != null && !instance.crackedPassword.isEmpty();
        scheduleSave();
    }

    public static synchronized void setPassword(String password) {
        String clean = password == null ? "" : password;
        instance.crackedPassword = clean;
        if (clean.isEmpty()) {
            instance.crackedPasswordEnabled = false;
        }
        scheduleSave();
    }

    public static synchronized @Nullable PasswordAuthGate createPasswordGate() {
        if (!isPasswordActive()) {
            return null;
        }
        return new PasswordAuthGate(instance.crackedPassword.toCharArray());
    }

    // ---- Friends ----

    public static synchronized List<FriendEntry> friends() {
        List<FriendEntry> copy = new ArrayList<>(instance.friends);
        copy.sort(Comparator.comparing((FriendEntry f) -> !f.favorite)
                .thenComparing(f -> f.status == FriendEntry.Status.BLOCKED)
                .thenComparing(f -> f.name.toLowerCase()));
        return copy;
    }

    public static synchronized Optional<FriendEntry> findFriend(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        String target = name.trim();
        for (FriendEntry f : instance.friends) {
            if (f.name.equalsIgnoreCase(target)) {
                return Optional.of(f);
            }
        }
        return Optional.empty();
    }

    public static synchronized FriendEntry upsertFriend(String name, FriendEntry.Status status) {
        Optional<FriendEntry> existing = findFriend(name);
        if (existing.isPresent()) {
            FriendEntry f = existing.get();
            if (status != null) {
                f.status = status;
            }
            scheduleSave();
            return f;
        }
        FriendEntry created = new FriendEntry(name, status == null ? FriendEntry.Status.FRIEND : status);
        instance.friends.add(created);
        scheduleSave();
        return created;
    }

    public static synchronized void recordFriendJoin(String name) {
        FriendEntry entry = findFriend(name).orElseGet(() -> {
            FriendEntry f = new FriendEntry(name, FriendEntry.Status.FRIEND);
            instance.friends.add(f);
            return f;
        });
        entry.recordJoin();
        scheduleSave();
    }

    public static synchronized void setFriendStatus(String name, FriendEntry.Status status) {
        findFriend(name).ifPresent(f -> {
            f.status = status;
            scheduleSave();
        });
    }

    public static synchronized void toggleFriendFavorite(String name) {
        findFriend(name).ifPresent(f -> {
            f.favorite = !f.favorite;
            scheduleSave();
        });
    }

    public static synchronized void removeFriend(String name) {
        if (name != null && instance.friends.removeIf(f -> f.name.equalsIgnoreCase(name.trim()))) {
            scheduleSave();
        }
    }

    public static synchronized boolean isTrustedFriend(String name) {
        return findFriend(name).map(FriendEntry::isTrusted).orElse(false);
    }

    public static synchronized boolean isBlockedFriend(String name) {
        return findFriend(name).map(FriendEntry::isBlocked).orElse(false);
    }

    public static synchronized boolean isKnownFriend(String name) {
        return findFriend(name).map(f -> f.status == FriendEntry.Status.FRIEND || f.status == FriendEntry.Status.TRUSTED).orElse(false);
    }

    // ---- Last World / Reconnect ----

    public static synchronized @Nullable LastWorld lastWorld() {
        return instance.lastWorld;
    }

    public static synchronized void setLastWorld(@Nullable LastWorld world) {
        instance.lastWorld = world;
        scheduleSave();
    }

    // ---- Persistence helpers ----

    private static HostPermissions toRuntime(PersistedPermissions p) {
        HostPermissions hp = new HostPermissions();
        if (p == null) {
            return hp;
        }
        hp.setMaxPlayers(p.maxPlayers);
        hp.setReservedSlots(p.reservedSlots);
        hp.setAutoAcceptTrusted(p.autoAcceptTrusted);
        hp.setAutoAcceptValidInvites(p.autoAcceptValidInvites);
        hp.setAllowDirectConnections(p.allowDirectConnections);
        hp.setAllowGuestRejoin(p.allowGuestRejoin);
        hp.setGrantOpToCoHosts(p.grantOpToCoHosts);
        hp.setAutoReconnect(p.autoReconnect);
        hp.setFriendOnlyMode(p.friendOnlyMode);
        hp.setMaxKnocksPerMinute(p.maxKnocksPerMinute);
        hp.setDefaultInviteRole(Permission.Role.fromName(p.defaultInviteRole));
        try {
            hp.setConnectionMode(HostPermissions.ConnectionMode.valueOf(p.connectionMode));
        } catch (IllegalArgumentException | NullPointerException ignored) {
            hp.setConnectionMode(HostPermissions.ConnectionMode.CLOUD_AND_DIRECT);
        }
        if (p.playerRoles != null) {
            p.playerRoles.forEach((name, roleName) -> hp.setRole(name, Permission.Role.fromName(roleName)));
        }
        if (p.bans != null) {
            long now = System.currentTimeMillis();
            p.bans.forEach((k, ban) -> {
                if (ban != null && !ban.isExpired(now)) {
                    long remain = ban.expiresAtMs() > 0 ? ban.expiresAtMs() - now : 0L;
                    hp.ban(ban.name(), ban.reason(), remain);
                }
            });
        }
        return hp;
    }

    private static PersistedPermissions fromRuntime(HostPermissions hp) {
        PersistedPermissions p = new PersistedPermissions();
        p.maxPlayers = hp.maxPlayers();
        p.reservedSlots = hp.reservedSlots();
        p.autoAcceptTrusted = hp.autoAcceptTrusted();
        p.autoAcceptValidInvites = hp.autoAcceptValidInvites();
        p.allowDirectConnections = hp.allowDirectConnections();
        p.allowGuestRejoin = hp.allowGuestRejoin();
        p.grantOpToCoHosts = hp.grantOpToCoHosts();
        p.autoReconnect = hp.autoReconnect();
        p.friendOnlyMode = hp.friendOnlyMode();
        p.maxKnocksPerMinute = hp.maxKnocksPerMinute();
        p.defaultInviteRole = hp.defaultInviteRole().name();
        p.connectionMode = hp.connectionMode().name();
        hp.allRoles().forEach((name, role) -> p.playerRoles.put(name, role.name()));
        p.bans.putAll(hp.allBans());
        return p;
    }

    private static RelayLinkData load() {
        if (Files.exists(FILE)) {
            try {
                RelayLinkData data = GSON.fromJson(Files.readString(FILE, StandardCharsets.UTF_8), RelayLinkData.class);
                if (data != null) {
                    if (data.friends == null) {
                        data.friends = new ArrayList<>();
                    } else {
                        data.friends.removeIf(f -> f == null || f.name == null || f.name.isBlank());
                        for (FriendEntry f : data.friends) {
                            f.name = f.name.trim();
                            if (f.status == null) {
                                f.status = FriendEntry.Status.FRIEND;
                            }
                            if (f.alias == null) {
                                f.alias = "";
                            }
                            if (f.note == null) {
                                f.note = "";
                            }
                        }
                    }
                    if (data.permissions == null) {
                        data.permissions = new PersistedPermissions();
                    }
                    if (data.crackedPassword == null) {
                        data.crackedPassword = "";
                    }
                    if (data.crackedPassword.isEmpty()) {
                        data.crackedPasswordEnabled = false;
                    }
                    if (data.defaultGameMode == null || data.defaultGameMode.isBlank()) {
                        data.defaultGameMode = "SURVIVAL";
                    }
                    if (data.viewDistance < 4 || data.viewDistance > 16) {
                        data.viewDistance = 8;
                    }
                    if (data.simulationDistance < 4 || data.simulationDistance > 12) {
                        data.simulationDistance = 6;
                    }
                    if (data.compressionThreshold == 0 || data.compressionThreshold < -1 || data.compressionThreshold > 2048) {
                        data.compressionThreshold = 256;
                    }
                    return data;
                }
            } catch (IOException | JsonParseException e) {
                RelayLinkMod.LOGGER.warn("Could not read {}, using defaults", FILE, e);
            }
        }
        return new RelayLinkData();
    }

    private static void scheduleSave() {
        if (SAVE_SCHEDULED.compareAndSet(false, true)) {
            RelayLinkIo.ioWriter().schedule(() -> {
                SAVE_SCHEDULED.set(false);
                saveNow();
            }, 500, TimeUnit.MILLISECONDS);
        }
    }

    private static void saveNow() {
        String json;
        synchronized (RelayLinkData.class) {
            json = GSON.toJson(instance);
        }
        synchronized (FILE_LOCK) {
            try {
                Files.createDirectories(FILE.getParent());
                Path tmp = FILE.resolveSibling(FILE.getFileName() + ".tmp");
                Files.writeString(tmp, json, StandardCharsets.UTF_8);
                try {
                    Files.move(tmp, FILE, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException ignored) {
                    Files.move(tmp, FILE, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException e) {
                RelayLinkMod.LOGGER.warn("Could not save {}", FILE, e);
            }
        }
    }
}
