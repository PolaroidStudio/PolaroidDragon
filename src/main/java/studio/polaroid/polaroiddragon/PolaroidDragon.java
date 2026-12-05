package studio.polaroid.polaroiddragon;

import studio.polaroid.polaroiddragon.command.DragonCommand;
import studio.polaroid.polaroiddragon.gui.DragonMenu;
import studio.polaroid.polaroiddragon.gui.DragonMenuListener;
import studio.polaroid.polaroiddragon.gui.MenuItemCleanupListener;
import studio.polaroid.polaroiddragon.gui.MenuItemMarker;
import studio.polaroid.polaroiddragon.hook.FancyNpcsHook;
import studio.polaroid.polaroiddragon.listener.DragonDamageListener;
import studio.polaroid.polaroiddragon.listener.DragonDeathListener;
import studio.polaroid.polaroiddragon.listener.PlayerJoinListener;
import studio.polaroid.polaroiddragon.manager.DiscordWebhookManager;
import studio.polaroid.polaroiddragon.manager.DragonManager;
import studio.polaroid.polaroiddragon.manager.EconomyManager;
import studio.polaroid.polaroiddragon.manager.MenuConfig;
import studio.polaroid.polaroiddragon.manager.MessageManager;
import studio.polaroid.polaroiddragon.manager.PendingRewardManager;
import studio.polaroid.polaroiddragon.manager.StatsManager;
import studio.polaroid.polaroiddragon.placeholder.DragonPlaceholder;
import studio.polaroid.polaroiddragon.util.CompatibilityCheck;
import studio.polaroid.polaroiddragon.util.ConfigUpdater;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.Set;

public class PolaroidDragon extends JavaPlugin {

    private static PolaroidDragon instance;
    private DragonManager dragonManager;
    private StatsManager statsManager;
    private MessageManager messageManager;
    private MenuConfig menuConfig;

    @Override
    public void onEnable() {
        // First, before any manager, listener, database or task exists. A
        // platform check that runs after construction would have to unwind that
        // work, and the failures it guards against surface during exactly that
        // construction.
        if (!checkPlatform()) {
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        instance = this;
        saveDefaultConfig();
        updateBundledFile("config.yml", Set.of("rewards.positions"));
        reloadConfig();
        messageManager = new MessageManager(this);
        menuConfig = new MenuConfig(this);

        // Stats must be constructed before DragonManager. The database work
        // itself runs asynchronously so JDBC never blocks the server thread.
        statsManager = new StatsManager(this);
        statsManager.initAsync();
        PendingRewardManager pendingRewardManager = new PendingRewardManager(this);
        EconomyManager economyManager = new EconomyManager(this);
        DiscordWebhookManager discordWebhookManager = new DiscordWebhookManager(this);
        dragonManager = new DragonManager(this, statsManager, pendingRewardManager, economyManager, discordWebhookManager);

        // Listeners
        getServer().getPluginManager().registerEvents(new DragonDamageListener(dragonManager), this);
        getServer().getPluginManager().registerEvents(new DragonDeathListener(dragonManager), this);
        getServer().getPluginManager().registerEvents(new PlayerJoinListener(dragonManager, pendingRewardManager), this);

        // GUI menus
        MenuItemMarker menuItemMarker = new MenuItemMarker(this);
        DragonMenu dragonMenu = new DragonMenu(dragonManager, statsManager, messageManager, menuConfig, menuItemMarker);
        getServer().getPluginManager().registerEvents(
                new DragonMenuListener(this, dragonMenu, menuItemMarker), this);
        getServer().getPluginManager().registerEvents(
                new MenuItemCleanupListener(this, menuItemMarker), this);

        // Command
        PluginCommand command = getCommand("polaroiddragon");
        if (command == null) {
            getLogger().severe("The command 'polaroiddragon' is missing from plugin.yml; "
                    + "commands and tab completion are unavailable.");
        } else {
            DragonCommand dragonCommand = new DragonCommand(this, dragonManager, statsManager, dragonMenu);
            command.setExecutor(dragonCommand);
            command.setTabCompleter(dragonCommand);
        }

        // PlaceholderAPI
        if (getServer().getPluginManager().getPlugin("PlaceholderAPI") != null) {
            new DragonPlaceholder(dragonManager, statsManager).register();
            getLogger().info("PlaceholderAPI detected; placeholders registered.");
        }

        // FancyNpcs — optional hunter NPCs
        if (getServer().getPluginManager().isPluginEnabled("FancyNpcs")) {
            FancyNpcsHook fancyNpcsHook = new FancyNpcsHook(this);
            getServer().getPluginManager().registerEvents(fancyNpcsHook, this);
            dragonManager.setFancyNpcsHook(fancyNpcsHook);

            // Deliberately not during onEnable. FancyNpcs loads its NPCs after
            // the server finishes starting, and its Npc class resolves a static
            // attribute from the plugin instance, which throws when touched too
            // early. The first refresh therefore waits for the server to settle.
            long delay = Math.max(1L, getConfig().getLong("npc.startup-delay-ticks", 200L));
            getServer().getScheduler().runTaskLater(this, dragonManager::refreshHunterNpcs, delay);

            getLogger().info("FancyNpcs detected; hunter NPCs will be refreshed in "
                    + delay + " ticks.");
        }

        // Scan for an existing dragon after a restart
        dragonManager.scanExistingDragon();

        // Schedule the next event only if no dragon is active
        if (!dragonManager.isEventActive()) {
            dragonManager.scheduleNextEvent();
        }

        getLogger().info("PolaroidDragon enabled.");
    }

    /** Adds options introduced by a newer plugin version to a data-folder copy of a bundled file. */
    public void updateBundledFile(String resourcePath, Set<String> userOwnedSections) {
        File target = new File(getDataFolder(), resourcePath);
        if (!target.exists()) return;

        try (InputStream bundled = getResource(resourcePath)) {
            if (bundled == null) return;
            ConfigUpdater.Result result = ConfigUpdater.update(target.toPath(), bundled, userOwnedSections);
            if (result.changed()) {
                String added = result.addedPaths().isEmpty() ? "nothing" : String.join(", ", result.addedPaths());
                getLogger().info("Updated " + resourcePath + " from v" + result.fromVersion()
                        + " to v" + result.toVersion() + "; added: " + added
                        + ". Backup: " + result.backup().getFileName());
            }
        } catch (IOException e) {
            getLogger().warning("Could not update " + resourcePath + ": " + e.getMessage());
        }
    }

    /**
     * Verifies Java and Minecraft meet the plugin's minimums.
     *
     * <p>Returns {@code true} to continue starting up, which includes every case
     * where the platform could not be identified — see
     * {@link CompatibilityCheck} for why that is deliberate. Only a version that
     * was read successfully and is genuinely too old stops the plugin.
     */
    private boolean checkPlatform() {
        CompatibilityCheck.Result java = CompatibilityCheck.checkJava();
        if (!java.supported()) {
            getLogger().severe("PolaroidDragon cannot start: " + java.reason() + ".");
            getLogger().severe("Install a Java " + CompatibilityCheck.MINIMUM_JAVA
                    + " runtime and restart the server.");
            return false;
        }

        String minecraftVersion = CompatibilityCheck.detectMinecraftVersion();
        if (minecraftVersion == null) {
            getLogger().warning("Could not determine the Minecraft version; "
                    + "starting anyway. Paper 1.21 or newer is required.");
            return true;
        }

        CompatibilityCheck.Result minecraft = CompatibilityCheck.checkMinecraft(minecraftVersion);
        if (!minecraft.supported()) {
            getLogger().severe("PolaroidDragon cannot start: " + minecraft.reason() + ".");
            getLogger().severe("Update the server to Paper 1.21 or newer, or install a "
                    + "PolaroidDragon build that targets your version.");
            return false;
        }

        return true;
    }

    @Override
    public void onDisable() {
        if (dragonManager != null) {
            dragonManager.cancelAll();
        }
        if (statsManager != null) {
            statsManager.close();
        }
        getLogger().info("PolaroidDragon disabled.");
    }

    public static PolaroidDragon getInstance() { return instance; }
    public DragonManager getDragonManager() { return dragonManager; }
    public StatsManager getStatsManager()   { return statsManager; }
    public MessageManager getMessageManager() { return messageManager; }
    public MenuConfig getMenuConfig() { return menuConfig; }
}
