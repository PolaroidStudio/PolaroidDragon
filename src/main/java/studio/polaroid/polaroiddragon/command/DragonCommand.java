package studio.polaroid.polaroiddragon.command;

import studio.polaroid.polaroiddragon.PolaroidDragon;
import studio.polaroid.polaroiddragon.gui.DragonMenu;
import studio.polaroid.polaroiddragon.gui.DragonMenuHolder;
import studio.polaroid.polaroiddragon.manager.DamageTracker;
import studio.polaroid.polaroiddragon.manager.DragonManager;
import studio.polaroid.polaroiddragon.manager.MessageManager;
import studio.polaroid.polaroiddragon.manager.StatsManager;
import studio.polaroid.polaroiddragon.util.SpawnPointWriter;
import studio.polaroid.polaroiddragon.util.TimeUtil;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.util.StringUtil;
import org.jetbrains.annotations.NotNull;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public class DragonCommand implements CommandExecutor, TabCompleter {

    /** Base node for the informational subcommands. Declared default: true. */
    private static final String USE_PERMISSION = "polaroiddragon.use";

    /**
     * Subcommand argument selecting the current event ranking instead of the
     * Hall of Fame. Both spellings are accepted: the plugin ships an English
     * locale, so an English operator must not have to type a Spanish word.
     */
    private static final List<String> EVENT_SCOPE_ALIASES = List.of("event", "evento");

    private final PolaroidDragon plugin;
    private final DragonManager dragonManager;
    private final StatsManager statsManager;
    private final MessageManager messages;
    private final DragonMenu dragonMenu;

    public DragonCommand(PolaroidDragon plugin, DragonManager dragonManager, StatsManager statsManager, DragonMenu dragonMenu) {
        this.plugin = plugin;
        this.dragonManager = dragonManager;
        this.statsManager = statsManager;
        this.messages = plugin.getMessageManager();
        this.dragonMenu = dragonMenu;
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {

        if (args.length == 0) { sendHelp(sender); return true; }

        // Locale.ROOT: under a Turkish locale "INFO".toLowerCase() yields "ınfo"
        // and every subcommand silently stops matching.
        switch (args[0].toLowerCase(Locale.ROOT)) {

            case "start" -> {
                if (!sender.hasPermission("polaroiddragon.admin.start")) { noPerms(sender); return true; }
                if (dragonManager.isAnyEventRunning()) {
                    sender.sendMessage(messages.component(dragonManager.isEventActive()
                            ? "event.already-active"
                            : "event.countdown-in-progress"));
                    return true;
                }
                dragonManager.startCountdown();
                sender.sendMessage(messages.component("event.countdown-started"));
            }

            case "spawn" -> {
                if (!sender.hasPermission("polaroiddragon.admin.spawn")) { noPerms(sender); return true; }
                if (dragonManager.isAnyEventRunning()) {
                    sender.sendMessage(messages.component(dragonManager.isEventActive()
                            ? "event.already-active"
                            : "event.countdown-in-progress"));
                    return true;
                }
                dragonManager.spawnDragon();
                sender.sendMessage(messages.component("event.dragon-spawned"));
            }

            case "stop" -> {
                if (!sender.hasPermission("polaroiddragon.admin.stop")) { noPerms(sender); return true; }
                if (!dragonManager.isAnyEventRunning()) {
                    sender.sendMessage(messages.component("event.no-event-or-countdown")); return true;
                }
                dragonManager.stopEvent();
                sender.sendMessage(messages.component("event.event-stopped"));
            }

            case "top" -> {
                if (!sender.hasPermission(USE_PERMISSION)) { noPerms(sender); return true; }
                boolean eventScope = args.length >= 2 && isEventScope(args[1]);
                if (sender instanceof Player player) {
                    DragonMenuHolder.View view = eventScope
                            ? DragonMenuHolder.View.TOP_EVENT
                            : DragonMenuHolder.View.HALL_OF_FAME;
                    player.openInventory(dragonMenu.build(view, player));
                } else if (eventScope) {
                    sendCurrentEventTop(sender);
                } else {
                    sendHallOfFame(sender);
                }
            }

            case "info" -> {
                if (!sender.hasPermission(USE_PERMISSION)) { noPerms(sender); return true; }
                if (sender instanceof Player player) {
                    player.openInventory(dragonMenu.build(DragonMenuHolder.View.INFO, player));
                } else {
                    sendInfoChat(sender);
                }
            }

            case "placeholders" -> {
                if (!sender.hasPermission(USE_PERMISSION)) { noPerms(sender); return true; }
                sendPlaceholders(sender);
            }

            case "setspawn" -> {
                if (!sender.hasPermission("polaroiddragon.admin.setspawn")) { noPerms(sender); return true; }
                if (!(sender instanceof Player player)) {
                    sender.sendMessage(messages.component("general.players-only")); return true;
                }
                setSpawnHere(player);
            }

            case "reload" -> {
                if (!sender.hasPermission("polaroiddragon.admin.reload")) { noPerms(sender); return true; }
                plugin.updateBundledFile("config.yml", Set.of("rewards.positions"));
                plugin.reloadConfig();
                messages.reload();
                plugin.getMenuConfig().reload();
                dragonManager.reschedule();
                dragonManager.reloadWebhook();
                sender.sendMessage(messages.component("general.config-reloaded"));
            }

            default -> sendHelp(sender);
        }

        return true;
    }

    // ─────────────────────────────────────────────
    //  SET SPAWN
    // ─────────────────────────────────────────────

    /**
     * Stores the player's current position as the dragon's spawn point.
     *
     * <p>The file is edited through {@link SpawnPointWriter} rather than
     * {@code plugin.saveConfig()}: see that class for why a full save would
     * reformat a config.yml the server owner still has to read. Because that
     * writer only touches the file, the running config is updated separately —
     * {@link DragonManager#spawnDragon()} reads these four keys from
     * {@code plugin.getConfig()} every time it runs, so setting them in memory
     * is what makes the new point take effect without a manual reload.
     */
    private void setSpawnHere(Player player) {
        Location location = player.getLocation();
        World world = location.getWorld();

        // Centre the dragon on the block the player is standing on. A player
        // stands at an arbitrary point inside their block, and a spawn point
        // that drifts by a few tenths every time the command is run reads as a
        // bug; the block centre is reproducible and is what a builder means by
        // "here". Y is kept as-is, because the height the player is hovering at
        // is a deliberate choice, not an accident of where they stood.
        double x = location.getBlockX() + 0.5;
        double y = location.getY();
        double z = location.getBlockZ() + 0.5;

        Path configFile = new File(plugin.getDataFolder(), "config.yml").toPath();
        try {
            if (!SpawnPointWriter.write(configFile, world.getName(), x, y, z)) {
                plugin.getLogger().warning("config.yml has no dragon.world / dragon.spawn-x / "
                        + "spawn-y / spawn-z under a top-level 'dragon:' section; the spawn point "
                        + "was not saved.");
                player.sendMessage(messages.component("event.spawn-point-save-failed"));
                return;
            }
        } catch (IOException e) {
            plugin.getLogger().severe("Could not write config.yml: " + e.getMessage());
            player.sendMessage(messages.component("event.spawn-point-save-failed"));
            return;
        }

        // The file is now correct; mirror it into the loaded config so the very
        // next spawn uses it. A full reloadConfig() would also work but would
        // throw away any other unsaved runtime change, so set only these four.
        plugin.getConfig().set("dragon.world", world.getName());
        plugin.getConfig().set("dragon.spawn-x", x);
        plugin.getConfig().set("dragon.spawn-y", y);
        plugin.getConfig().set("dragon.spawn-z", z);

        Map<String, String> placeholders = Map.of(
                "%world%", world.getName(),
                "%x%", SpawnPointWriter.format(x),
                "%y%", SpawnPointWriter.format(y),
                "%z%", SpawnPointWriter.format(z));
        player.sendMessage(messages.component("event.spawn-point-set", placeholders));

        // Two warnings rather than a block: both situations are legal, and an
        // admin who is testing deliberately should not have to fight the plugin.
        if (world.getEnvironment() != World.Environment.THE_END) {
            player.sendMessage(messages.component("event.spawn-point-not-end"));
        }
        if (dragonManager.isAnyEventRunning()) {
            // The dragon already in the world keeps its position; only the next
            // event reads the config. Saying so avoids a bug report.
            player.sendMessage(messages.component("event.spawn-point-event-running"));
        }
    }

    // ─────────────────────────────────────────────
    //  INFO (console)
    // ─────────────────────────────────────────────

    private void sendInfoChat(CommandSender sender) {
        sender.sendMessage(messages.component("info.title"));
        if (dragonManager.isEventActive()) {
            sender.sendMessage(messages.component("info.status-active"));
            LivingEntity d = dragonManager.getActiveDragon();
            if (d != null) {
                sender.sendMessage(messages.component("info.hp", Map.of(
                        "{current}", String.format("%.0f", d.getHealth()),
                        "{max}", String.format("%.0f", DragonManager.maxHealthOf(d))
                )));
            }
            sender.sendMessage(messages.component("info.participants", Map.of(
                    "{count}", String.valueOf(dragonManager.getDamageTracker().getParticipantCount())
            )));
        } else if (dragonManager.isCountdownActive()) {
            sender.sendMessage(messages.component("info.status-countdown"));
            sender.sendMessage(messages.component("info.time-remaining", Map.of(
                    "{time}", TimeUtil.format(dragonManager.getCountdownSeconds())
            )));
        } else {
            sender.sendMessage(messages.component("info.status-inactive"));
            sender.sendMessage(messages.component("info.next-event", Map.of(
                    "{next}", dragonManager.getScheduleManager().getNextFullString(),
                    "{time}", TimeUtil.format(dragonManager.getScheduleManager().getSecondsUntilNext())
            )));
        }
    }

    // ─────────────────────────────────────────────
    //  CURRENT EVENT TOP
    // ─────────────────────────────────────────────

    private void sendCurrentEventTop(CommandSender sender) {
        sender.sendMessage(messages.component("top.title"));
        if (!dragonManager.isEventActive()) {
            sender.sendMessage(messages.component("top.no-event-active"));
            return;
        }
        DamageTracker tracker = dragonManager.getDamageTracker();
        List<Map.Entry<UUID, Double>> ranking = tracker.getRanking();

        if (ranking.isEmpty()) {
            sender.sendMessage(messages.component("top.no-damage-yet"));
            return;
        }

        // Honour the configured top size instead of a second hardcoded limit.
        int topSize = plugin.getConfig().getInt("event.top-size", 5);
        int limit = Math.min(ranking.size(), Math.max(1, topSize));
        for (int i = 0; i < limit; i++) {
            Map.Entry<UUID, Double> entry = ranking.get(i);
            sender.sendMessage(rankingLine("top.entry", i + 1,
                    tracker.getPlayerName(entry.getKey()),
                    Map.of("{damage}", "%,.0f".formatted(entry.getValue()))));
        }

        if (sender instanceof Player player) {
            double myDamage = tracker.getDamage(player.getUniqueId());
            if (myDamage > 0) {
                int myRank = -1;
                for (int i = 0; i < ranking.size(); i++) {
                    if (ranking.get(i).getKey().equals(player.getUniqueId())) { myRank = i + 1; break; }
                }
                sender.sendMessage(messages.component("top.my-position", Map.of(
                        "{rank}", String.valueOf(myRank),
                        "{damage}", "%,.0f".formatted(myDamage)
                )));
            }
        }
    }

    /**
     * Builds one ranking row as a Component.
     *
     * <p>The medal is spliced in as a Component so its own styling survives, and
     * the player name is inserted as literal text after the message is parsed:
     * a name loaded from the database or sent by a non-vanilla client can then
     * never open a MiniMessage tag.
     */
    private Component rankingLine(String key, int position, String playerName,
                                  Map<String, String> textPlaceholders) {
        Component line = messages.component(key, textPlaceholders);
        line = line.replaceText(b -> b.matchLiteral("{medal}")
                .replacement(messages.medalComponent(position)));
        return line.replaceText(b -> b.matchLiteral("{player}")
                .replacement(Component.text(playerName)));
    }

    // ─────────────────────────────────────────────
    //  HALL OF FAME
    // ─────────────────────────────────────────────

    private void sendHallOfFame(CommandSender sender) {
        sender.sendMessage(messages.component("hall-of-fame.title"));
        int topSize = Math.max(1, plugin.getConfig().getInt("event.top-size", 5));
        List<StatsManager.PlayerStats> top = statsManager.getTopByDamage(topSize);

        if (top.isEmpty()) {
            sender.sendMessage(messages.component("hall-of-fame.no-stats"));
            return;
        }

        for (int i = 0; i < top.size(); i++) {
            StatsManager.PlayerStats ps = top.get(i);
            sender.sendMessage(rankingLine("hall-of-fame.entry", i + 1, ps.getName(), Map.of(
                    "{damage}", "%,.0f".formatted(ps.getTotalDamage()),
                    "{events}", String.valueOf(ps.getEventsParticipated())
            )));
        }

        if (sender instanceof Player player) {
            StatsManager.PlayerStats myStats = statsManager.getPlayerStats(player.getUniqueId());
            if (myStats != null) {
                sender.sendMessage(messages.component("hall-of-fame.my-stats", Map.of(
                        "{damage}", "%,.0f".formatted(myStats.getTotalDamage()),
                        "{events}", String.valueOf(myStats.getEventsParticipated())
                )));
            }
        }
    }

    // ─────────────────────────────────────────────
    //  PLACEHOLDERS
    // ─────────────────────────────────────────────

    private void sendPlaceholders(CommandSender sender) {
        sender.sendMessage(messages.component("placeholders-help.title"));
        messages.componentList("placeholders-help.lines").forEach(sender::sendMessage);
    }

    // ─────────────────────────────────────────────
    //  HELP
    // ─────────────────────────────────────────────

    private void sendHelp(CommandSender sender) {
        sender.sendMessage(messages.component("help.title"));
        messages.componentList("help.lines").forEach(sender::sendMessage);
    }

    /** True when the argument selects the current event ranking. */
    private static boolean isEventScope(String arg) {
        return EVENT_SCOPE_ALIASES.contains(arg.toLowerCase(Locale.ROOT));
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                      @NotNull String label, @NotNull String[] args) {
        if (args.length == 1) {
            List<String> options = new ArrayList<>();
            if (sender.hasPermission(USE_PERMISSION)) {
                options.addAll(List.of("top", "info", "placeholders"));
            }
            if (sender.hasPermission("polaroiddragon.admin.start")) options.add("start");
            if (sender.hasPermission("polaroiddragon.admin.spawn")) options.add("spawn");
            if (sender.hasPermission("polaroiddragon.admin.stop")) options.add("stop");
            if (sender.hasPermission("polaroiddragon.admin.setspawn")) options.add("setspawn");
            if (sender.hasPermission("polaroiddragon.admin.reload")) options.add("reload");
            // Bukkit does not prefix-filter for an overridden completer, so
            // "/pd s<TAB>" would otherwise offer the whole list.
            return filterPrefix(options, args[0]);
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("top") && sender.hasPermission(USE_PERMISSION)) {
            return filterPrefix(EVENT_SCOPE_ALIASES, args[1]);
        }
        return List.of();
    }

    private static List<String> filterPrefix(List<String> options, String prefix) {
        return StringUtil.copyPartialMatches(prefix, options, new ArrayList<>());
    }

    private void noPerms(CommandSender sender) { sender.sendMessage(messages.component("general.no-permission")); }
}
