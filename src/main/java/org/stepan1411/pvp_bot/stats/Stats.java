package org.stepan1411.pvp_bot.stats;

import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.context.ParsedCommandNode;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.damage.DamageSource;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import org.stepan1411.pvp_bot.Pvp_bot;
import org.stepan1411.pvp_bot.bot.BotManager;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Anonymous pvp-bot telemetry. Sends only aggregate counters, never chat or player data.
 *
 * Base heartbeat every 2 s. Core counters (kills, deaths, damage, spawns, factions,
 * commands, names) ride on every heartbeat; the "more stats" counters go every 15 s.
 * All counters/maps are deltas since the previous successful report, so the backend can
 * sum them across any number of servers with a single lock and no per-server history.
 *
 * shortcut: deltas are dropped if the request fails, statistics undercount on network errors.
 */
public final class Stats {

    private static final String ENDPOINT = "https://stats.stepan1411.site/api/pvpbot/heartbeat";
    private static final String ID_FILE_NAME = "pvpbot-stats-id.txt";
    private static final Pattern ID_PATTERN = Pattern.compile("[A-Za-z0-9_-]{8,64}");
    private static final long HEARTBEAT_SECONDS = 2L;
    private static final long EXTRA_INTERVAL_MS = 15000L;
    private static final boolean DISABLED = Boolean.getBoolean("pvpbot.stats.disabled");
    private static final boolean DEBUG = Boolean.getBoolean("pvpbot.stats.debug");

    private static final AtomicBoolean WARNED = new AtomicBoolean();
    private static final Object LOCK = new Object();

    private static long kills, deaths, damageDealt, damageReceived, spawned, factions, totems;
    private static long cobwebs, smashAttacks, goldenApples, enchantedGoldenApples, hpRegenerated, potionsUsed;
    private static final Map<String, Integer> commandUsage = new HashMap<>();
    private static final Map<String, Integer> nameUsage = new HashMap<>();

    private static final Map<String, Float> lastHealth = new HashMap<>();
    private static final Map<String, Boolean> lastOffhandTotem = new HashMap<>();
    private static final Map<String, Long> lastDamageEventMs = new HashMap<>();
    private static final Map<String, Long> recentHits = new HashMap<>();

    private static ScheduledExecutorService scheduler;
    private static volatile MinecraftServer activeServer;
    private static String serverId;
    private static long lastExtraAt;

    private Stats() {
    }

    public static void init() {
        if (DISABLED) {
            Pvp_bot.LOGGER.info("Anonymous stats disabled by -Dpvpbot.stats.disabled=true");
            return;
        }
        ServerLifecycleEvents.SERVER_STARTED.register(Stats::onServerStarted);
        ServerLifecycleEvents.SERVER_STOPPING.register(Stats::onServerStopping);
        ServerLivingEntityEvents.AFTER_DEATH.register(Stats::onDeath);
    }

    private static void onServerStarted(MinecraftServer server) {
        serverId = loadOrCreateId();
        activeServer = server;
        lastExtraAt = 0L;
        synchronized (LOCK) {
            kills = deaths = damageDealt = damageReceived = spawned = factions = totems = 0;
            cobwebs = smashAttacks = goldenApples = enchantedGoldenApples = hpRegenerated = potionsUsed = 0;
            commandUsage.clear();
            nameUsage.clear();
            lastHealth.clear();
            lastOffhandTotem.clear();
            lastDamageEventMs.clear();
            recentHits.clear();
        }
        Pvp_bot.LOGGER.info("Anonymous stats enabled (id {}, schema 7: attacker-side raw damage hook). Disable with -Dpvpbot.stats.disabled=true", serverId);

        sendHeartbeat(server);

        scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "pvpbot-stats");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                server.execute(() -> sendHeartbeat(server));
            } catch (RejectedExecutionException ignored) {
                // Server is shutting down.
            }
        }, HEARTBEAT_SECONDS, HEARTBEAT_SECONDS, TimeUnit.SECONDS);
    }

    private static void onServerStopping(MinecraftServer server) {
        activeServer = null;
        ScheduledExecutorService current = scheduler;
        scheduler = null;
        if (current != null) current.shutdownNow();
        sendOfflineHeartbeat();
    }

    /**
     * Called from a mixin on {@code LivingEntity.damage} HEAD, before armor/resistance reduce
     * the hit. Fake players do not reliably raise Fabric damage events, and the raw value is
     * what players expect from a damage statistic.
     */
    private static final AtomicBoolean HERO_HOOK_LOGGED = new AtomicBoolean();

    public static void logHeroHook() {
        if (HERO_HOOK_LOGGED.compareAndSet(false, true)) {
            Pvp_bot.LOGGER.info("[stats] HeroBot raw damage hook is active");
        }
    }

    public static void onIncomingDamage(LivingEntity victim, DamageSource source, float amount) {
        if (DISABLED || amount <= 0) return;
        Entity attacker = source.getAttacker();
        if (attacker == null || attacker == victim) return;

        boolean attackerIsBot = attacker instanceof ServerPlayerEntity player
                && BotManager.isBot(player.getName().getString());
        boolean victimIsBot = victim instanceof ServerPlayerEntity player
                && BotManager.isBot(player.getName().getString());
        if (!attackerIsBot && !victimIsBot) return;

        long damage = Math.round(amount);
        if (DEBUG) {
            Pvp_bot.LOGGER.info("[stats] DAMAGE victim={} attacker={} amount={} victimBot={} attackerBot={}",
                    victim.getName().getString(), attacker.getName().getString(), amount, victimIsBot, attackerIsBot);
        }
        long now = System.currentTimeMillis();
        String hitKey = victim.getUuid() + "|" + attacker.getUuid() + "|" + damage;
        synchronized (LOCK) {
            Long last = recentHits.get(hitKey);
            if (last != null && now - last < 80L) return;
            recentHits.put(hitKey, now);
            if (recentHits.size() > 512) recentHits.clear();

            if (attackerIsBot) damageDealt += damage;
            if (victimIsBot) {
                damageReceived += damage;
                lastDamageEventMs.put(victim.getName().getString(), now);
            }
        }
    }

    private static void onDeath(LivingEntity entity, DamageSource source) {
        boolean botDied = entity instanceof ServerPlayerEntity player
                && BotManager.isBot(player.getName().getString());
        Entity attacker = source.getAttacker();
        boolean attackerIsBot = attacker instanceof ServerPlayerEntity player && attacker != entity
                && BotManager.isBot(player.getName().getString());
        if (DEBUG && (botDied || attackerIsBot)) {
            Pvp_bot.LOGGER.info("[stats] DEATH entity={} bot={} attacker={}",
                    entity.getName().getString(), botDied, attacker == null ? "null" : attacker.getName().getString());
        }

        synchronized (LOCK) {
            if (botDied) {
                String name = ((ServerPlayerEntity) entity).getName().getString();
                deaths++;
                lastHealth.remove(name);
                lastOffhandTotem.remove(name);
                lastDamageEventMs.remove(name);
            }
            if (attackerIsBot) kills++;
        }
    }

    public static void recordSpawn(String name) {
        if (DISABLED) return;
        synchronized (LOCK) {
            spawned++;
            nameUsage.merge(name, 1, Integer::sum);
        }
    }

    public static void recordFaction() {
        if (DISABLED) return;
        synchronized (LOCK) {
            factions++;
        }
    }

    public static void recordGapple() {
        if (DISABLED) return;
        synchronized (LOCK) {
            goldenApples++;
        }
    }

    public static void recordEnchantedGapple() {
        if (DISABLED) return;
        synchronized (LOCK) {
            enchantedGoldenApples++;
        }
    }

    public static void recordCobweb() {
        if (DISABLED) return;
        synchronized (LOCK) {
            cobwebs++;
        }
    }

    public static void recordSmash() {
        if (DISABLED) return;
        synchronized (LOCK) {
            smashAttacks++;
        }
    }

    public static void recordPotion() {
        recordPotions(1);
    }

    public static void recordPotions(int count) {
        if (DISABLED || count <= 0) return;
        synchronized (LOCK) {
            potionsUsed += count;
        }
    }

    public static void forgetBot(String name) {
        if (DISABLED) return;
        synchronized (LOCK) {
            lastHealth.remove(name);
            lastOffhandTotem.remove(name);
            lastDamageEventMs.remove(name);
        }
    }

    /** Called every tick per bot: regenerated HP, taken damage and totem pops. */
    public static void trackBot(String name, float health, boolean offhandTotem, boolean hasAttacker) {
        if (DISABLED) return;
        synchronized (LOCK) {
            Float previous = lastHealth.put(name, health);
            Boolean hadTotem = lastOffhandTotem.put(name, offhandTotem);
            if (previous == null) return;
            float delta = health - previous;
            if (delta > 0.01f) {
                hpRegenerated += Math.round(delta);
            } else if (delta < -0.01f) {
                // Fallback if the damage mixin did not fire for this hit.
                Long eventAt = lastDamageEventMs.get(name);
                if (hasAttacker && (eventAt == null || System.currentTimeMillis() - eventAt > 150L)) {
                    damageReceived += Math.round(-delta);
                }
                if (health >= 0.999f && health <= 1.001f && previous > 1.0f
                        && Boolean.TRUE.equals(hadTotem) && !offhandTotem) {
                    totems++;
                }
            }
        }
    }

    /**
     * Counts the literal command path only (arguments stop it), e.g.
     * {@code pvpbot faction create} or {@code pvpbot bot-management attack}.
     */
    public static void recordParsedCommand(ParseResults<?> parse) {
        if (DISABLED || parse == null) return;
        try {
            StringBuilder path = new StringBuilder();
            for (ParsedCommandNode<?> parsed : parse.getContext().getNodes()) {
                CommandNode<?> node = parsed.getNode();
                if (node instanceof ArgumentCommandNode) break;
                String name = node.getName();
                if (name == null || name.isEmpty()) continue;
                if (path.length() == 0) {
                    if (!"pvpbot".equalsIgnoreCase(name)) return;
                }
                if (path.length() > 0) path.append(' ');
                path.append(name);
            }
            if (path.length() == 0) return;
            synchronized (LOCK) {
                commandUsage.merge(path.toString(), 1, Integer::sum);
            }
        } catch (RuntimeException ignored) {
            // A malformed parse must never break command execution.
        }
    }

    private static void sendHeartbeat(MinecraftServer server) {
        if (serverId == null) return;

        int bots = BotManager.getBotCount();
        int players = 0;
        for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
            if (!BotManager.isBot(player.getName().getString())) players++;
        }

        // Core counters ride on every heartbeat; the heavier "more stats" block goes every 15 s.
        long now = System.currentTimeMillis();
        boolean extra = now - lastExtraAt >= EXTRA_INTERVAL_MS;

        StringBuilder body = new StringBuilder(512);
        body.append("{\"id\":\"").append(serverId)
                .append("\",\"project\":\"pvpbot\"")
                .append(",\"type\":\"").append(server.isDedicated() ? "dedicated" : "singleplayer")
                .append("\",\"players\":").append(players)
                .append(",\"bots\":").append(bots)
                .append(",\"maxPlayers\":").append(server.getPlayerManager().getMaxPlayerCount())
                .append(",\"online\":true");

        synchronized (LOCK) {
            body.append(",\"botsKilled\":").append(kills)
                .append(",\"botsDied\":").append(deaths)
                .append(",\"damageDealt\":").append(damageDealt)
                .append(",\"damageReceived\":").append(damageReceived)
                .append(",\"botsSpawned\":").append(spawned)
                .append(",\"factionsCreated\":").append(factions)
                .append(",\"totemsUsed\":").append(totems);
            for (Map.Entry<String, Integer> entry : commandUsage.entrySet()) {
                body.append(",\"c_").append(escapeKey(entry.getKey())).append("\":").append(entry.getValue());
            }
            for (Map.Entry<String, Integer> entry : nameUsage.entrySet()) {
                body.append(",\"n_").append(escapeKey(entry.getKey())).append("\":").append(entry.getValue());
            }
            kills = deaths = damageDealt = damageReceived = spawned = factions = totems = 0;
            commandUsage.clear();
            nameUsage.clear();
            if (extra) {
                lastExtraAt = now;
                body.append(",\"cobwebsPlaced\":").append(cobwebs)
                    .append(",\"smashAttacks\":").append(smashAttacks)
                    .append(",\"goldenApples\":").append(goldenApples)
                    .append(",\"enchantedGoldenApples\":").append(enchantedGoldenApples)
                    .append(",\"hpRegenerated\":").append(hpRegenerated)
                    .append(",\"potionsUsed\":").append(potionsUsed);
                cobwebs = smashAttacks = goldenApples = enchantedGoldenApples = hpRegenerated = potionsUsed = 0;
            }
        }
        body.append('}');

        post(body.toString());
    }

    private static void sendOfflineHeartbeat() {
        if (serverId == null) return;
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        try {
            client.send(request("{\"id\":\"" + serverId + "\",\"project\":\"pvpbot\",\"online\":false}"),
                    HttpResponse.BodyHandlers.discarding());
        } catch (IOException exception) {
            Pvp_bot.LOGGER.debug("Anonymous stats offline heartbeat failed: " + exception.getMessage());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        } finally {
            client.shutdownNow();
        }
    }

    private static void post(String body) {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        client.sendAsync(request(body), HttpResponse.BodyHandlers.discarding())
                .whenComplete((response, error) -> {
                    if (error != null) {
                        warn("Anonymous stats heartbeat failed: " + error.getMessage());
                    } else if (response.statusCode() < 200 || response.statusCode() >= 300) {
                        warn("Anonymous stats returned HTTP " + response.statusCode());
                    }
                    client.shutdownNow();
                });
    }

    private static HttpRequest request(String body) {
        return HttpRequest.newBuilder(URI.create(ENDPOINT))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .header("User-Agent", "PVP-Bot")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
    }

    private static String escapeKey(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String loadOrCreateId() {
        Path path = FabricLoader.getInstance().getConfigDir().resolve(ID_FILE_NAME);
        try {
            if (Files.isRegularFile(path)) {
                String existing = Files.readString(path, StandardCharsets.UTF_8).trim();
                if (ID_PATTERN.matcher(existing).matches()) return existing;
            }
            String created = UUID.randomUUID().toString().replace("-", "");
            Files.createDirectories(path.getParent());
            Files.writeString(path, created, StandardCharsets.UTF_8);
            return created;
        } catch (IOException exception) {
            Pvp_bot.LOGGER.warn("Could not read/write the anonymous stats id: {}", exception.getMessage());
            return UUID.randomUUID().toString().replace("-", "");
        }
    }

    private static void warn(String message) {
        if (WARNED.compareAndSet(false, true)) {
            Pvp_bot.LOGGER.warn(message);
        } else {
            Pvp_bot.LOGGER.debug(message);
        }
    }
}
