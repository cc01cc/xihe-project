package com.cc01cc.p.xihe.cp.api;

import org.yaml.snakeyaml.Yaml;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

abstract class OpenApiYamlContractTestBase {
    @SuppressWarnings("unchecked")
    static void assertSourceEnumContains(Map<?, ?> schemas, String schemaName) {
        Map<?, ?> schema = (Map<?, ?>) schemas.get(schemaName);
        assertInstanceOf(Map.class, schema, schemaName + " schema is contracted");
        Map<?, ?> properties = (Map<?, ?>) schema.get("properties");
        Map<?, ?> source = (Map<?, ?>) properties.get("source");
        List<Object> enumValues = (List<Object>) source.get("enum");
        assertTrue(enumValues.contains("scheduled"),
                schemaName + ".source enum must include scheduled (PLAN-0489 T1.3/T1.4)");
    }

    static Set<String> producerStatusLiterals() throws Exception {
        Path producer = Path.of("src", "main", "java", "com", "cc01cc", "p", "xihe", "cp",
                "provider", "ProviderModelDescriptorService.java");
        String source = Files.readString(producer);
        Set<String> literals = new HashSet<>();
        for (String line : source.split("\\R")) {
            Matcher assignment = Pattern.compile(
                    "private static final String (?:READY|INVALID_CREDENTIALS|INVALID_RESPONSE|UNREACHABLE)"
                            + "\\s*=\\s*\"([a-z_]+)\"")
                    .matcher(line);
            if (assignment.find()) {
                literals.add(assignment.group(1));
            }
        }
        return literals;
    }

    static Object resolved(Map<?, ?> document, Object node) {
        Map<?, ?> schemas = (Map<?, ?>) ((Map<?, ?>) document.get("components")).get("schemas");
        Object current = node;
        for (int hop = 0; hop < 8; hop++) {
            if (!(current instanceof Map<?, ?> map)) {
                return current;
            }
            Object ref = map.get("$ref");
            if (!(ref instanceof String text) || !text.startsWith("#/components/schemas/")) {
                return current;
            }
            current = schemas.get(text.substring("#/components/schemas/".length()));
        }
        return current;
    }

    static Set<String> enumValuesOf(Object schemaProperty) {
        Set<String> values = new HashSet<>();
        if (schemaProperty instanceof Map<?, ?> property) {
            Object declared = property.get("enum");
            if (declared instanceof List<?> list) {
                for (Object value : list) {
                    String text = String.valueOf(value).trim().replace("'", "").replace("\"", "");
                    if (!text.isEmpty() && !"null".equals(text)) {
                        values.add(text);
                    }
                }
                return values;
            }
            if (declared != null) {
                return enumValuesOfFromText(String.valueOf(declared));
            }
        } else if (schemaProperty != null) {
            return enumValuesOfFromText(String.valueOf(schemaProperty));
        }
        return values;
    }

    static Set<String> enumValuesOfFromText(String enumText) {
        Matcher matcher = Pattern.compile("enum:\\s*(?:\\[|\u007b)([^\\]}]*)(?:\\]|\\u007d)").matcher(enumText);
        Set<String> values = new HashSet<>();
        if (matcher.find()) {
            for (String value : matcher.group(1).split(",")) {
                String trimmed = value.trim().replace("'", "").replace("\"", "");
                if (!trimmed.isEmpty() && !"null".equals(trimmed)) {
                    values.add(trimmed);
                }
            }
        }
        return values;
    }

    static Set<String> requiredOf(Map<?, ?> schema) {
        Object declared = schema.get("required");
        assertInstanceOf(List.class, declared, "schema must declare required[]");
        return new HashSet<>(((List<?>) declared).stream().map(String::valueOf)
                .collect(Collectors.toSet()));
    }

    static Set<String> minus(Set<String> left, Set<String> right) {
        Set<String> residual = new HashSet<>(left);
        residual.removeAll(right);
        return residual;
    }

    static Map<?, ?> parseContract() throws Exception {
        Path contract = Path.of("..", "..", "spec", "protocol", "http", "openapi.yaml");
        try (InputStream input = Files.newInputStream(contract)) {
            Map<?, ?> document = (Map<?, ?>) new Yaml().load(input);
            Map<?, ?> components = (Map<?, ?>) document.get("components");
            assertInstanceOf(Map.class, components, "components must be contracted");
            return document;
        }
    }
}
