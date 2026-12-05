package studio.polaroid.polaroiddragon.manager;

import studio.polaroid.polaroiddragon.PolaroidDragon;
import studio.polaroid.polaroiddragon.hook.FancyNpcsHook;
import studio.polaroid.polaroiddragon.hook.MythicMobsHook;
import studio.polaroid.polaroiddragon.util.ColorUtil;
import studio.polaroid.polaroiddragon.util.NotificationSender;
import studio.polaroid.polaroiddragon.util.TimeUtil;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import net.kyori.adventure.bossbar.BossBar;
import org.bukkit.entity.EnderDragon;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

public class DragonManager {

    /**
     * Persistent tag written on every dragon this plugin spawns. Only a dragon
     * carrying it may be adopted on startup, so the vanilla End dragon (or any
     * dragon spawned by another plugin) can never hijack the event scheduler.
     */
    private static final String EVENT_DRAGON_TAG = "event_dragon";

    /** Upper bound for {@code event.timeout-minutes}: one day. */
    private static final int MAX_TIMEOUT_MINUTES = 24 * 60;

    private final PolaroidDragon plugin;
    private final NamespacedKey eventDragonKey;
    private final DamageTracker damageTracker;
    private final ScheduleManager scheduleManager;
    private final StatsManager statsManager;
    private final PendingRewardManager pendingRewardManager;
    private final EconomyManager economyManager;
    private final DiscordWebhookManager discordWebhookManager;

    // Event state is written on the main thread but read from PlaceholderAPI,
    // which scoreboard and tab plugins routinely evaluate off the main thread.
    // Without volatile there is no happens-before edge and an async reader can
    // observe a stale value indefinitely. DamageTracker is concurrent for the
    // same reason.
    private volatile UUID activeDragonUUID   = null;
    private volatile boolean eventActive     = false;
    private volatile boolean countdownActive = false;

    /**
     * Guards {@link #handleEventEnd}. Reward payout must run exactly once per
     * event: the timeout task, the death listener and an admin stop can all
     * reach it, and paying twice duplicates money and reward commands.
     */
    private final AtomicBoolean endingEvent = new AtomicBoolean(false);

    private BossBar bossBar          = null;
    private BukkitTask countdownTask = null;
    private BukkitTask scheduleTask  = null;
    private BukkitTask bossBarTask   = null;
    private BukkitTask timeoutTask   = null;

    private volatile int countdownSeconds = 0;

    /** Survives a restart mid-fight: the damage ledger and the event deadline. */
    private final EventStateStore eventStateStore;

    /** Remembers the last killer and the last top damager across events and restarts. */
    private final HunterStore hunterStore;

    /**
     * Optional FancyNpcs integration. Null whenever FancyNpcs is absent, which
     * keeps every FancyNpcs class off this plugin's loading path entirely.
     */
    private volatile FancyNpcsHook fancyNpcsHook = null;

    /** Absolute event deadline, epoch millis. 0 when no timeout is configured. */
    private volatile long eventDeadlineMillis = 0L;

    // Dragon health snapshot, refreshed by the boss bar task. Placeholders read
    // this instead of touching the world entity list from an async thread.
    private volatile double cachedHealth    = 0.0;
    private volatile double cachedMaxHealth = 0.0;

    public DragonManager(PolaroidDragon plugin, StatsManager statsManager, PendingRewardManager pendingRewardManager, EconomyManager economyManager, DiscordWebhookManager discordWebhookManager) {
        this.plugin = plugin;
        this.eventDragonKey = new NamespacedKey(plugin, EVENT_DRAGON_TAG);
        this.statsManager = statsManager;
        this.pendingRewardManager = pendingRewardManager;
        this.economyManager = economyManager;
        this.discordWebhookManager = discordWebhookManager;
        this.damageTracker = new DamageTracker();
        this.scheduleManager = new ScheduleManager(plugin);
        this.eventStateStore = new EventStateStore(plugin);
        this.hunterStore = new HunterStore(plugin);
    }

    /** Remembered hunters, read by the placeholders and by the NPC refresh. */
    public HunterStore getHunterStore() { return hunterStore; }

    /** Installed from onEnable only when FancyNpcs is present. */
    public void setFancyNpcsHook(FancyNpcsHook hook) { this.fancyNpcsHook = hook; }

    // ─────────────────────────────────────────────
    //  STARTUP SCAN
    // ─────────────────────────────────────────────

    /**
     * Adopts a previously spawned event dragon after a restart.
     *
     * <p>Only a dragon carrying this plugin's persistent tag is adopted. Adopting
     * any {@link LivingEntity} would claim the vanilla End dragon and leave
     * {@code eventActive} stuck at true, which permanently suppresses the
     * scheduler.
     */
    public void scanExistingDragon() {
        World world = getConfiguredWorld();
        if (world == null) return;

        for (LivingEntity dragon : world.getLivingEntities()) {
            if (!isTaggedEventDragon(dragon)) continue;
            activeDragonUUID = dragon.getUniqueId();
            eventActive = true;
            endingEvent.set(false);

            int restored = restoreEventState(dragon.getUniqueId());

            setupBossBar(dragon);
            plugin.getLogger().info("Tagged event dragon found after restart (UUID: "
                    + activeDragonUUID + "). Event resumed with "
                    + restored + " participant(s) restored.");
            return;
        }

        // No dragon to adopt, so a leftover snapshot describes an event that is
        // already gone.
        eventStateStore.clear();
    }

    /**
     * Rebuilds the damage ledger and the remaining deadline after a restart.
     *
     * @return how many participants were restored
     */
    private int restoreEventState(UUID dragonUuid) {
        EventStateStore.Snapshot snapshot = eventStateStore.load();

        if (snapshot == null || !dragonUuid.equals(snapshot.dragonUuid)) {
            // Snapshot belongs to a different event; start this one clean and
            // arm a fresh timeout.
            damageTracker.reset();
            scheduleTimeout();
            return 0;
        }

        for (Map.Entry<UUID, Double> entry : snapshot.damage.entrySet()) {
            damageTracker.restore(entry.getKey(), snapshot.names.get(entry.getKey()), entry.getValue());
        }

        // Resume the original deadline instead of arming a full new timeout,
        // which would let a restart extend the event indefinitely.
        resumeTimeout(snapshot.deadlineEpochMillis);
        return snapshot.damage.size();
    }

    /** True when the entity carries the persistent tag written by {@link #spawnDragon()}. */
    private boolean isTaggedEventDragon(Entity entity) {
        return entity.getPersistentDataContainer().has(eventDragonKey, PersistentDataType.BYTE);
    }

    // ─────────────────────────────────────────────
    //  TIMEZONE SCHEDULER
    // ─────────────────────────────────────────────

    public void scheduleNextEvent() {
        if (!plugin.getConfig().getBoolean("event.auto-spawn")) return;

        cancelScheduleTask();
        scheduleManager.computeNextEvent();

        if (!scheduleManager.hasNextEvent()) {
            plugin.getLogger().warning("No valid entries in event.schedule.");
            return;
        }

        plugin.getLogger().info("Next event: " + scheduleManager.getNextFullString()
                + " (in " + TimeUtil.format(scheduleManager.getSecondsUntilNext()) + ")");

        // Checks every 20 seconds whether the event is due.
        // More reliable than runTaskLater with millions of ticks.
        scheduleTask = new BukkitRunnable() {
            @Override
            public void run() {
                if (isAnyEventRunning()) return; // an event is already running, wait

                long seconds = scheduleManager.getSecondsUntilNext();

                if (seconds > 0) return; // not due yet

                // The time has come — cancel this task and start
                cancel();
                scheduleTask = null;

                int minPlayers = plugin.getConfig().getInt("event.min-players", 1);
                int online = Bukkit.getOnlinePlayers().size();
                if (online < minPlayers) {
                    plugin.getLogger().info("Not enough players ("
                            + online + "/" + minPlayers
                            + "). Event postponed to the next scheduled time.");
                    // Reschedule first so the notice can name the next attempt.
                    scheduleNextEvent();
                    Map<String, String> ph = new HashMap<>();
                    ph.put("%online%", String.valueOf(online));
                    ph.put("%required%", String.valueOf(minPlayers));
                    ph.put("%next_event%", scheduleManager.getNextFullString());
                    NotificationSender.send(plugin.getConfig(), "phases.not-enough-players.notification", ph);
                    return;
                }

                startCountdown();
            }
        }.runTaskTimer(plugin, 0L, 400L); // every 20 seconds
    }

    /**
     * Reapplies the schedule after a /reload: when auto-spawn is enabled it
     * (re)starts scheduleTask with the updated config; when it was disabled,
     * it cancels it.
     */
    public void reschedule() {
        if (plugin.getConfig().getBoolean("event.auto-spawn")) {
            scheduleNextEvent();
        } else {
            cancelScheduleTask();
            scheduleManager.computeNextEvent();
        }
    }

    /** Reloads webhook.yml. Called from /polaroiddragon reload. */
    public void reloadWebhook() {
        discordWebhookManager.reload();
    }

    // ─────────────────────────────────────────────
    //  COUNTDOWN
    // ─────────────────────────────────────────────

    public void startCountdown() {
        if (isAnyEventRunning()) {
            plugin.getLogger().warning("startCountdown() ignored: an event or countdown is already running.");
            return;
        }

        cancelCountdown();
        countdownActive = true;
        countdownSeconds = plugin.getConfig().getInt("event.countdown-seconds", 300);
        List<Integer> notifyAt = plugin.getConfig().getIntegerList("phases.countdown.notification-at");

        countdownTask = new BukkitRunnable() {
            @Override
            public void run() {
                if (countdownSeconds <= 0) {
                    cancel();
                    countdownActive = false;
                    spawnDragon();
                    return;
                }
                if (notifyAt.contains(countdownSeconds)) {
                    Map<String, String> ph = new HashMap<>();
                    ph.put("%remaining_time%", TimeUtil.format(countdownSeconds));
                    NotificationSender.send(plugin.getConfig(), "phases.countdown.notification", ph);
                }
                countdownSeconds--;
            }
        }.runTaskTimer(plugin, 0L, 20L);
    }

    // ─────────────────────────────────────────────
    //  SPAWN
    // ─────────────────────────────────────────────

    public void spawnDragon() {
        if (isAnyEventRunning()) {
            plugin.getLogger().warning("spawnDragon() ignored: an event or countdown is already running.");
            return;
        }

        World world = getConfiguredWorld();
        if (world == null) {
            plugin.getLogger().severe("The world '" + plugin.getConfig().getString("dragon.world")
                    + "' does not exist; the event cannot start.");
            scheduleNextEvent();
            return;
        }

        double x = plugin.getConfig().getDouble("dragon.spawn-x", 0);
        double y = plugin.getConfig().getDouble("dragon.spawn-y", 100);
        double z = plugin.getConfig().getDouble("dragon.spawn-z", 0);

        // A y outside the world bounds makes world.spawn throw, which would
        // abort the event with a stack trace instead of a readable warning.
        double minY = world.getMinHeight();
        double maxY = world.getMaxHeight() - 1;
        if (y < minY || y > maxY) {
            double clamped = Math.min(Math.max(y, minY), maxY);
            plugin.getLogger().warning("dragon.spawn-y (" + y + ") is outside the world bounds ["
                    + minY + ", " + maxY + "]; using " + clamped + ".");
            y = clamped;
        }

        // Bukkit throws for a non-positive or absurd max health, which would
        // leave a half-configured dragon in the world mid-spawn.
        double configuredHealth = plugin.getConfig().getDouble("dragon.health", 400.0);
        if (configuredHealth <= 0 || !Double.isFinite(configuredHealth)) {
            plugin.getLogger().warning("dragon.health (" + configuredHealth
                    + ") must be a positive number; using 400.");
            configuredHealth = 400.0;
        }
        final double health = configuredHealth;

        LivingEntity boss = null;
        String mythicMobId = plugin.getConfig().getString("dragon.mythic-mob", "").trim();
        if (!mythicMobId.isBlank()) {
            if (MythicMobsHook.isAvailable()) {
                double level = Math.max(1.0, plugin.getConfig().getDouble("dragon.mythic-mob-level", 1.0));
                boss = MythicMobsHook.spawn(mythicMobId, new Location(world, x, y, z), level, plugin.getLogger());
                if (boss == null) {
                    plugin.getLogger().severe("MythicMob '" + mythicMobId
                            + "' could not be spawned; falling back to the vanilla Ender Dragon.");
                } else {
                    // MythicMobs owns health and name. The tag is all this plugin adds,
                    // so a restart can adopt the boss.
                    boss.getPersistentDataContainer().set(eventDragonKey, PersistentDataType.BYTE, (byte) 1);
                }
            } else {
                plugin.getLogger().warning("dragon.mythic-mob is '" + mythicMobId
                        + "' but MythicMobs is not installed or enabled; falling back to the vanilla Ender Dragon.");
            }
        }

        if (boss == null) {
            boss = spawnVanillaDragon(world, x, y, z, health);
            if (boss == null) {
                scheduleNextEvent();
                return;
            }
        }

        // A dragon spawned outside a DragonBattle starts in HOVER, which is
        // literally "stay put": it hangs motionless until something knocks it
        // out of that phase, such as taking a hit. Players arriving at a
        // scheduled event would find a frozen boss, and an event where nobody
        // throws the first punch could time out without a fight. CIRCLING is
        // the phase the vanilla battle uses to make the dragon fly and hunt.
        //
        // Adopting the world's DragonBattle instead is not an option: there is
        // one per End world, it is obtained rather than created, and it exposes
        // no way to hand it a dragon we spawned — its initiateRespawn() summons
        // its own vanilla dragon, without our health, name or event tag.
        if (boss instanceof EnderDragon enderDragon) {
            enderDragon.setPhase(EnderDragon.Phase.CIRCLING);
        }

        activeDragonUUID = boss.getUniqueId();
        eventActive = true;
        // Re-arm the payout guard for this new event.
        endingEvent.set(false);
        damageTracker.reset();
        eventStateStore.clear();

        setupBossBar(boss);
        scheduleTimeout();
        // Persist the deadline now, so a restart resumes the remaining time
        // instead of arming a fresh full timeout.
        persistEventState();
        NotificationSender.send(plugin.getConfig(), "phases.spawn.notification", new HashMap<>());
        discordWebhookManager.sendSpawn();
    }

    /**
     * Spawns the vanilla Ender Dragon with the configured health and name, tagged as the
     * event dragon. Returns null, after logging, when the world refuses the spawn.
     */
    private LivingEntity spawnVanillaDragon(World world, double x, double y, double z, double health) {
        try {
            return world.spawn(new Location(world, x, y, z), EnderDragon.class, d -> {
                AttributeInstance maxHealth = d.getAttribute(Attribute.GENERIC_MAX_HEALTH);
                if (maxHealth != null) maxHealth.setBaseValue(health);
                d.setHealth(Math.min(health, maxHealthOf(d)));

                String rawName = plugin.getConfig().getString("dragon.name", "<dark_purple><bold>Ancestral Dragon");
                d.customName(ColorUtil.component(rawName));
                d.setCustomNameVisible(true);
                // Written before the entity is added to the world so a restart can
                // tell this dragon apart from the vanilla End dragon.
                d.getPersistentDataContainer().set(eventDragonKey, PersistentDataType.BYTE, (byte) 1);
            });
        } catch (Exception e) {
            plugin.getLogger().severe("Could not spawn the event dragon: " + e.getMessage());
            return null;
        }
    }

    /** Writes the current ledger and deadline so a restart can resume the fight. */
    public void persistEventState() {
        if (!eventActive || activeDragonUUID == null) return;
        eventStateStore.save(activeDragonUUID, damageTracker.snapshotDamage(),
                damageTracker.snapshotNames(), eventDeadlineMillis);
    }

    // ─────────────────────────────────────────────
    //  TIMEOUT
    // ─────────────────────────────────────────────

    private void scheduleTimeout() {
        cancelTimeout();
        int configured = plugin.getConfig().getInt("event.timeout-minutes", 0);
        if (configured <= 0) return;

        // A full day is already far beyond any sane event; anything larger just
        // pins a task for the server's lifetime.
        final int timeoutMinutes;
        if (configured > MAX_TIMEOUT_MINUTES) {
            plugin.getLogger().warning("event.timeout-minutes (" + configured
                    + ") is unreasonably large; capping at " + MAX_TIMEOUT_MINUTES + ".");
            timeoutMinutes = MAX_TIMEOUT_MINUTES;
        } else {
            timeoutMinutes = configured;
        }

        long durationMillis = (long) timeoutMinutes * 60_000L;
        eventDeadlineMillis = System.currentTimeMillis() + durationMillis;
        armTimeoutTask((long) timeoutMinutes * 60 * 20);
    }

    /**
     * Re-arms the timeout for the remaining time of a resumed event.
     *
     * <p>A deadline already in the past ends the event on the next tick rather
     * than being silently dropped.
     */
    private void resumeTimeout(long deadlineEpochMillis) {
        cancelTimeout();
        if (deadlineEpochMillis <= 0L) {
            // The interrupted event had no timeout configured.
            eventDeadlineMillis = 0L;
            return;
        }

        eventDeadlineMillis = deadlineEpochMillis;
        long remainingMillis = deadlineEpochMillis - System.currentTimeMillis();
        long remainingTicks = Math.max(1L, remainingMillis / 50L);
        plugin.getLogger().info("Resuming the event deadline; "
                + Math.max(0L, remainingMillis / 1000L) + "s remaining.");
        armTimeoutTask(remainingTicks);
    }

    private void armTimeoutTask(long delayTicks) {
        timeoutTask = new BukkitRunnable() {
            @Override
            public void run() {
                if (!eventActive) return;
                plugin.getLogger().info("Dragon timeout reached. Processing rewards.");
                LivingEntity dragon = getActiveDragon();
                handleEventEnd(dragon, null, true);
                if (dragon != null) dragon.remove();
            }
        }.runTaskLater(plugin, delayTicks);
    }

    // ─────────────────────────────────────────────
    //  BOSSBAR
    // ─────────────────────────────────────────────

    private void setupBossBar(LivingEntity dragon) {
        if (!plugin.getConfig().getBoolean("bossbar.enabled")) return;
        removeBossBar();

        BossBar.Color color = safeBarColor(plugin.getConfig().getString("bossbar.color", "PURPLE"));
        BossBar.Overlay overlay = safeBarOverlay(plugin.getConfig().getString("bossbar.style", "SEGMENTED_10"));

        // Read once. This task runs every second for the whole fight, and
        // re-reading plus re-parsing the title each tick was pure overhead.
        final String rawTitle = plugin.getConfig().getString("bossbar.title", "<dark_purple>Ancestral Dragon");

        // Adventure's BossBar takes a Component. The legacy Bukkit boss bar took
        // a String, so the configured gradient was flattened on its way to the
        // screen — the one place the Polaroid title still lost its styling.
        bossBar = BossBar.bossBar(ColorUtil.component(rawTitle), 1.0f, color, overlay);
        Bukkit.getOnlinePlayers().forEach(p -> p.showBossBar(bossBar));

        cachedHealth    = dragon.getHealth();
        cachedMaxHealth = maxHealthOf(dragon);

        bossBarTask = new BukkitRunnable() {
            private String lastRendered = null;

            @Override
            public void run() {
                LivingEntity d = getActiveDragon();
                if (d == null || !eventActive) { cancel(); return; }

                double health = d.getHealth();
                double maxHealth = maxHealthOf(d);

                // Publish for the placeholders, which run off the main thread and
                // must not walk the world entity list themselves.
                cachedHealth    = health;
                cachedMaxHealth = maxHealth;

                bossBar.progress(maxHealth > 0
                        ? (float) Math.max(0.0, Math.min(1.0, health / maxHealth))
                        : 0.0f);

                String raw = rawTitle
                        .replace("{current}", String.format("%.0f", health))
                        .replace("{max}",     String.format("%.0f", maxHealth));
                // Only re-parse when the rendered text actually changed.
                if (!raw.equals(lastRendered)) {
                    bossBar.name(ColorUtil.component(raw));
                    lastRendered = raw;
                }
            }
        }.runTaskTimer(plugin, 0L, 20L);
    }

    public void removeBossBar() {
        if (bossBarTask != null) { bossBarTask.cancel(); bossBarTask = null; }
        if (bossBar != null) {
            BossBar bar = bossBar;
            Bukkit.getOnlinePlayers().forEach(p -> p.hideBossBar(bar));
            bossBar = null;
        }
    }

    public void addPlayerToBossBar(Player player) {
        if (bossBar != null) player.showBossBar(bossBar);
    }

    // ─────────────────────────────────────────────
    //  DEATH / EVENT END
    // ─────────────────────────────────────────────

    /** Called from DragonDeathListener when the event dragon dies. */
    public void handleDragonDeath(LivingEntity dragon, Player killer) {
        if (!dragon.getUniqueId().equals(activeDragonUUID)) return;
        handleEventEnd(dragon, killer, false);
    }

    /**
     * Core end-of-event logic. Used both by a natural death and by a timeout.
     *
     * @param dragon   the dragon (may be null when it was already removed)
     * @param killer   the player who landed the final blow (null on timeout or with no killer)
     * @param timeout  true when the event ended because time ran out
     */
    private void handleEventEnd(LivingEntity dragon, Player killer, boolean timeout) {
        // Exactly once per event. The timeout task, the death listener and an
        // admin stop can all reach this; a second pass would pay every reward
        // and every command a second time.
        if (!endingEvent.compareAndSet(false, true)) return;

        eventActive      = false;
        activeDragonUUID = null;
        eventDeadlineMillis = 0L;
        cancelTimeout();
        removeBossBar();
        // The event is over; a leftover snapshot would be adopted on restart.
        eventStateStore.clear();

        List<Map.Entry<UUID, Double>> ranking = damageTracker.getRanking();
        int topSize = plugin.getConfig().getInt("event.top-size", 5);
        double minDamage = plugin.getConfig().getDouble("rewards.min-damage", 10.0);

        // Notification
        String phase = timeout ? "phases.timeout.notification" : "phases.death.notification";
        Map<String, String> ph = buildEndPlaceholders(ranking, topSize, killer);
        NotificationSender.send(plugin.getConfig(), phase, ph);
        if (timeout) {
            discordWebhookManager.sendTimeout(ph);
        } else {
            discordWebhookManager.sendDeath(ph);
        }

        // Position rewards (not subject to the min-damage restriction)
        Set<UUID> rewarded = givePositionRewards(ranking, topSize);

        // Kill bonus
        if (!timeout && killer != null && plugin.getConfig().getBoolean("rewards.kill-bonus.enabled")) {
            executeCommands(plugin.getConfig().getStringList("rewards.kill-bonus.commands"), killer.getName());
            giveMoney(killer, plugin.getConfig().getDouble("rewards.kill-bonus.money", 0));
        }

        // Participation — outside the top and above min-damage
        if (plugin.getConfig().getBoolean("rewards.participation.enabled")) {
            List<String> commands = plugin.getConfig().getStringList("rewards.participation.commands");
            double money = plugin.getConfig().getDouble("rewards.participation.money", 0);
            for (Map.Entry<UUID, Double> entry : ranking) {
                if (rewarded.contains(entry.getKey())) continue;
                if (entry.getValue() < minDamage) continue;
                UUID uuid = entry.getKey();
                Player p = Bukkit.getPlayer(uuid);
                if (p != null) {
                    executeCommands(commands, p.getName());
                } else {
                    pendingRewardManager.queue(uuid, damageTracker.getPlayerName(uuid), commands);
                }
                giveMoneyToUuid(uuid, p, money);
            }
        }

        // One disk write for the whole payout, instead of one per queued winner.
        pendingRewardManager.flush();

        // Record every participant in the Hall of Fame.
        for (Map.Entry<UUID, Double> entry : ranking) {
            statsManager.recordParticipation(
                    entry.getKey(),
                    damageTracker.getPlayerName(entry.getKey()),
                    entry.getValue()
            );
        }
        if (!ranking.isEmpty()) statsManager.flush();

        // Remember this event's hunters before the ledger is wiped: both names
        // are resolved through the tracker, which reset() is about to empty.
        // Each record is sticky and independent — an event without a killer or
        // without participants simply leaves that one record as it was.
        if (!timeout && killer != null) {
            hunterStore.recordKiller(killer.getUniqueId(), killer.getName());
        }
        if (!ranking.isEmpty()) {
            UUID topUuid = ranking.get(0).getKey();
            hunterStore.recordTopDamager(topUuid, damageTracker.getPlayerName(topUuid));
        }
        refreshHunterNpcs();

        damageTracker.reset();
        scheduleNextEvent();
    }

    // ─────────────────────────────────────────────
    //  REWARDS
    // ─────────────────────────────────────────────

    private Set<UUID> givePositionRewards(List<Map.Entry<UUID, Double>> ranking, int topSize) {
        Set<UUID> rewarded = new HashSet<>();
        for (int i = 1; i <= Math.min(topSize, ranking.size()); i++) {
            UUID uuid = ranking.get(i - 1).getKey();
            List<String> commands = plugin.getConfig().getStringList("rewards.positions." + i + ".commands");
            double money = plugin.getConfig().getDouble("rewards.positions." + i + ".money", 0);
            Player p = Bukkit.getPlayer(uuid);
            if (p != null) {
                executeCommands(commands, p.getName());
            } else {
                pendingRewardManager.queue(uuid, damageTracker.getPlayerName(uuid), commands);
            }
            giveMoneyToUuid(uuid, p, money);
            rewarded.add(uuid);
        }
        return rewarded;
    }

    /**
     * Points the configured NPCs at the currently remembered hunters.
     *
     * <p>Called at event end and once on a delayed startup task. Does nothing
     * when FancyNpcs is absent or the feature is switched off; an NPC whose
     * name is blank in config is skipped by the hook itself.
     */
    public void refreshHunterNpcs() {
        FancyNpcsHook hook = fancyNpcsHook;
        if (hook == null) return;
        if (!plugin.getConfig().getBoolean("npc.enabled", true)) return;

        applyHunterNpc(hook, "npc.last-killer", hunterStore.getLastKiller());
        applyHunterNpc(hook, "npc.top-damager", hunterStore.getTopDamager());
    }

    private void applyHunterNpc(FancyNpcsHook hook, String path, HunterStore.Hunter hunter) {
        // Never recorded yet: there is no name to show, so the NPC is left
        // exactly as the owner built it rather than blanked.
        if (hunter == null || hunter.name() == null) return;
        hook.apply(
                plugin.getConfig().getString(path + ".name", ""),
                hunter.name(),
                plugin.getConfig().getString(path + ".display", "")
        );
    }

    private Map<String, String> buildEndPlaceholders(List<Map.Entry<UUID, Double>> ranking,
                                                      int topSize, Player killer) {
        Map<String, String> ph = new HashMap<>();
        // These placeholders feed chat templates AND the Discord embed, so the
        // value has to be a plain string. Rendering to plain text rather than to
        // a legacy §-string keeps Discord from showing raw formatting codes.
        ph.put("%killer%", killer != null
                ? killer.getName()
                : plugin.getMessageManager().plainText("general.no-killer"));
        for (int i = 1; i <= topSize; i++) {
            if (i <= ranking.size()) {
                Map.Entry<UUID, Double> e = ranking.get(i - 1);
                ph.put("%top" + i + "_name%",   damageTracker.getPlayerName(e.getKey()));
                ph.put("%top" + i + "_damage%", String.format("%,.0f", e.getValue()));
            } else {
                ph.put("%top" + i + "_name%",   "-");
                ph.put("%top" + i + "_damage%", "0");
            }
        }
        return ph;
    }

    /**
     * Runs reward commands as console.
     *
     * <p>Each dispatch is guarded individually: one broken third-party command
     * used to abort the whole payout, costing every remaining player their
     * reward and their Hall of Fame entry.
     */
    private void executeCommands(List<String> commands, String playerName) {
        String safeName = sanitizeName(playerName);
        for (String cmd : commands) {
            try {
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd.replace("{player}", safeName));
            } catch (Exception e) {
                plugin.getLogger().warning("Reward command failed for " + safeName
                        + " ('" + cmd + "'): " + e.getMessage());
            }
        }
    }

    /**
     * Strips anything that could split or extend a console command.
     *
     * <p>Vanilla names are {@code [A-Za-z0-9_]}, but Bedrock/Geyser names carry
     * a prefix and offline-mode servers accept more, so a name is never pasted
     * into a command line unfiltered.
     */
    static String sanitizeName(String playerName) {
        if (playerName == null) return "";
        return playerName.replaceAll("[^A-Za-z0-9_.]", "");
    }

    private void giveMoney(Player player, double amount) {
        giveMoneyToUuid(player.getUniqueId(), player, amount);
    }

    private void giveMoneyToUuid(UUID uuid, Player onlinePlayer, double amount) {
        if (amount <= 0 || !economyManager.isEnabled()) return;

        // Every UUID here damaged the dragon this event, so its profile is
        // cached and getOfflinePlayer does not hit the network.
        boolean paid = economyManager.deposit(Bukkit.getOfflinePlayer(uuid), amount);
        // Telling a player they were paid when the deposit failed is worse than
        // saying nothing; the failure is already logged by EconomyManager.
        if (paid && onlinePlayer != null) {
            onlinePlayer.sendMessage(plugin.getMessageManager().component("rewards.money-received", Map.of(
                    "{amount}", economyManager.format(amount)
            )));
        }
    }

    // ─────────────────────────────────────────────
    //  DAMAGE
    // ─────────────────────────────────────────────

    public void registerDamage(Player player, double damage) {
        damageTracker.addDamage(player.getUniqueId(), player.getName(), damage);
    }

    /** Verifies by UUID that the dragon is the event dragon. */
    public boolean isEventDragon(LivingEntity dragon) {
        return eventActive && activeDragonUUID != null
                && dragon.getUniqueId().equals(activeDragonUUID);
    }

    // ─────────────────────────────────────────────
    //  STOP
    // ─────────────────────────────────────────────

    /**
     * Stops the running event and removes the dragon entity.
     *
     * <p>Leaving the entity alive would make it untracked yet still tagged, so
     * the next startup scan would re-adopt it and resume a dead event.
     */
    public void stopEvent() {
        // Resolve the entity before the UUID is cleared, otherwise it is unreachable.
        LivingEntity dragon = getActiveDragon();

        // Clear the state BEFORE removing the entity. Removing a dragon can
        // surface a death event, and a listener that still saw eventActive ==
        // true would pay out full rewards for an event an admin just cancelled.
        eventActive      = false;
        countdownActive  = false;
        countdownSeconds = 0;
        activeDragonUUID = null;
        eventDeadlineMillis = 0L;
        // A stopped event pays nothing, so the next event starts from a clean guard.
        endingEvent.set(false);
        eventStateStore.clear();

        if (dragon != null) {
            dragon.remove();
        }
        damageTracker.reset();
        removeBossBar();
        cancelCountdown();
        cancelTimeout();
    }

    /**
     * Shutdown path. Cancels every scheduled task and clears the boss bar, but
     * deliberately leaves the dragon entity and the event flags alone: the
     * tagged dragon is what {@link #scanExistingDragon()} adopts on the next
     * startup to resume the event.
     */
    public void cancelAll() {
        // Capture the ledger before the tasks die: the dragon entity survives
        // the restart, so the damage accumulated so far must survive with it.
        persistEventState();
        removeBossBar();
        cancelCountdown();
        cancelTimeout();
        cancelScheduleTask();
    }

    private void cancelCountdown()    { if (countdownTask != null) { countdownTask.cancel(); countdownTask = null; } }
    private void cancelScheduleTask() { if (scheduleTask  != null) { scheduleTask.cancel();  scheduleTask  = null; } }
    private void cancelTimeout()      { if (timeoutTask   != null) { timeoutTask.cancel();   timeoutTask   = null; } }

    // ─────────────────────────────────────────────
    //  GETTERS
    // ─────────────────────────────────────────────

    public boolean isEventActive()          { return eventActive; }
    public boolean isCountdownActive()      { return countdownActive; }
    public boolean isAnyEventRunning()      { return eventActive || countdownActive; }
    public DamageTracker getDamageTracker() { return damageTracker; }
    public ScheduleManager getScheduleManager() { return scheduleManager; }
    public int getCountdownSeconds()        { return countdownSeconds; }

    /**
     * Max health read from the attribute. {@code LivingEntity.getMaxHealth()} is
     * deprecated in the Paper API; the attribute is its replacement and holds the
     * same value. Returns 0 when the entity has no max health attribute.
     */
    public static double maxHealthOf(LivingEntity entity) {
        AttributeInstance maxHealth = entity.getAttribute(Attribute.GENERIC_MAX_HEALTH);
        return maxHealth != null ? maxHealth.getValue() : 0.0;
    }

    /**
     * Resolves the active dragon by UUID. Does not change event state.
     *
     * <p>Main thread only: it touches live entity state. Async callers such as
     * PlaceholderAPI must read {@link #getCachedHealth()} instead.
     */
    public LivingEntity getActiveDragon() {
        UUID uuid = activeDragonUUID;
        if (uuid == null) return null;
        // O(1) on Paper. Scanning every living entity in the world ran once per
        // second from the boss bar task plus once per menu build.
        Entity entity = Bukkit.getEntity(uuid);
        return entity instanceof LivingEntity living ? living : null;
    }

    /** Dragon health as of the last boss bar tick. Safe to read from any thread. */
    public double getCachedHealth() { return cachedHealth; }

    /** Dragon max health as of the last boss bar tick. Safe to read from any thread. */
    public double getCachedMaxHealth() { return cachedMaxHealth; }

    private World getConfiguredWorld() {
        return Bukkit.getWorld(plugin.getConfig().getString("dragon.world", "world_the_end"));
    }

    private BossBar.Color safeBarColor(String v) {
        if (v == null) return BossBar.Color.PURPLE;
        try {
            return BossBar.Color.valueOf(v.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            plugin.getLogger().warning("Unknown bossbar.color '" + v + "'; using PURPLE.");
            return BossBar.Color.PURPLE;
        }
    }

    /**
     * Maps the configured style to an Adventure overlay.
     *
     * <p>Existing configs hold Bukkit's names ({@code SOLID}, {@code SEGMENTED_10}),
     * so those keep working; Adventure's own names are accepted too. Changing the
     * config would have silently reset every server's boss bar style.
     */
    private BossBar.Overlay safeBarOverlay(String v) {
        if (v == null) return BossBar.Overlay.NOTCHED_10;

        String value = v.trim().toUpperCase(Locale.ROOT);
        String adventureName = switch (value) {
            case "SOLID"         -> "PROGRESS";
            case "SEGMENTED_6"   -> "NOTCHED_6";
            case "SEGMENTED_10"  -> "NOTCHED_10";
            case "SEGMENTED_12"  -> "NOTCHED_12";
            case "SEGMENTED_20"  -> "NOTCHED_20";
            default              -> value;
        };

        try {
            return BossBar.Overlay.valueOf(adventureName);
        } catch (IllegalArgumentException e) {
            plugin.getLogger().warning("Unknown bossbar.style '" + v + "'; using SEGMENTED_10.");
            return BossBar.Overlay.NOTCHED_10;
        }
    }
}
