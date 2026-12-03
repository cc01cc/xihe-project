package com.cc01cc.p.xihe.cp.architecture;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** task-1822: CP-owned Java sources use Jackson 3 and never import Jackson 2 core or databind. */
class Jackson3OnlySourceScanTest {

    private static final List<Path> SOURCE_ROOTS = List.of(
            Path.of("src/main/java"), Path.of("src/test/java"));

    private static final Pattern JACKSON2 = Pattern.compile(
            "\\bcom\\.fasterxml\\.jackson\\.(?:core|databind|datatype|module|dataformat)"
                    + "(?:\\.[A-Za-z_$][\\w$]*)*");

    @Test
    void cpSourcesDoNotUseJackson2CoreOrDatabind() throws IOException {
        Map<String, String> sources = new LinkedHashMap<>();
        for (Path root : SOURCE_ROOTS) {
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                    sources.put(file.toString().replace('\\', '/'), Files.readString(file));
                }
            }
        }

        List<String> violations = scanSources(sources);
        assertEquals(List.of(), violations,
                "CP-owned code must use tools.jackson. Jackson 2 core/databind is allowed only "
                        + "behind a registered third-party boundary, never imported by XH sources: "
                        + violations);
    }

    @Test
    void pomDropsTheJackson2StarterBridge() throws IOException {
        String pom = Files.readString(Path.of("pom.xml"));
        assertFalse(pom.contains("<artifactId>spring-boot-jackson2</artifactId>"),
                "the CP no longer needs Spring Boot's Jackson 2 bridge");
    }

    @Test
    void gateDetectsCodeAndIgnoresCommentsStringsAndAnnotations() {
        Map<String, String> fixtures = new LinkedHashMap<>();
        fixtures.put("bad/FullyQualified.java", String.join("\n",
                "class FullyQualified {",
                "    com.fasterxml.jackson.databind.JsonNode node;",
                "}"));
        fixtures.put("bad/Imported.java", String.join("\n",
                "import com.fasterxml.jackson.core.JsonFactory;",
                "class Imported {}"));
        fixtures.put("clean/Comments.java", String.join("\n",
                "// com.fasterxml.jackson.databind.ObjectMapper is intentionally mentioned",
                "class Comments {",
                "    String note = \"com.fasterxml.jackson.core.JsonFactory\";",
                "}"));
        fixtures.put("clean/Annotations.java", String.join("\n",
                "import com.fasterxml.jackson.annotation.JsonProperty;",
                "class Annotations {",
                "    @JsonProperty String value;",
                "}"));
        fixtures.put("clean/Jackson3.java", String.join("\n",
                "import tools.jackson.databind.JsonNode;",
                "class Jackson3 {",
                "    JsonNode value;",
                "}"));

        assertEquals(List.of(
                        "bad/FullyQualified.java:2 com.fasterxml.jackson.databind.JsonNode",
                        "bad/Imported.java:1 com.fasterxml.jackson.core.JsonFactory"),
                scanSources(fixtures));
    }

    static List<String> scanSources(Map<String, String> sources) {
        List<String> violations = new ArrayList<>();
        for (Map.Entry<String, String> entry : sources.entrySet()) {
            String code = maskCommentsAndLiterals(entry.getValue());
            String[] lines = code.split("\n", -1);
            for (int index = 0; index < lines.length; index++) {
                Matcher matcher = JACKSON2.matcher(lines[index]);
                while (matcher.find()) {
                    violations.add(entry.getKey() + ":" + (index + 1) + " " + matcher.group());
                }
            }
        }
        return List.copyOf(violations);
    }

    /** Replaces comments and literal bodies with spaces while preserving line boundaries. */
    private static String maskCommentsAndLiterals(String source) {
        StringBuilder masked = new StringBuilder(source.length());
        int index = 0;
        while (index < source.length()) {
            char current = source.charAt(index);
            char next = index + 1 < source.length() ? source.charAt(index + 1) : '\0';
            if (current == '/' && next == '/') {
                masked.append("  ");
                index += 2;
                while (index < source.length() && source.charAt(index) != '\n') {
                    masked.append(' ');
                    index++;
                }
                continue;
            }
            if (current == '/' && next == '*') {
                masked.append("  ");
                index += 2;
                while (index < source.length()) {
                    char block = source.charAt(index);
                    char blockNext = index + 1 < source.length() ? source.charAt(index + 1) : '\0';
                    if (block == '*' && blockNext == '/') {
                        masked.append("  ");
                        index += 2;
                        break;
                    }
                    masked.append(block == '\n' ? '\n' : ' ');
                    index++;
                }
                continue;
            }
            if (current == '"' || current == '\'') {
                char quote = current;
                masked.append(' ');
                index++;
                while (index < source.length()) {
                    char literal = source.charAt(index);
                    if (literal == '\\' && index + 1 < source.length()) {
                        masked.append(' ');
                        masked.append(source.charAt(index + 1) == '\n' ? '\n' : ' ');
                        index += 2;
                        continue;
                    }
                    masked.append(literal == '\n' ? '\n' : ' ');
                    index++;
                    if (literal == quote) {
                        break;
                    }
                }
                continue;
            }
            masked.append(current);
            index++;
        }
        return masked.toString();
    }
}
