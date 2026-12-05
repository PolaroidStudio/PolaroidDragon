package studio.polaroid.polaroiddragon.util;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Adds the options that a newer plugin version introduced to a server's copy of a
 * bundled YAML file, and leaves everything the server owner wrote exactly as it was.
 *
 * <p><b>Why text, not {@code YamlConfiguration.save()}.</b> The same reason
 * {@link SpawnPointWriter} edits config.yml line by line: a YAML round-trip unquotes
 * strings, hard-wraps long MiniMessage values and rewrites inline lists. A server that
 * updates the plugin would then find its carefully formatted file reformatted. So a
 * missing block is copied from the bundled file as lines, comments included, and no
 * existing line is ever touched.
 *
 * <p>The model is deliberately small: block-style mappings only, which is all the
 * bundled files use. A file that drifts outside that model is left alone rather than
 * guessed at. The {@code config-version} key records which bundled revision the server
 * copy was last merged against; a file already at the bundled version is never touched.
 */
public final class ConfigUpdater {

    /**
     * Outcome of {@link #update}. {@code backup} is null when the file was not
     * rewritten, because its version was already current.
     */
    public record Result(int fromVersion, int toVersion, List<String> addedPaths, Path backup) {

        public boolean changed() {
            return fromVersion != toVersion || !addedPaths.isEmpty();
        }
    }

    /** The merged lines plus the dotted paths of every block that was copied in. */
    record MergeResult(List<String> lines, List<String> addedPaths) {
    }

    private static final String VERSION_KEY = "config-version";

    /** Group 1: indentation. Group 2: key, possibly quoted. Group 3: the rest of the line. */
    private static final Pattern KEY_LINE =
            Pattern.compile("^(\\s*)('[^']*'|\"[^\"]*\"|[^\\s#'\"][^:#]*?)\\s*:(\\s.*)?$");

    private ConfigUpdater() {
    }

    /**
     * Merges the bundled file into the server's copy when the server's version is older.
     *
     * <p>Writes a backup {@code <filename>.v<old>.bak} next to the file first (overwriting
     * an earlier one), then writes the merged file atomically. The line separator and the
     * trailing newline of the user's file are kept; a UTF-8 BOM is dropped.
     *
     * @param userFile          the data-folder copy to update
     * @param bundled           the bundled resource it was created from
     * @param userOwnedSections dotted paths whose children belong to the server owner and
     *                          are never filled in, even when missing
     * @return what happened; {@link Result#changed()} is false when nothing was written
     * @throws IOException if the file cannot be read, backed up or written
     */
    public static Result update(Path userFile, InputStream bundled, Set<String> userOwnedSections)
            throws IOException {
        byte[] originalBytes = Files.readAllBytes(userFile);
        String userText = stripBom(new String(originalBytes, StandardCharsets.UTF_8));
        List<String> bundledLines = splitLines(stripBom(new String(bundled.readAllBytes(), StandardCharsets.UTF_8)));
        List<String> userLines = splitLines(userText);

        int fromVersion = readVersion(userLines);
        int toVersion = readVersion(bundledLines);
        if (fromVersion >= toVersion) {
            return new Result(fromVersion, fromVersion, List.of(), null);
        }

        Path backup = userFile.resolveSibling(userFile.getFileName().toString() + ".v" + fromVersion + ".bak");
        Files.write(backup, originalBytes);

        MergeResult merged = merge(userLines, bundledLines, userOwnedSections);
        List<String> out = setVersion(merged.lines(), bundledLines, toVersion);

        String separator = lineSeparator(userText);
        String content = String.join(separator, out)
                + (endsWithLineBreak(userText) && !out.isEmpty() ? separator : "");
        writeAtomically(userFile, content.getBytes(StandardCharsets.UTF_8));

        return new Result(fromVersion, toVersion, merged.addedPaths(), backup);
    }

    /**
     * Pure text merge: copies every bundled block whose path is missing from the user's
     * lines, in bundled order. Lines have no line terminators.
     *
     * <p>A key is only descended into when it is a section on both sides and is not user
     * owned. Everything else that already exists in the user's file is skipped, never
     * rewritten, so a changed value, a different list style or a type mismatch always
     * wins over the bundled default.
     */
    static MergeResult merge(List<String> userLines, List<String> bundledLines, Set<String> userOwnedSections) {
        Document user = parse(userLines);
        Document bundled = parse(bundledLines);

        List<Insertion> insertions = new ArrayList<>();
        collectInsertions(null, null, bundled, user, userOwnedSections, insertions);

        // Insertions are applied bottom-up so earlier indexes stay valid. Two insertions at
        // the same index are applied in reverse bundled order, so they land in bundled order.
        List<Insertion> bottomUp = new ArrayList<>(insertions);
        bottomUp.sort(Comparator.comparingInt(Insertion::index)
                .thenComparingInt(Insertion::order)
                .reversed());

        List<String> result = new ArrayList<>(userLines);
        for (Insertion insertion : bottomUp) {
            result.addAll(insertion.index(), insertion.block());
        }

        List<String> addedPaths = new ArrayList<>();
        for (Insertion insertion : insertions) {
            addedPaths.add(insertion.path());
        }
        return new MergeResult(result, addedPaths);
    }

    /**
     * Reads the top-level {@code config-version: N}. Missing or unparsable is version 0,
     * so a file that predates versioning is treated as the oldest possible copy.
     */
    static int readVersion(List<String> lines) {
        for (String line : lines) {
            KeyLine key = parseKey(line);
            if (key != null && key.indent() == 0 && key.key().equals(VERSION_KEY)) {
                try {
                    return Integer.parseInt(key.value());
                } catch (NumberFormatException e) {
                    return 0;
                }
            }
        }
        return 0;
    }

    // ─────────────────────────────────────────────
    //  Merge
    // ─────────────────────────────────────────────

    private static void collectInsertions(Node bundledParent, Node userParent, Document bundled,
                                          Document user, Set<String> userOwnedSections,
                                          List<Insertion> out) {
        List<Node> siblings = bundledParent == null ? bundled.roots() : bundledParent.children;

        for (int i = 0; i < siblings.size(); i++) {
            Node bundledNode = siblings.get(i);
            // The version key is handled by setVersion, never merged as content.
            if (bundledParent == null && bundledNode.key.equals(VERSION_KEY)) continue;
            if (userOwnedSections.contains(bundledNode.path)) continue;

            Node userNode = user.byPath().get(bundledNode.path);
            if (userNode == null) {
                out.add(insertionFor(bundledNode, out.size(), bundledParent, userParent,
                        siblings, i, bundled, user));
            } else if (bundledNode.section && userNode.section) {
                collectInsertions(bundledNode, userNode, bundled, user, userOwnedSections, out);
            }
        }
    }

    /**
     * Where a missing block goes: right after the body of the nearest earlier bundled
     * sibling that the user file has, so it sits next to the key it was written beside.
     * With no such sibling it goes at the end of the parent's body (or of the file).
     */
    private static Insertion insertionFor(Node bundledNode, int order, Node bundledParent, Node userParent,
                                          List<Node> siblings, int position, Document bundled, Document user) {
        int at = -1;
        for (int p = position - 1; p >= 0; p--) {
            Node previous = siblings.get(p);
            if (bundledParent == null && previous.key.equals(VERSION_KEY)) continue;
            Node userPrevious = user.byPath().get(previous.path);
            if (userPrevious != null) {
                at = userPrevious.bodyEnd;
                break;
            }
        }
        if (at < 0) {
            at = userParent == null ? lastNonBlank(user.lines()) + 1 : userParent.bodyEnd;
        }

        // The user file came from the same template, so indentation normally matches. If the
        // parent sits at a different depth, shift the copied block by the same amount.
        int delta = (userParent == null ? 0 : userParent.indent)
                - (bundledParent == null ? 0 : bundledParent.indent);
        List<String> block = reindent(bundled.lines().subList(bundledNode.blockStart, bundledNode.bodyEnd), delta);

        boolean followsContent = at > 0 && !user.lines().get(at - 1).isBlank();
        if (bundledNode.section && followsContent && !block.get(0).isBlank()) {
            block.add(0, "");
        }
        return new Insertion(at, order, block, bundledNode.path);
    }

    private static List<String> reindent(List<String> source, int delta) {
        List<String> result = new ArrayList<>(source.size());
        for (String line : source) {
            if (line.isBlank() || delta == 0) {
                result.add(line);
            } else if (delta > 0) {
                result.add(" ".repeat(delta) + line);
            } else {
                int remove = Math.min(-delta, indentOf(line));
                result.add(line.substring(remove));
            }
        }
        return result;
    }

    private static int lastNonBlank(List<String> lines) {
        for (int i = lines.size() - 1; i >= 0; i--) {
            if (!lines.get(i).isBlank()) return i;
        }
        return -1;
    }

    // ─────────────────────────────────────────────
    //  config-version
    // ─────────────────────────────────────────────

    /**
     * Rewrites the value of an existing top-level {@code config-version} line, keeping
     * anything else on that line. When the key is absent, the bundled line and the
     * comment directly above it are inserted after the file's leading header.
     */
    private static List<String> setVersion(List<String> userLines, List<String> bundledLines, int version) {
        List<String> lines = new ArrayList<>(userLines);

        int existing = findTopLevelKey(lines, VERSION_KEY);
        if (existing >= 0) {
            lines.set(existing, replaceValue(lines.get(existing), version));
            return lines;
        }

        int bundledIndex = findTopLevelKey(bundledLines, VERSION_KEY);
        if (bundledIndex < 0) return lines;

        int first = bundledIndex;
        while (first > 0 && isComment(bundledLines.get(first - 1))) first--;

        List<String> block = new ArrayList<>(bundledLines.subList(first, bundledIndex + 1));
        block.add("");
        lines.addAll(headerEnd(lines), block);
        return lines;
    }

    private static int findTopLevelKey(List<String> lines, String key) {
        for (int i = 0; i < lines.size(); i++) {
            KeyLine parsed = parseKey(lines.get(i));
            if (parsed != null && parsed.indent() == 0 && parsed.key().equals(key)) return i;
        }
        return -1;
    }

    /** Replaces only the value token of a {@code key: value # comment} line. */
    private static String replaceValue(String line, int version) {
        int colon = line.indexOf(':');
        String afterColon = line.substring(colon + 1);
        String prefix = line.substring(0, colon + 1);

        int valueStart = 0;
        while (valueStart < afterColon.length() && afterColon.charAt(valueStart) == ' ') valueStart++;
        if (valueStart == afterColon.length()) {
            return prefix + " " + version;
        }

        String tail = afterColon.substring(valueStart);
        int comment = tail.indexOf(" #");
        String value = comment < 0 ? tail : tail.substring(0, comment);
        int valueLength = value.stripTrailing().length();
        return prefix + afterColon.substring(0, valueStart) + version + tail.substring(valueLength);
    }

    /** Index just after the last blank line of the leading header, or the first key line. */
    private static int headerEnd(List<String> lines) {
        int end = 0;
        int lastBlank = -1;
        while (end < lines.size() && (lines.get(end).isBlank() || isComment(lines.get(end)))) {
            if (lines.get(end).isBlank()) lastBlank = end;
            end++;
        }
        return lastBlank >= 0 ? lastBlank + 1 : end;
    }

    // ─────────────────────────────────────────────
    //  Parsing
    // ─────────────────────────────────────────────

    /** A parsed key line: its indentation, its unquoted key and its inline value (no comment). */
    private record KeyLine(int indent, String key, String value) {
    }

    /** A block-style mapping key with the line range that belongs to it. */
    private static final class Node {
        final String key;
        final String path;
        final int indent;
        final boolean section;
        /** First line of the block: leading comments and blank line, then the key line. */
        final int blockStart;
        /** Exclusive end of the body, trimmed of trailing blank and comment lines. */
        final int bodyEnd;
        final List<Node> children = new ArrayList<>();

        Node(String key, String path, int indent, boolean section, int blockStart, int bodyEnd) {
            this.key = key;
            this.path = path;
            this.indent = indent;
            this.section = section;
            this.blockStart = blockStart;
            this.bodyEnd = bodyEnd;
        }
    }

    private record Document(List<String> lines, List<Node> roots, Map<String, Node> byPath) {
    }

    private record Insertion(int index, int order, List<String> block, String path) {
    }

    private static Document parse(List<String> lines) {
        List<Node> roots = new ArrayList<>();
        Map<String, Node> byPath = new HashMap<>();
        Deque<Node> sections = new ArrayDeque<>();
        int skipUntil = 0;
        boolean seenKey = false;

        for (int i = 0; i < lines.size(); i++) {
            // Lines inside a leaf's body (a list, a block scalar) are data, never keys.
            if (i < skipUntil) continue;

            KeyLine key = parseKey(lines.get(i));
            if (key == null) continue;

            int bodyEnd = bodyEnd(lines, i, key);
            boolean section = key.value().isEmpty() && startsDeeperKey(lines, i, key.indent());
            // The first key of the file keeps the banner above it out of its block.
            int blockStart = seenKey ? blockStart(lines, i) : i;
            seenKey = true;

            while (!sections.isEmpty() && sections.peek().indent >= key.indent()) {
                sections.pop();
            }
            Node parent = sections.peek();
            String path = parent == null ? key.key() : parent.path + "." + key.key();

            Node node = new Node(key.key(), path, key.indent(), section, blockStart, bodyEnd);
            (parent == null ? roots : parent.children).add(node);
            byPath.put(path, node);

            if (section) {
                sections.push(node);
            } else {
                skipUntil = bodyEnd;
            }
        }
        return new Document(lines, roots, byPath);
    }

    /** Parses a key line. Returns null for blanks, comments, list items and plain text. */
    private static KeyLine parseKey(String line) {
        if (line.isBlank()) return null;
        String trimmed = line.stripLeading();
        if (trimmed.startsWith("#") || trimmed.startsWith("-")) return null;

        Matcher matcher = KEY_LINE.matcher(line);
        if (!matcher.matches()) return null;

        String key = unquote(matcher.group(2));
        String value = matcher.group(3) == null ? "" : stripComment(matcher.group(3).trim());
        return new KeyLine(matcher.group(1).length(), key, value);
    }

    private static String unquote(String raw) {
        if (raw.length() >= 2) {
            char first = raw.charAt(0);
            if ((first == '\'' || first == '"') && raw.charAt(raw.length() - 1) == first) {
                return raw.substring(1, raw.length() - 1);
            }
        }
        return raw;
    }

    /** Drops a trailing {@code # comment}. A value that starts with # is only a comment. */
    private static String stripComment(String value) {
        if (value.startsWith("#")) return "";
        int hash = value.indexOf(" #");
        return hash < 0 ? value : value.substring(0, hash).trim();
    }

    /** A key is a section when it has no inline value and the next content line is a deeper key. */
    private static boolean startsDeeperKey(List<String> lines, int keyLine, int indent) {
        int next = nextContentLine(lines, keyLine);
        return next >= 0
                && indentOf(lines.get(next)) > indent
                && parseKey(lines.get(next)) != null;
    }

    /**
     * Exclusive end of a key's body: the body runs until the first content line that is
     * not indented deeper than the key. A list whose items sit at the key's own indentation
     * still belongs to a leaf key. Trailing blank and comment lines are not part of the body.
     */
    private static int bodyEnd(List<String> lines, int keyLine, KeyLine key) {
        int last = keyLine;
        for (int j = keyLine + 1; j < lines.size(); j++) {
            String line = lines.get(j);
            if (isBlankOrComment(line)) continue;

            int indent = indentOf(line);
            boolean listOfLeaf = indent == key.indent() && key.value().isEmpty() && isListItem(line);
            if (indent > key.indent() || listOfLeaf) {
                last = j;
                continue;
            }
            break;
        }
        return last + 1;
    }

    /**
     * Start of a key's block: the contiguous comments directly above it, plus the single
     * blank line above those. Comments never reach past a blank line, a key or content.
     */
    private static int blockStart(List<String> lines, int keyLine) {
        int j = keyLine - 1;
        while (j >= 0 && isComment(lines.get(j))) j--;

        int start = j + 1;
        if (start - 1 >= 0 && lines.get(start - 1).isBlank()) {
            start--;
        }
        return start;
    }

    private static int nextContentLine(List<String> lines, int from) {
        for (int j = from + 1; j < lines.size(); j++) {
            if (!isBlankOrComment(lines.get(j))) return j;
        }
        return -1;
    }

    private static boolean isBlankOrComment(String line) {
        return line.isBlank() || isComment(line);
    }

    private static boolean isComment(String line) {
        return !line.isBlank() && line.stripLeading().startsWith("#");
    }

    private static boolean isListItem(String line) {
        String trimmed = line.stripLeading();
        return trimmed.equals("-") || trimmed.startsWith("- ");
    }

    private static int indentOf(String line) {
        int count = 0;
        while (count < line.length() && line.charAt(count) == ' ') count++;
        return count;
    }

    // ─────────────────────────────────────────────
    //  Text and IO
    // ─────────────────────────────────────────────

    /** Splits on LF, dropping a CR before each LF. A final line break does not start an empty line. */
    private static List<String> splitLines(String text) {
        String[] parts = text.split("\n", -1);
        List<String> lines = new ArrayList<>(parts.length);
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (i == parts.length - 1 && part.isEmpty()) break;
            lines.add(part.endsWith("\r") ? part.substring(0, part.length() - 1) : part);
        }
        return lines;
    }

    /** CRLF when the first line break in the file is CRLF, otherwise LF. */
    private static String lineSeparator(String text) {
        int lineBreak = text.indexOf('\n');
        return lineBreak > 0 && text.charAt(lineBreak - 1) == '\r' ? "\r\n" : "\n";
    }

    private static boolean endsWithLineBreak(String text) {
        return text.isEmpty() || text.endsWith("\n");
    }

    private static String stripBom(String text) {
        return text.startsWith("﻿") ? text.substring(1) : text;
    }

    /**
     * Writes to a temp file in the same folder and moves it over the target, so a crash
     * mid-write never leaves a half-written config behind.
     */
    private static void writeAtomically(Path target, byte[] bytes) throws IOException {
        Path directory = target.toAbsolutePath().getParent();
        Path temp = Files.createTempFile(directory, target.getFileName().toString(), ".tmp");
        try {
            Files.write(temp, bytes);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
