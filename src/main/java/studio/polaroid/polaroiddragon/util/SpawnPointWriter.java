package studio.polaroid.polaroiddragon.util;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Rewrites the four {@code dragon.spawn-*} / {@code dragon.world} values inside
 * config.yml, touching nothing else in the file.
 *
 * <p><b>Why not {@code plugin.saveConfig()}.</b> Bukkit's YamlConfiguration does
 * keep comments on a round-trip since 1.18, so the obvious worry is unfounded —
 * but it still rewrites the file through SnakeYAML's emitter, and that is
 * destructive in ways a server owner notices immediately. Saving this plugin's
 * own config.yml unquotes every string, hard-wraps long values across two lines
 * mid-MiniMessage-tag, turns the inline {@code notification-at: [ 300, 180, ...
 * ]} list into a block list, quotes the integer reward keys into {@code '1'},
 * and sprinkles trailing whitespace on the blank lines between sections. The
 * file still parses; it is simply no longer a file a human wants to edit. A
 * command whose entire point is "so you do not have to edit config.yml by hand"
 * must not be the thing that ruins editing it by hand.
 *
 * <p>So this writes the four scalars in place instead. The whole file is read as
 * text, only the matching lines are replaced, and every other byte — comments,
 * quoting, wrapping, blank lines — is handed back untouched.
 *
 * <p>The edit is deliberately narrow: it only rewrites a key that already exists
 * under a top-level {@code dragon:} block, at the block's own indentation. A
 * config that somehow lacks one of those keys is reported as such rather than
 * guessed at, because inventing a line at a guessed indentation inside someone
 * else's YAML is how a plugin corrupts a config it was asked to edit.
 */
public final class SpawnPointWriter {

    /** The top-level section the four keys live under. */
    private static final String SECTION = "dragon";

    private SpawnPointWriter() {
    }

    /**
     * Replaces the values of {@code dragon.world} and {@code dragon.spawn-x/y/z}.
     *
     * @return true when all four keys were found and the file was rewritten;
     *         false when any key is missing, in which case the file is left
     *         exactly as it was — a partial spawn point is worse than none.
     * @throws IOException if the file cannot be read or written
     */
    public static boolean write(Path configFile, String world, double x, double y, double z)
            throws IOException {

        List<String> lines = new ArrayList<>(Files.readAllLines(configFile, StandardCharsets.UTF_8));

        // The value is quoted for the world name and bare for the coordinates,
        // matching how the shipped config.yml writes each of them.
        boolean worldDone = replace(lines, "world", quote(world));
        boolean xDone = replace(lines, "spawn-x", format(x));
        boolean yDone = replace(lines, "spawn-y", format(y));
        boolean zDone = replace(lines, "spawn-z", format(z));

        if (!worldDone || !xDone || !yDone || !zDone) return false;

        // Files.write drops a trailing newline that readAllLines never reports,
        // so re-join by hand to keep the file ending the way YAML tools expect.
        Files.writeString(configFile, String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
        return true;
    }

    /**
     * Coordinates are stored with two decimals. Public because the confirmation
     * message must quote exactly what landed in the file: a player told "y 64.5"
     * and then reading {@code 64.50} would reasonably wonder which one is real.
     *
     * <p>A raw {@code Location} carries the player's full double precision, and
     * writing {@code -184.29999999999998} into a file a human edits is both ugly
     * and misleading about how exact the spawn point needs to be. Two decimals
     * survive the round trip visually identical to where the player stood — the
     * dragon is a 16-block-wide boss, so a centimetre is far below anything
     * anyone can perceive. Whole numbers still print as {@code 100.0} rather
     * than {@code 100}, which keeps the value a YAML double exactly like the
     * shipped default {@code health: 400.0}.
     */
    public static String format(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }

    /** Double-quotes the world name and escapes what YAML would otherwise eat. */
    private static String quote(String world) {
        return '"' + world.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }

    /**
     * Rewrites {@code <indent><key>: <value>} for the one key inside the
     * top-level {@code dragon:} block, preserving its original indentation and
     * any trailing comment on the line.
     */
    private static boolean replace(List<String> lines, String key, String value) {
        boolean inSection = false;

        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank() || line.stripLeading().startsWith("#")) continue;

            int indent = line.length() - line.stripLeading().length();

            if (indent == 0) {
                // A new top-level key ends the dragon block; anything after it
                // is another section that happens to use the same key name.
                if (inSection) return false;
                inSection = line.stripTrailing().equals(SECTION + ":");
                continue;
            }

            if (!inSection) continue;

            String body = line.stripLeading();
            if (!body.startsWith(key + ":")) continue;

            lines.set(i, line.substring(0, indent) + key + ": " + value + trailingComment(body));
            return true;
        }
        return false;
    }

    /**
     * The {@code # ...} tail of a line, if any, so a rewritten value does not
     * silently delete the comment that explained it.
     *
     * <p>Only a comment preceded by whitespace counts: a {@code #} inside the
     * value itself is a hex colour, not a comment, and the shipped config is
     * full of them.
     */
    private static String trailingComment(String body) {
        int hash = body.indexOf(" #");
        return hash < 0 ? "" : body.substring(hash);
    }
}
