package studio.polaroid.polaroiddragon.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The updater must never change a line the server owner wrote. These tests pin the merge
 * on small fixtures where every expected line is spelled out, and then against the real
 * shipped config.yml, because the hex colours, inline lists and banner comments in it are
 * exactly what a loose implementation would mangle.
 */
class ConfigUpdaterTest {

    private static final String VERSION_COMMENT = "# Used by the plugin to add new options on update. Do not edit.";

    @TempDir
    Path folder;

    private static List<String> bundledConfig() throws IOException {
        try (InputStream in = ConfigUpdaterTest.class.getResourceAsStream("/config.yml")) {
            assertNotNull(in, "the shipped config.yml must be on the test classpath");
            return List.of(new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\\r?\\n"));
        }
    }

    private static String crlf(List<String> lines) {
        return String.join("\r\n", lines) + "\r\n";
    }

    // ─────────────────────────────────────────────
    //  merge
    // ─────────────────────────────────────────────

    /** Missing nested section: copied after its previous sibling, with its comment, verbatim. */
    @Test
    void insertsMissingNestedSectionAfterItsPreviousSiblingWithItsComment() {
        List<String> bundled = List.of(
                "phases:",
                "  timeout:",
                "    enabled: true",
                "    seconds: 30",
                "",
                "  # Notification for when the event is postponed.",
                "  not-enough-players:",
                "    enabled: true",
                "rewards:",
                "  min: 1");
        List<String> user = List.of(
                "# header",
                "",
                "phases:",
                "  timeout:",
                "    enabled: false",
                "    seconds: 30",
                "rewards:",
                "  min: 1");

        ConfigUpdater.MergeResult result = ConfigUpdater.merge(user, bundled, Set.of());

        assertEquals(List.of("phases.not-enough-players"), result.addedPaths());
        assertEquals(List.of(
                "# header",
                "",
                "phases:",
                "  timeout:",
                "    enabled: false",
                "    seconds: 30",
                "",
                "  # Notification for when the event is postponed.",
                "  not-enough-players:",
                "    enabled: true",
                "rewards:",
                "  min: 1"), result.lines());
    }

    /** Missing leaf inside a section: lands inside the section, before the next key. */
    @Test
    void insertsMissingLeafInsideItsSectionWithItsComment() {
        List<String> bundled = List.of(
                "event:",
                "  countdown-seconds: 300",
                "",
                "  # Minimum players online for the event to start.",
                "  min-players: 5",
                "",
                "  timeout-minutes: 30",
                "other: 1");
        List<String> user = List.of(
                "event:",
                "  countdown-seconds: 120",
                "",
                "  timeout-minutes: 30",
                "other: 1");

        ConfigUpdater.MergeResult result = ConfigUpdater.merge(user, bundled, Set.of());

        assertEquals(List.of("event.min-players"), result.addedPaths());
        assertEquals(List.of(
                "event:",
                "  countdown-seconds: 120",
                "",
                "  # Minimum players online for the event to start.",
                "  min-players: 5",
                "",
                "  timeout-minutes: 30",
                "other: 1"), result.lines());
    }

    @Test
    void appendsMissingTopLevelKeyAtTheEnd() {
        List<String> bundled = List.of(
                "language: en",
                "",
                "# A new section",
                "new-section: true");
        List<String> user = List.of("language: es");

        ConfigUpdater.MergeResult result = ConfigUpdater.merge(user, bundled, Set.of());

        assertEquals(List.of("new-section"), result.addedPaths());
        assertEquals(List.of(
                "language: es",
                "",
                "# A new section",
                "new-section: true"), result.lines());
    }

    /** Existing values are never rewritten, whatever their style or content. */
    @Test
    void neverChangesAnExistingUserLine() {
        List<String> bundled = List.of(
                "settings:",
                "  name: \"Default\"",
                "  notify: [ 1, 2 ]",
                "  tags:",
                "    - a",
                "    - b",
                "  extra: 1");
        List<String> user = List.of(
                "settings:",
                "  name: \"Changed # kept\"",
                "  notify: [ 5 ]",
                "  tags:",
                "    - x");

        ConfigUpdater.MergeResult result = ConfigUpdater.merge(user, bundled, Set.of());

        assertEquals(List.of("settings.extra"), result.addedPaths());
        List<String> expected = new ArrayList<>(user);
        expected.add("  extra: 1");
        assertEquals(expected, result.lines());
    }

    /** A user-owned section is never filled in, even when some of its children are missing. */
    @Test
    void doesNotFillInUserOwnedSections() {
        List<String> bundled = List.of(
                "rewards:",
                "  positions:",
                "    1: 'a'",
                "    2: 'b'",
                "    3: 'c'",
                "  min-damage: 10.0");
        List<String> user = List.of(
                "rewards:",
                "  positions:",
                "    1: 'a'",
                "  min-damage: 10.0");

        ConfigUpdater.MergeResult result = ConfigUpdater.merge(user, bundled, Set.of("rewards.positions"));

        assertTrue(result.addedPaths().isEmpty());
        assertEquals(user, result.lines());
    }

    /** A user who deleted an owned section keeps it deleted: its defaults are not re-added. */
    @Test
    void doesNotReAddAUserOwnedSectionTheUserRemoved() {
        List<String> bundled = List.of(
                "rewards:",
                "  positions:",
                "    1: 'a'",
                "  min-damage: 10.0");
        List<String> user = List.of(
                "rewards:",
                "  min-damage: 10.0");

        ConfigUpdater.MergeResult result = ConfigUpdater.merge(user, bundled, Set.of("rewards.positions"));

        assertTrue(result.addedPaths().isEmpty());
        assertEquals(user, result.lines());
    }

    /** A scalar where the bundled file has a section (or the reverse) is skipped, not merged. */
    @Test
    void skipsTypeMismatches() {
        List<String> bundled = List.of(
                "foo:",
                "  bar: 1",
                "baz: 2",
                "qux: 3");
        List<String> user = List.of(
                "foo: 5",
                "baz: 2",
                "qux:",
                "  deep: 1");

        ConfigUpdater.MergeResult result = ConfigUpdater.merge(user, bundled, Set.of());

        assertTrue(result.addedPaths().isEmpty());
        assertEquals(user, result.lines());
    }

    /** config-version is bookkeeping for update(), never content that merge copies. */
    @Test
    void neverMergesTheVersionKey() {
        List<String> bundled = List.of(
                VERSION_COMMENT,
                "config-version: 1",
                "",
                "language: en");
        List<String> user = List.of("language: es");

        ConfigUpdater.MergeResult result = ConfigUpdater.merge(user, bundled, Set.of());

        assertTrue(result.addedPaths().isEmpty());
        assertEquals(user, result.lines());
    }

    // ─────────────────────────────────────────────
    //  readVersion
    // ─────────────────────────────────────────────

    @Test
    void readsThePresentVersion() {
        assertEquals(3, ConfigUpdater.readVersion(List.of("# header", "config-version: 3", "a: 1")));
    }

    @Test
    void missingVersionIsZero() {
        assertEquals(0, ConfigUpdater.readVersion(List.of("a: 1", "b: 2")));
    }

    @Test
    void unparsableVersionIsZero() {
        assertEquals(0, ConfigUpdater.readVersion(List.of("config-version: soon")));
    }

    // ─────────────────────────────────────────────
    //  update
    // ─────────────────────────────────────────────

    /**
     * A version-0 copy is the shipped file minus its version lines. The first update must
     * back it up byte for byte, add the version header, keep CRLF, and end up identical to
     * the bundled file. A second run then has nothing to do.
     */
    @Test
    void firstUpdateBacksUpAddsTheVersionAndKeepsCrlf() throws IOException {
        List<String> bundled = bundledConfig();
        int version = bundled.indexOf("config-version: 1");
        assertTrue(version > 0, "the shipped config.yml must declare config-version: 1");
        List<String> userLines = new ArrayList<>(bundled);
        userLines.subList(version - 1, version + 2).clear();

        Path file = folder.resolve("config.yml");
        byte[] original = crlf(userLines).getBytes(StandardCharsets.UTF_8);
        Files.write(file, original);

        ConfigUpdater.Result first;
        try (InputStream in = ConfigUpdaterTest.class.getResourceAsStream("/config.yml")) {
            first = ConfigUpdater.update(file, in, Set.of("rewards.positions"));
        }

        assertEquals(0, first.fromVersion());
        assertEquals(1, first.toVersion());
        assertTrue(first.changed());
        assertEquals(folder.resolve("config.yml.v0.bak"), first.backup());
        assertArrayEquals(original, Files.readAllBytes(first.backup()));
        assertEquals(crlf(bundled), Files.readString(file, StandardCharsets.UTF_8));

        byte[] afterFirst = Files.readAllBytes(file);
        ConfigUpdater.Result second;
        try (InputStream in = ConfigUpdaterTest.class.getResourceAsStream("/config.yml")) {
            second = ConfigUpdater.update(file, in, Set.of("rewards.positions"));
        }

        assertFalse(second.changed());
        assertArrayEquals(afterFirst, Files.readAllBytes(file));
    }

    @Test
    void currentOrNewerFileIsNeverTouched() throws IOException {
        Path file = folder.resolve("config.yml");
        byte[] original = crlf(List.of("config-version: 2", "a: 1")).getBytes(StandardCharsets.UTF_8);
        Files.write(file, original);

        ConfigUpdater.Result result;
        try (InputStream in = ConfigUpdaterTest.class.getResourceAsStream("/config.yml")) {
            result = ConfigUpdater.update(file, in, Set.of());
        }

        assertFalse(result.changed());
        assertNull(result.backup());
        assertArrayEquals(original, Files.readAllBytes(file));
        assertFalse(Files.exists(folder.resolve("config.yml.v2.bak")));
    }

    // ─────────────────────────────────────────────
    //  Against the real shipped file
    // ─────────────────────────────────────────────

    /**
     * A server that never had the not-enough-players block gets it back at exactly its
     * original position. The only difference from the bundled file is the version header,
     * which update() handles separately.
     */
    @Test
    void restoresARemovedBlockExactlyWhereItWas() throws IOException {
        List<String> bundled = bundledConfig();

        int start = -1;
        for (int i = 0; i < bundled.size(); i++) {
            if (bundled.get(i).startsWith("  # Notification for when the event is postponed")) {
                start = i;
                break;
            }
        }
        assertTrue(start > 0, "the not-enough-players comment must exist in config.yml");
        int banner = -1;
        for (int i = start + 1; i < bundled.size(); i++) {
            if (bundled.get(i).startsWith("# ══")) {
                banner = i;
                break;
            }
        }
        assertTrue(bundled.get(banner - 1).isBlank());

        // Remove the blank line before the comment through the last line of the block.
        List<String> userLines = new ArrayList<>(bundled);
        userLines.subList(start - 1, banner - 1).clear();
        int version = userLines.indexOf("config-version: 1");
        userLines.subList(version - 1, version + 2).clear();

        List<String> expected = new ArrayList<>(bundled);
        int bundledVersion = expected.indexOf("config-version: 1");
        expected.subList(bundledVersion - 1, bundledVersion + 2).clear();

        ConfigUpdater.MergeResult result = ConfigUpdater.merge(userLines, bundled, Set.of("rewards.positions"));

        assertEquals(List.of("phases.not-enough-players"), result.addedPaths());
        assertEquals(expected, result.lines());
        assertEquals(VERSION_COMMENT, bundled.get(bundledVersion - 1));
    }
}
