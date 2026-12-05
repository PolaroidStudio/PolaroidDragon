package studio.polaroid.polaroiddragon.hook;

import io.lumine.mythic.api.mobs.MythicMob;
import io.lumine.mythic.bukkit.BukkitAdapter;
import io.lumine.mythic.bukkit.MythicBukkit;
import io.lumine.mythic.core.mobs.ActiveMob;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;

import java.util.Optional;
import java.util.logging.Logger;

/**
 * Optional MythicMobs integration: spawns the event boss from a MythicMobs mob.
 *
 * <p>The boss can be any entity type the MythicMob is configured with, so callers
 * treat it as a {@link LivingEntity} rather than an ender dragon. Health and name
 * come from the MythicMob config; this hook never overrides them.
 *
 * <p>The whole class is isolated behind {@link #isAvailable()}, and every public
 * method takes and returns plain Bukkit or Java types. Callers therefore never
 * import a MythicMobs class, and no MythicMobs class is loaded on a server without
 * the plugin.
 *
 * <p>Nothing here throws into the caller. A failed spawn returns null so the caller
 * can fall back to the vanilla dragon, and the reason is logged.
 */
public final class MythicMobsHook {

    private MythicMobsHook() {
    }

    /** True when MythicMobs is installed and enabled. Check this before {@link #spawn}. */
    public static boolean isAvailable() {
        return Bukkit.getPluginManager().isPluginEnabled("MythicMobs");
    }

    /**
     * Spawns a MythicMob at the given location.
     *
     * @param mobId    the MythicMobs internal ID of the mob
     * @param location where to spawn it
     * @param level    the level passed to MythicMobs
     * @param logger   receives a warning when the spawn fails
     * @return the spawned entity as a {@link LivingEntity}, or null if the ID is unknown,
     *         the spawn failed, or the spawned entity is not living (it is removed in that case)
     */
    public static LivingEntity spawn(String mobId, Location location, double level, Logger logger) {
        try {
            Optional<MythicMob> mob = MythicBukkit.inst().getMobManager().getMythicMob(mobId);
            if (mob.isEmpty()) {
                logger.warning("MythicMob '" + mobId + "' does not exist.");
                return null;
            }

            ActiveMob active = mob.get().spawn(BukkitAdapter.adapt(location), level);
            if (active == null) {
                logger.warning("MythicMob '" + mobId + "' could not be spawned.");
                return null;
            }

            Entity entity = active.getEntity().getBukkitEntity();
            if (entity instanceof LivingEntity living) {
                return living;
            }

            entity.remove();
            logger.warning("MythicMob '" + mobId + "' spawned a "
                    + entity.getType() + ", which is not a living entity. Spawn aborted.");
            return null;
        } catch (Throwable t) {
            logger.warning("Could not spawn MythicMob '" + mobId + "': " + t);
            return null;
        }
    }
}
