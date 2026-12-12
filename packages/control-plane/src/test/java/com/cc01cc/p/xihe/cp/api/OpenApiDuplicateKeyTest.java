package com.cc01cc.p.xihe.cp.api;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenApiDuplicateKeyTest {
    private static final List<String> KNOWN_DUPLICATES = List.of();
    private static final Path CONTRACT = Path.of("..", "..", "spec", "protocol", "http", "openapi.yaml");
    @Test
    void contractHasNoUnknownDuplicateKeys() throws IOException {
        List<Finding> findings = scan(Files.readString(CONTRACT, StandardCharsets.UTF_8));
        System.out.println("[task-246] duplicate-key findings=" + findings.size());
        for (Finding f : findings) {
            System.out.println("[task-246]   " + f.path + " at " + f.line + ":" + f.column
                    + " (first occurrence line " + f.firstLine + ")");
        }
        List<String> unexpected = findings.stream()
                .map(f -> f.path)
                .filter(p -> !KNOWN_DUPLICATES.contains(p))
                .toList();
        assertEquals(List.of(), unexpected,
                () -> "spec/protocol/http/openapi.yaml has duplicate mapping keys (YAML keeps the LAST one, so the "
                        + "earlier block is silently dropped). Fix the contract; do not grow the baseline:\n  "
                        + String.join("\n  ", unexpected));
        List<String> stale = KNOWN_DUPLICATES.stream()
                .filter(k -> findings.stream().noneMatch(f -> f.path.equals(k)))
                .toList();
        assertTrue(stale.isEmpty(),
                () -> "KNOWN_DUPLICATES entries no longer reproduce — delete them from the baseline "
                        + "(this list only shrinks):\n  " + String.join("\n  ", stale));
    }
    @Test
    void detectsDuplicateKeyAndReportsLine(@TempDir Path tmp) throws IOException {
        String yaml = String.join("\n",
                "paths:",
                "  /a:",
                "    post:",
                "      responses:",
                "        '400': { description: bad }",
                "        '503': { description: first }",
                "        '503': { description: second }",
                "");
        List<Finding> findings = scan(yaml);
        assertEquals(1, findings.size(), () -> "expected exactly one finding, got " + findings);
        Finding f = findings.get(0);
        assertEquals("paths./a.post.responses.503", f.path);
        assertEquals(7, f.line, "duplicate must report the line of the SECOND occurrence");
        assertEquals(6, f.firstLine, "and we keep the first occurrence line for the operator");
    }
    @Test
    void detectsDuplicateInsideSequence(@TempDir Path tmp) throws IOException {
        String yaml = String.join("\n",
                "components:",
                "  schemas:",
                "    S:",
                "      properties:",
                "        a: { type: string }",
                "      properties:",
                "        b: { type: string }",
                "");
        List<Finding> findings = scan(yaml);
        assertEquals(List.of("components.schemas.S.properties"),
                findings.stream().map(f -> f.path).toList());
    }
    @Test
    void cleanDocumentHasNoFindings() {
        String yaml = String.join("\n",
                "paths:",
                "  /a:",
                "    post:",
                "      responses:",
                "        '200': { description: ok }",
                "        '503': { description: nope }",
                "");
        assertEquals(List.of(), scan(yaml));
    }
    record Finding(String path, int line, int column, int firstLine) {}
    private static List<Finding> scan(String text) {
        List<Finding> out = new ArrayList<>();
        Node root;
        try (Reader reader = new java.io.StringReader(text)) {
            root = new Yaml().compose(reader);
        } catch (IOException e) {
            throw new IllegalStateException("cannot read fixture", e);
        }
        walk(root, "", out);
        return out;
    }
    private static void walk(Node node, String path, List<Finding> out) {
        if (node instanceof MappingNode mapping) {
            Map<String, Node> seen = new HashMap<>();
            for (NodeTuple tuple : mapping.getValue()) {
                Node keyNode = tuple.getKeyNode();
                String key = keyNode instanceof ScalarNode scalar ? scalar.getValue() : "<complex>";
                String childPath = path.isEmpty() ? key : path + "." + key;
                Node previous = seen.putIfAbsent(key, keyNode);
                if (previous != null) {
                    Mark mark = keyNode.getStartMark();
                    out.add(new Finding(childPath, mark.getLine() + 1, mark.getColumn() + 1,
                            previous.getStartMark().getLine() + 1));
                }
                walk(tuple.getValueNode(), childPath, out);
            }
        } else if (node instanceof SequenceNode sequence) {
            int index = 0;
            for (Node child : sequence.getValue()) {
                walk(child, path + "[" + (index++) + "]", out);
            }
        }
    }
}
