package dev.vox.lss.common.config;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.snakeyaml.engine.v2.common.FlowStyle;
import org.snakeyaml.engine.v2.nodes.MappingNode;
import org.snakeyaml.engine.v2.nodes.Node;
import org.snakeyaml.engine.v2.nodes.NodeTuple;
import org.snakeyaml.engine.v2.nodes.ScalarNode;

/**
 * Shows an operator the settings that updates added since their server file was written (#569,
 * decision 0014). They go into the file as comments, with the template's own explanation and
 * the default value, so nothing changes and a version that does not know them still loads the
 * file (decision 0009).
 *
 * <p>Text in, text out: the file's own lines are never re-emitted. The result is checked before
 * it is returned, and {@link SettingsStore} does the writing.
 */
final class NewSettingsListing {
    /** {@code bytes} is null when there is nothing to write. {@code notAdded}: settings the file
     *  does not mention and cannot take, and {@code reason}, why. */
    record Result(byte[] bytes, List<String> added, List<String> notAdded, String reason) {
        Result { added = List.copyOf(added); notAdded = List.copyOf(notAdded); }
        static final Result NOTHING = new Result(null, List.of(), List.of(), "");
    }
    /** One added line without its indentation. In the setting's own line the first character is
     *  the "#" an operator deletes; {@code path} is null for the lines that explain it. */
    private record Line(String text, String path) {}
    private record Insertion(int offset, String indent, List<Line> lines) {}

    /** The marker's version is the newest one whose settings the file was offered. Each setting is
     *  offered once: a line the operator deleted stays deleted. */
    private static final Pattern MARKER = Pattern.compile(
            "(?m)^(\uFEFF?[ \\t]*)#[^\\r\\n]*\\bUpdates add new settings to this file\\b[^\\r\\n]*?\\bup to (\\d+(?:\\.\\d+){1,2})\\b[^\\r\\n]*");
    static final String NO_GROUP = "their group is not in the file or is written on one line";
    private static final String UNUSUAL = "the file is laid out in an unusual way";

    private NewSettingsListing() {}

    private static String newest() {
        return SettingsSchema.SERVER_ADDED_IN.values().stream()
                .max(Comparator.comparingLong(NewSettingsListing::order)).orElseThrow();
    }
    static String marker() {
        return "# Keep this line. Updates add new settings to this file as comments; those of versions up to " + newest()
                + " were offered already, so any you delete stay deleted.";
    }
    /** Versions as numbers that sort: 0.26, 0.26.1, 1.0. A marker someone edited into nonsense
     *  counts as no marker. */
    static long order(String version) {
        long order = 0;
        String[] parts = version.split("\\.");
        try {
            for (int i = 0; i < 3; i++) order = order * 100_000 + Math.min(99_999, i < parts.length ? Integer.parseInt(parts[i]) : 0);
        } catch (NumberFormatException edited) { return 0; }
        return order;
    }

    /** {@code bytes} must be a server file that loads. */
    static Result of(YamlSettingsCodec<?> codec, SettingsSchema<?> schema, byte[] bytes) {
        String text = YamlSettingsCodec.utf8(bytes);
        var markers = MARKER.matcher(text).results().toList();
        long offered = markers.stream().mapToLong(marker -> order(marker.group(2))).max().orElse(0);
        if (offered >= order(newest())) return Result.NOTHING;
        Map<String, Object> tree = YamlSettingsCodec.readTree(bytes);

        // By group, the settings the file neither sets nor mentions.
        var missing = new LinkedHashMap<String, List<String>>();
        SettingsSchema.SERVER_ADDED_IN.forEach((path, version) -> {
            if (order(version) <= offered || !schema.applicable(schema.descriptorsByPath().get(path))
                    || SettingsSchema.lookup(tree, path) != null || mentioned(text, path)) return;
            missing.computeIfAbsent(path.substring(0, path.lastIndexOf('.')), group -> new ArrayList<>()).add(path);
        });

        var root = (MappingNode) YamlSettingsCodec.composeForProblems(bytes);
        String template = new String(codec.defaults(), StandardCharsets.UTF_8);
        var insertions = new ArrayList<Insertion>();
        var added = new ArrayList<String>();
        var notAdded = new ArrayList<String>();
        missing.forEach((group, paths) -> {
            Insertion place = belowGroupLine(text, root, group, paths, template);
            if (place == null) { notAdded.addAll(paths); return; }
            insertions.add(place);
            added.addAll(paths);
        });
        // Written as JSON, maybe by a tool that reads it as JSON: a comment would break that.
        if (root.getFlowStyle() != FlowStyle.BLOCK) return new Result(null, List.of(), notAdded, NO_GROUP);
        if (markers.isEmpty()) insertions.add(new Insertion(startOfLine(text, start(text, firstKey(root))), indentOf(root),
                List.of(new Line(marker(), null))));
        // The last place in the file first, so the earlier offsets stay valid.
        insertions.sort(Comparator.comparingInt(Insertion::offset).reversed());

        String result = apply(text, insertions, List.of());
        if (!markers.isEmpty()) result = MARKER.matcher(result).replaceFirst("$1" + Matcher.quoteReplacement(marker()));
        byte[] output = result.getBytes(StandardCharsets.UTF_8);
        if (!works(codec, tree, text, insertions, added, output)) {
            var all = new ArrayList<>(added);
            all.addAll(notAdded);
            return new Result(null, List.of(), all, UNUSUAL);
        }
        return new Result(output, added, notAdded, notAdded.isEmpty() ? "" : NO_GROUP);
    }

    /** The file must set exactly what it set before, and each line must work when its "#" is
     *  deleted: alone, and with all the others. */
    private static boolean works(YamlSettingsCodec<?> codec, Map<String, Object> tree, String text,
                                 List<Insertion> insertions, List<String> added, byte[] output) {
        try {
            if (!YamlSettingsCodec.readTree(output).equals(tree)) return false;
            codec.parse(output);
            var choices = new ArrayList<List<String>>();
            added.forEach(path -> choices.add(List.of(path)));
            choices.add(added);
            for (List<String> on : choices) {
                byte[] edited = apply(text, insertions, on).getBytes(StandardCharsets.UTF_8);
                codec.parse(edited);
                var editedTree = YamlSettingsCodec.readTree(edited);
                for (String path : on) if (SettingsSchema.lookup(editedTree, path) == null) return false;
            }
            return true;
        } catch (RuntimeException refused) { return false; }
    }

    /** Whether a comment names the setting already, whoever wrote it. The last part of the name is
     *  enough (a test keeps these unique): at worst a setting is not offered. */
    private static boolean mentioned(String text, String path) {
        return Pattern.compile("(?m)^\uFEFF?[ \\t]*#[# \\t]*" + Pattern.quote(leaf(path)) + "[ \\t]*:").matcher(text).find();
    }

    /** Right below the group's own line: a comment above a key keeps its place when a tool rewrites
     *  the file, one at the end of a group does not. Null when the group is not there or is written
     *  on one line. A missing group is not added: as a comment it would need two edits, and either
     *  one alone gives a file that does not load. */
    private static Insertion belowGroupLine(String text, MappingNode root, String group, List<String> paths, String template) {
        MappingNode mapping = root;
        int offset = 0;
        for (String name : group.split("\\.")) {
            NodeTuple pair = pair(mapping, name);
            if (pair == null || !(pair.getValueNode() instanceof MappingNode child)
                    || child.getFlowStyle() != FlowStyle.BLOCK || child.getValue().isEmpty()) return null;
            offset = text.indexOf('\n', start(text, pair.getKeyNode())) + 1;
            mapping = child;
        }
        var lines = new ArrayList<Line>();
        for (String path : paths) lines.addAll(templateBlock(template, path));
        return new Insertion(offset, indentOf(mapping), lines);
    }

    /** The template's lines for one setting. A setting the template sets is commented out, with how
     *  to change it and which versions refuse it. */
    private static List<Line> templateBlock(String template, String path) {
        String[] lines = template.split("\n", -1), names = path.split("\\.");
        int from = 0;
        for (int depth = 0; depth < names.length - 1; depth++) {
            while (!lines[from].startsWith("  ".repeat(depth) + names[depth] + ":")) from++;
            from++;
        }
        String indent = "  ".repeat(names.length - 1), name = leaf(path) + ":";
        var block = new ArrayList<Line>();
        for (int i = from; i < lines.length; i++) {
            if (lines[i].startsWith(indent + "#" + name)) {
                block.add(new Line(lines[i].substring(indent.length()), path));
                while (lines[++i].startsWith(indent + "#   ")) block.add(new Line(lines[i].substring(indent.length()), null));
                return block;
            }
            if (lines[i].startsWith(indent + name)) {
                int first = i;
                while (lines[first - 1].startsWith(indent + "#")) first--;
                for (int j = first; j < i; j++) block.add(new Line(lines[j].substring(indent.length()), null));
                block.add(new Line("#" + lines[i].substring(indent.length()), path));
                block.add(new Line("#   To change it, delete the \"#\" in front of the name and edit the value. Versions", null));
                block.add(new Line("#   before " + SettingsSchema.SERVER_ADDED_IN.get(path)
                        + " refuse a file that sets it, so take the line out again before going back.", null));
                return block;
            }
        }
        throw new IllegalStateException("No template line for " + path);
    }

    private static String apply(String text, List<Insertion> lastFirst, List<String> on) {
        String eol = text.contains("\r\n") ? "\r\n" : "\n";
        var out = new StringBuilder(text);
        for (Insertion insertion : lastFirst) {
            var lines = new StringBuilder();
            for (Line line : insertion.lines())
                lines.append(insertion.indent())
                        .append(line.path() != null && on.contains(line.path()) ? line.text().substring(1) : line.text())
                        .append(eol);
            out.insert(insertion.offset(), lines);
        }
        return out.toString();
    }

    private static String leaf(String path) { return path.substring(path.lastIndexOf('.') + 1); }
    private static NodeTuple pair(MappingNode mapping, String name) {
        for (NodeTuple pair : mapping.getValue())
            if (pair.getKeyNode() instanceof ScalarNode key && key.getValue().equals(name)) return pair;
        return null;
    }
    private static Node firstKey(MappingNode mapping) { return mapping.getValue().getFirst().getKeyNode(); }
    private static String indentOf(MappingNode mapping) {
        return " ".repeat(firstKey(mapping).getStartMark().orElseThrow().getColumn());
    }
    /** Marks count code points; the text is indexed in chars. */
    private static int start(String text, Node node) {
        return text.offsetByCodePoints(0, node.getStartMark().orElseThrow().getIndex());
    }
    /** After a byte order mark, which must stay the first character of the file. */
    private static int startOfLine(String text, int offset) {
        int line = text.lastIndexOf('\n', offset - 1) + 1;
        return line == 0 && text.startsWith("\uFEFF") ? 1 : line;
    }
}
