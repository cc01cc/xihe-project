package com.cc01cc.p.xihe.cp.plugin;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import java.io.StringWriter;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Static rule helpers for {@link PluginManifestValidator}. */
final class PluginManifestValidatorRules {

    private PluginManifestValidatorRules() {
    }

    static int validateIndexes(JsonNode indexes, String path, String collectionName,
            List<String> declaredFields) {
        if (indexes == null || indexes.isNull()) {
            return 0;
        }
        if (!indexes.isArray()) {
            throw invalid(path + ".indexes must be an array");
        }
        if (indexes.size() > 4) {
            throw invalid(path + ".indexes allows at most 4 entries");
        }
        Set<String> names = new HashSet<>();
        for (int i = 0; i < indexes.size(); i++) {
            JsonNode index = indexes.get(i);
            JsonNode indexPath = indexes.get(i);
            String label = path + ".indexes[" + i + "]";
            if (!index.isObject()) {
                throw invalid(label + " must be an object");
            }
            requireObject(index, label, PluginManifestValidator.INDEX_FIELDS, Set.of("name", "fields"));
            String name = requireField(index, "name", 1, 32, PluginManifestValidator.ATOM_NAME_PATTERN);
            if (!names.add(name)) {
                throw invalid(label + ".name must be unique within " + collectionName);
            }
            List<String> fields = stringList(index.get("fields"), label + ".fields", 1, 4,
                    PluginManifestValidator.ATOM_NAME_PATTERN);
            for (String field : fields) {
                if (!declaredFields.contains(field)) {
                    throw invalid(label + ".fields references undeclared field " + field);
                }
            }
            JsonNode unique = index.get("unique");
            if (unique != null && !unique.isNull() && !unique.isBoolean()) {
                throw invalid(label + ".unique must be a boolean");
            }
            if (indexPath == null) {
                throw invalid(label + " is missing");
            }
        }
        return indexes.size();
    }
    static List<PluginIndexDeclaration.DeclaredField> declaredFields(JsonNode collection,
            String path) {
        JsonNode fields = collection.get("fields");
        String label = path + ".fields";
        if (fields == null || !fields.isArray()) {
            throw invalid(label + " must be an array");
        }
        if (fields.size() < 1 || fields.size() > 8) {
            throw invalid(label + " allows 1 to 8 entries");
        }
        List<PluginIndexDeclaration.DeclaredField> declared = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (int i = 0; i < fields.size(); i++) {
            JsonNode field = fields.get(i);
            String fieldPath = label + "[" + i + "]";
            if (!field.isObject()) {
                throw invalid(fieldPath + " must be an object with name and type");
            }
            requireObject(field, fieldPath, Set.of("name", "type"), Set.of("name", "type"));
            String name = requireValue(field.get("name"), fieldPath + ".name", 1, 32,
                    PluginManifestValidator.ATOM_NAME_PATTERN);
            if (!names.add(name)) {
                throw invalid(fieldPath + ".name is declared twice in " + label + ": " + name);
            }
            JsonNode type = field.get("type");
            if (type == null || !type.isTextual()
                    || !PluginIndexDeclaration.FIELD_TYPES.contains(type.asText())) {
                throw invalid(fieldPath + ".type must be one of string/number/boolean/date"
                        + " (field " + name + "): "
                        + (type == null ? "missing" : type.isTextual() ? type.asText()
                                : type.toString()));
            }
            declared.add(new PluginIndexDeclaration.DeclaredField(name, type.asText()));
        }
        return declared;
    }
    static void validateBlobs(JsonNode blobs) {
        if (blobs == null || blobs.isNull()) {
            return;
        }
        if (!blobs.isObject()) {
            throw invalid("storage.blobs must be an object");
        }
        rejectUnknownFields(blobs, "storage.blobs", PluginManifestValidator.BLOBS_FIELDS);
        integer(blobs, "maxBytes", 1, 1_073_741_824, 104_857_600);
        JsonNode contentTypes = blobs.get("contentTypes");
        if (contentTypes != null && !contentTypes.isNull()) {
            if (!contentTypes.isArray() || contentTypes.size() > 16) {
                throw invalid("storage.blobs.contentTypes allows at most 16 entries");
            }
            for (JsonNode contentType : contentTypes) {
                if (!contentType.isTextual()
                        || !PluginManifestValidator.CONTENT_TYPE_PATTERN.matcher(contentType.asText()).matches()) {
                    throw invalid("storage.blobs.contentTypes entries must be mime types");
                }
            }
        }
    }
    static void validateCompatibility(JsonNode compatibility) {
        if (!compatibility.isObject()) {
            throw invalid("compatibility must be an object");
        }
        requireObject(compatibility, "compatibility", Set.of("xhApi"), Set.of("xhApi"));
        requireValue(compatibility.get("xhApi"), "compatibility.xhApi", 1, 16, PluginManifestValidator.XH_API_PATTERN);
    }
    static List<String> stringList(JsonNode node, String path, int min, int max,
            Pattern pattern) {
        if (!node.isArray()) {
            throw invalid(path + " must be an array");
        }
        if (node.size() < min || node.size() > max) {
            throw invalid(path + " allows " + min + " to " + max + " entries");
        }
        List<String> values = new ArrayList<>();
        for (int i = 0; i < node.size(); i++) {
            String value = requireValue(node.get(i), path + "[" + i + "]", 1, 32, pattern);
            if (values.contains(value)) {
                throw invalid(path + " must be unique");
            }
            values.add(value);
        }
        return values;
    }
    static void requireObject(JsonNode node, String path, Set<String> allowed,
            Set<String> required) {
        if (!node.isObject()) {
            throw invalid(path + " must be an object");
        }
        rejectUnknownFields(node, path, allowed);
        List<String> missing = new ArrayList<>();
        for (String field : required) {
            if (node.has(field)) {
                continue;
            }
            missing.add(field);
        }
        if (!missing.isEmpty()) {
            throw invalid(path + " is missing required fields " + missing);
        }
    }
    static void rejectUnknownFields(JsonNode node, String path, Set<String> allowed) {
        node.propertyNames().forEach(field -> {
            if (!allowed.contains(field)) {
                throw invalid(path + " has unknown field " + field);
            }
        });
    }
    static String requireField(JsonNode node, String field, int min, int max,
            Pattern pattern) {
        JsonNode value = node == null ? null : node.get(field);
        if (value == null || value.isNull()) {
            throw invalid(field + " is required");
        }
        return requireValue(value, field, min, max, pattern);
    }
    static String requireValue(JsonNode value, String path, int min, int max,
            Pattern pattern) {
        if (value == null || value.isNull() || !value.isTextual()) {
            throw invalid(path + " must be a string");
        }
        String text = value.asText();
        if (text.length() < min || text.length() > max) {
            throw invalid(path + " length must be between " + min + " and " + max);
        }
        if (pattern != null && !pattern.matcher(text).matches()) {
            throw invalid(path + " does not match " + pattern.pattern());
        }
        return text;
    }
    static String optionalText(Object node, String field, int min, int max, Pattern pattern) {
        JsonNode value = node instanceof JsonNode json ? json.get(field) : null;
        if (value == null || value.isNull()) {
            return null;
        }
        return requireValue(value, field, min, max, pattern);
    }
    static int integer(Object node, String field, int min, int max, int defaultValue) {
        JsonNode value = node instanceof JsonNode json ? json.get(field) : null;
        if (value == null || value.isNull()) {
            return defaultValue;
        }
        if (!value.isIntegralNumber()) {
            throw invalid(field + " must be an integer");
        }
        long number = value.asLong();
        if (number < min || number > max) {
            throw invalid(field + " must be between " + min + " and " + max);
        }
        return (int) number;
    }
    static CpApiException invalid(String detail) {
        return new CpApiException(HttpStatus.UNPROCESSABLE_ENTITY, PluginManifestValidator.ERROR_CODE, detail);
    }
    static String canonicalJson(JsonNode node) {
        StringWriter writer = new StringWriter();
        try (JsonGenerator generator = PluginManifestValidator.MAPPER.createGenerator(writer)) {
            writeCanonical(generator, node);
        } catch (JacksonException e) {
            throw new IllegalStateException("cannot canonicalize plugin manifest", e);
        }
        return writer.toString();
    }
    static void writeCanonical(JsonGenerator generator, JsonNode node) {
        if (node.isObject()) {
            generator.writeStartObject();
            List<String> names = new ArrayList<>();
            node.propertyNames().forEach(names::add);
            names.sort(PluginManifestValidatorRules::compareCodePoints);
            for (String name : names) {
                generator.writeName(name);
                writeCanonical(generator, node.get(name));
            }
            generator.writeEndObject();
            return;
        }
        if (node.isArray()) {
            generator.writeStartArray();
            for (JsonNode child : node) {
                writeCanonical(generator, child);
            }
            generator.writeEndArray();
            return;
        }
        generator.writeTree(node);
    }
    static int compareCodePoints(String left, String right) {
        int i = 0;
        int j = 0;
        while (i < left.length() && j < right.length()) {
            int a = left.codePointAt(i);
            int b = right.codePointAt(j);
            if (a != b) {
                return a < b ? -1 : 1;
            }
            i += Character.charCount(a);
            j += Character.charCount(b);
        }
        return Integer.compare(left.length() - i, right.length() - j);
    }
    static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(bytes);
            return hex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
    static String hex(byte[] bytes) {
        StringBuilder builder = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            builder.append(String.format(Locale.ROOT, "%02x", value));
        }
        return builder.toString();
    }
}
