package studio.polaroid.polaroiddragon.util;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * This writer exists only because the obvious implementation — {@code saveConfig()} —
 * reformats a file the server owner still has to read: it unquotes strings, wraps long
 * MiniMessage values across two lines, explodes inline lists and quotes the integer
 * reward keys. So the contract under test is not "the four values changed", it is
 * "the four values changed <em>and absolutely nothing else did</em>". These tests pin
 * that against the real shipped config.yml, because a hand-written fixture would not
 * contain the hex colours, inline lists and long lines that are exactly what breaks.
 */
class SpawnPointWriterTest {

    @TempDir
    Path folder;

    private Path config;
    private List<String> original;

    @BeforeEach
    void setUp() throws IOException {
        config = folder.resolve("config.yml");
        try (InputStream in = SpawnPointWriterTest.class.getResourceAsStream("/config.yml")) {
            assertNotNull(in, "the shipped config.yml must be on the test classpath");
            Files.write(config, in.readAllBytes());
        }
        original = Files.readAllLines(config, StandardCharsets.UTF_8);
    }

    private List<String> writeAndRead(String world, double x, double y, double z) throws IOException {
        assertTrue(SpawnPointWriter.write(config, world, x, y, z));
        return Files.readAllLines(config, StandardCharsets.UTF_8);
    }

    @Test
    void writesTheFourValues() throws IOException {
        List<String> lines = writeAndRead("world_the_end", 12.5, 64.0, -30.5);

        assertTrue(lines.contains("  world: \"world_the_end\""));
        assertTrue(lines.contains("  spawn-x: 12.50"));
        assertTrue(lines.contains("  spawn-y: 64.00"));
        assertTrue(lines.contains("  spawn-z: -30.50"));
    }

    /** The reason this class exists at all. */
    @Test
    void changesNothingButTheFourLines() throws IOException {
        List<String> lines = writeAndRead("nether_end", 1.5, 2.0, 3.5);

        assertEquals(original.size(), lines.size(), "no line may be added, removed or wrapped");

        int changed = 0;
        for (int i = 0; i < lines.size(); i++) {
            if (!original.get(i).equals(lines.get(i))) changed++;
        }
        assertEquals(4, changed);
    }

    /** Comments, hex colours and long values are the first casualties of a full save. */
    @Test
    void keepsCommentsAndFormatting() throws IOException {
        String text = Files.readString(config, StandardCharsets.UTF_8);
        writeAndRead("world_the_end", 0, 100, 0);
        String after = Files.readString(config, StandardCharsets.UTF_8);

        assertTrue(after.contains("# The dragon's HP. Vanilla = 200.0"));
        assertTrue(after.contains("notification-at: [ 300, 180, 60, 30, 10, 5, 4, 3, 2, 1 ]"));
        assertTrue(after.contains("    1:\n      money: 5000"), "integer reward keys stay integers");
        assertEquals(text.lines().count(), after.lines().count());
    }

    /**
     * A rounded value must still be a value the config reader accepts, and a whole
     * number must not degrade into an integer — the shipped defaults are doubles.
     */
    @Test
    void roundsToTwoDecimals() {
        assertEquals("123.46", SpawnPointWriter.format(123.4567890123));
        assertEquals("100.00", SpawnPointWriter.format(100));
        assertEquals("-0.50", SpawnPointWriter.format(-0.5));
    }

    /** A world name with a quote in it must not break out of the YAML string. */
    @Test
    void escapesTheWorldName() throws IOException {
        List<String> lines = writeAndRead("odd\"name", 0, 100, 0);
        assertTrue(lines.contains("  world: \"odd\\\"name\""));
    }

    /**
     * A config missing one of the keys is refused outright rather than half-written:
     * a spawn point with a new world but the old coordinates is worse than no change.
     */
    @Test
    void refusesAnIncompleteConfigWithoutTouchingIt() throws IOException {
        Path partial = folder.resolve("partial.yml");
        Files.writeString(partial, "dragon:\n  world: \"a\"\n  spawn-x: 1\n", StandardCharsets.UTF_8);
        String before = Files.readString(partial, StandardCharsets.UTF_8);

        assertFalse(SpawnPointWriter.write(partial, "b", 9, 9, 9));
        assertEquals(before, Files.readString(partial, StandardCharsets.UTF_8));
    }

    /** A spawn-x under some other top-level section is not the dragon's. */
    @Test
    void ignoresAMatchingKeyOutsideTheDragonSection() throws IOException {
        Path other = folder.resolve("other.yml");
        Files.writeString(other, "decoy:\n  spawn-x: 1\n  world: \"w\"\n  spawn-y: 1\n  spawn-z: 1\n",
                StandardCharsets.UTF_8);

        assertFalse(SpawnPointWriter.write(other, "b", 9, 9, 9));
    }
}
