package io.relaylink.util;

import com.google.common.collect.LinkedHashMultimap;
import com.google.common.collect.Multimap;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import com.mojang.authlib.properties.PropertyMap;
import java.lang.reflect.Type;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.fabricmc.loader.api.FabricLoader;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Asynchronous Mojang skin texture resolver for offline/cracked multiplayer worlds.
 * Reuses {@link UuidFixer} to look up real UUIDs, fetches signed {@code textures} properties from
 * Mojang's session server off-thread, and caches them on disk with TTL + atomic writes.
 */
public final class SkinFixer {
    private static final Logger LOGGER = LoggerFactory.getLogger("relaylink");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type CACHE_TYPE = new TypeToken<Map<String, CacheRecord>>() {}.getType();
    private static final String SESSION_URL = "https://sessionserver.mojang.com/session/minecraft/profile/";
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(3);
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(HTTP_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    private static final long POSITIVE_TTL_MS = 24L * 60L * 60L * 1000L;
    private static final long NEGATIVE_TTL_MS = 30L * 60L * 1000L;
    private static final long SAVE_DEBOUNCE_SECONDS = 5L;
    private static final int MAX_ENTRIES = 1024;

    private static final AtomicInteger THREAD_ID = new AtomicInteger();
    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "relaylink-skin-fixer-" + THREAD_ID.incrementAndGet());
        t.setDaemon(true);
        return t;
    });
    private static final ScheduledExecutorService WRITER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "relaylink-skin-cache-writer");
        t.setDaemon(true);
        return t;
    });

    private static final ConcurrentHashMap<String, CacheEntry> CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, CompletableFuture<@Nullable Property>> IN_FLIGHT = new ConcurrentHashMap<>();
    private static final Object DISK_LOCK = new Object();
    private static final AtomicBoolean SAVE_SCHEDULED = new AtomicBoolean(false);
    private static final AtomicLong GENERATION = new AtomicLong(0L);
    private static volatile boolean cacheLoaded;

    private static final class CacheRecord {
        String value;
        String signature;
        long expiresAtMs;
    }

    private static final class CacheEntry {
        final @Nullable Property property;
        final long expiresAtMs;
        final boolean persistent;

        CacheEntry(@Nullable Property property, long expiresAtMs, boolean persistent) {
            this.property = property;
            this.expiresAtMs = expiresAtMs;
            this.persistent = persistent;
        }

        boolean isValid(long nowMs) {
            return nowMs < expiresAtMs;
        }
    }

    private SkinFixer() {}

    /** Returns a cached signed textures property immediately, or {@code null} if not cached. */
    public static @Nullable Property getCached(String username) {
        if (!UuidFixer.isValidUsername(username)) {
            return null;
        }
        ensureLoaded();
        String key = username.toLowerCase(Locale.ROOT);
        CacheEntry entry = CACHE.get(key);
        if (entry != null) {
            if (entry.isValid(System.currentTimeMillis())) {
                return entry.property;
            }
            CACHE.remove(key, entry);
        }
        return null;
    }

    /** Applies cached Mojang skin textures to a {@link GameProfile} if it currently has none. */
    public static GameProfile applyCachedTextures(GameProfile profile) {
        if (profile == null || !profile.properties().get("textures").isEmpty()) {
            return profile;
        }
        Property cached = getCached(profile.name());
        if (cached == null) {
            return profile;
        }
        Multimap<String, Property> map = LinkedHashMultimap.create();
        map.putAll(profile.properties());
        map.put("textures", cached);
        return new GameProfile(profile.id(), profile.name(), new PropertyMap(map));
    }

    /** Resolves and caches a player's signed Mojang {@code textures} property asynchronously. */
    public static CompletableFuture<@Nullable Property> prefetchAsync(String username) {
        if (!UuidFixer.isValidUsername(username)) {
            return CompletableFuture.completedFuture(null);
        }
        ensureLoaded();
        String key = username.toLowerCase(Locale.ROOT);
        CacheEntry entry = CACHE.get(key);
        if (entry != null && entry.isValid(System.currentTimeMillis())) {
            return CompletableFuture.completedFuture(entry.property);
        }
        long gen = GENERATION.get();
        return IN_FLIGHT.computeIfAbsent(key, k -> {
            CompletableFuture<@Nullable Property> future = UuidFixer.resolveAsync(username)
                    .thenApplyAsync(uuid -> fetchAndCache(username, k, uuid, gen), EXECUTOR);
            future.whenComplete((v, t) -> IN_FLIGHT.remove(k, future));
            return future;
        });
    }

    public static int clearCache() {
        ensureLoaded();
        GENERATION.incrementAndGet();
        int removed = CACHE.size();
        CACHE.clear();
        synchronized (DISK_LOCK) {
            try {
                Path file = cachePath();
                if (file != null) {
                    Files.deleteIfExists(file);
                }
            } catch (Throwable ignored) {}
        }
        return removed;
    }

    public static int cacheSize() {
        ensureLoaded();
        long now = System.currentTimeMillis();
        CACHE.entrySet().removeIf(e -> !e.getValue().isValid(now));
        return CACHE.size();
    }

    private static @Nullable Property fetchAndCache(String username, String key, UUID uuid, long startGen) {
        // Offline UUIDs (version 3) have no Mojang skin profile.
        if (uuid == null || uuid.version() == 3) {
            putIfCurrent(startGen, key, new CacheEntry(null, System.currentTimeMillis() + NEGATIVE_TTL_MS, true));
            return null;
        }
        String compactId = uuid.toString().replace("-", "");
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(SESSION_URL + compactId + "?unsigned=false"))
                    .timeout(HTTP_TIMEOUT)
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 200 && resp.body() != null && !resp.body().isEmpty()) {
                JsonObject obj = GSON.fromJson(resp.body(), JsonObject.class);
                JsonArray props = obj != null ? obj.getAsJsonArray("properties") : null;
                if (props != null) {
                    for (JsonElement el : props) {
                        JsonObject p = el.getAsJsonObject();
                        if (p.has("name") && "textures".equals(p.get("name").getAsString()) && p.has("value")) {
                            String value = p.get("value").getAsString();
                            String sig = p.has("signature") && !p.get("signature").isJsonNull()
                                    ? p.get("signature").getAsString() : null;
                            Property property = new Property("textures", value, sig);
                            putIfCurrent(startGen, key,
                                    new CacheEntry(property, System.currentTimeMillis() + POSITIVE_TTL_MS, true));
                            return property;
                        }
                    }
                }
            } else if (resp.statusCode() == 204 || resp.statusCode() == 404) {
                putIfCurrent(startGen, key, new CacheEntry(null, System.currentTimeMillis() + NEGATIVE_TTL_MS, true));
                return null;
            }
        } catch (Throwable t) {
            LOGGER.debug("RelayLink: skin lookup failed for {} ({})", username, t.toString());
        }
        putIfCurrent(startGen, key, new CacheEntry(null, System.currentTimeMillis() + 60_000L, false));
        return null;
    }

    private static void putIfCurrent(long expectedGen, String key, CacheEntry entry) {
        if (GENERATION.get() != expectedGen) {
            return;
        }
        if (CACHE.size() >= MAX_ENTRIES) {
            long now = System.currentTimeMillis();
            CACHE.entrySet().removeIf(e -> !e.getValue().isValid(now));
            if (CACHE.size() >= MAX_ENTRIES) {
                CACHE.clear();
            }
        }
        CACHE.put(key, entry);
        if (entry.persistent && SAVE_SCHEDULED.compareAndSet(false, true)) {
            WRITER.schedule(() -> {
                SAVE_SCHEDULED.set(false);
                saveDisk();
            }, SAVE_DEBOUNCE_SECONDS, TimeUnit.SECONDS);
        }
    }

    private static @Nullable Path cachePath() {
        try {
            return FabricLoader.getInstance().getConfigDir().resolve("relaylink-skin-cache.json");
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void ensureLoaded() {
        if (cacheLoaded) {
            return;
        }
        synchronized (DISK_LOCK) {
            if (cacheLoaded) {
                return;
            }
            cacheLoaded = true;
            Path file = cachePath();
            if (file == null || !Files.exists(file)) {
                return;
            }
            try {
                Map<String, CacheRecord> raw = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), CACHE_TYPE);
                if (raw == null) {
                    return;
                }
                long now = System.currentTimeMillis();
                raw.forEach((k, rec) -> {
                    if (k == null || rec == null || rec.expiresAtMs <= now) {
                        return;
                    }
                    Property prop = (rec.value != null && !rec.value.isEmpty())
                            ? new Property("textures", rec.value, rec.signature) : null;
                    CACHE.put(k.toLowerCase(Locale.ROOT), new CacheEntry(prop, rec.expiresAtMs, true));
                });
            } catch (Throwable t) {
                LOGGER.warn("RelayLink: failed to load skin cache", t);
            }
        }
    }

    private static void saveDisk() {
        synchronized (DISK_LOCK) {
            Path file = cachePath();
            if (file == null) {
                return;
            }
            try {
                Files.createDirectories(file.getParent());
                long now = System.currentTimeMillis();
                Map<String, CacheRecord> out = new LinkedHashMap<>();
                CACHE.forEach((k, entry) -> {
                    if (!entry.persistent || !entry.isValid(now)) {
                        return;
                    }
                    CacheRecord rec = new CacheRecord();
                    if (entry.property != null) {
                        rec.value = entry.property.value();
                        rec.signature = entry.property.signature();
                    }
                    rec.expiresAtMs = entry.expiresAtMs;
                    out.put(k, rec);
                });
                Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
                Files.writeString(tmp, GSON.toJson(out), StandardCharsets.UTF_8);
                try {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException ignored) {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (Throwable ignored) {}
        }
    }
}
