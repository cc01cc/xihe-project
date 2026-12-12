package com.cc01cc.p.xihe.cp.plugin;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

public final class PluginManifestValidator {
    public static final int MAX_MANIFEST_BYTES = 262_144;
    public static final String ERROR_CODE = "PLUGIN_MANIFEST_INVALID";
    static final ObjectMapper MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    static final Pattern ID_PATTERN =
            Pattern.compile("^[a-z0-9][a-z0-9-]*(\\.[a-z0-9][a-z0-9-]*)+$");
    static final Pattern SEMVER_PATTERN =
            Pattern.compile("^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)(-[0-9A-Za-z.-]+)?$");
    static final Pattern DIGEST_PATTERN = Pattern.compile("^sha256:[a-f0-9]{64}$");
    static final Pattern XH_API_PATTERN =
            Pattern.compile("^(>=|\\^|~)?[0-9]+\\.[0-9]+(\\.[0-9]+)?$");
    static final Pattern ENDPOINT_PATTERN = Pattern.compile("^https?://[^\\s]+$");
    static final Pattern ACTION_NAME_PATTERN = Pattern.compile("^[a-z][a-z0-9_.-]{0,63}$");
    static final Pattern ATOM_NAME_PATTERN = Pattern.compile("^[a-z][a-z0-9_]{0,31}$");
    static final Pattern CONTENT_TYPE_PATTERN = Pattern.compile("^[a-z]+/[a-z0-9.+-]+$");
    static final Set<String> TOP_FIELDS = Set.of("manifestVersion", "id", "title",
            "description", "version", "digest", "source", "runtime", "actions", "requestedAtoms",
            "limits", "storage", "compatibility");
    static final Set<String> TOP_REQUIRED = Set.of("manifestVersion", "id", "version",
            "digest", "runtime", "actions", "requestedAtoms", "compatibility");
    static final Set<String> HTTP_FIELDS = Set.of("kind", "endpoint");
    static final Set<String> STDIO_FIELDS = Set.of("kind", "command", "args", "workdir");
    static final Set<String> ACTION_FIELDS = Set.of("name", "title", "actionClass",
            "resourceType");
    static final Set<String> LIMITS_FIELDS = Set.of("timeoutMs", "maxConcurrency");
    static final Set<String> STORAGE_FIELDS = Set.of("kv", "collections", "blobs");
    static final Set<String> KV_FIELDS = Set.of("namespaces", "maxKeys", "maxValueBytes",
            "ttlSecondsMax");
    static final Set<String> COLLECTION_FIELDS = Set.of("name", "docBytesMax", "fields",
            "indexes");
    static final Set<String> INDEX_FIELDS = Set.of("name", "fields", "unique");
    static final Set<String> BLOBS_FIELDS = Set.of("maxBytes", "contentTypes");
    static final Set<String> ATOM_VALUES = Set.of("plugin:manage", "plugin:bind",
            "plugin:invoke", "plugin:data");
    static final Set<String> ACTION_CLASSES = Set.of("read", "write", "exec", "network");
    static final int MAX_INDEXES_PER_PLUGIN = 12;
    private PluginManifestValidator() {}

    /** Code-point ordering used by deterministic action sorting; kept for tests. */
    static int compareCodePoints(String left, String right) {
        return PluginManifestValidatorRules.compareCodePoints(left, right);
    }
    public static PluginManifest validate(byte[] rawBytes, String expectedSource) {
        if (rawBytes == null || rawBytes.length == 0) {
            throw PluginManifestValidatorRules.invalid("manifest is empty");
        }
        if (rawBytes.length > MAX_MANIFEST_BYTES) {
            throw PluginManifestValidatorRules.invalid("manifest exceeds " + MAX_MANIFEST_BYTES + " bytes");
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(rawBytes);
        } catch (JacksonException e) {
            throw new CpApiException(HttpStatus.UNPROCESSABLE_ENTITY, ERROR_CODE,
                    "manifest is not valid JSON", e);
        }
        if (!root.isObject()) {
            throw PluginManifestValidatorRules.invalid("manifest must be a JSON object");
        }
        PluginManifestValidatorRules.requireObject(root, "$", TOP_FIELDS, TOP_REQUIRED);
        String manifestVersion = PluginManifestValidatorRules.requireField(root, "manifestVersion", 1, 16, null);
        if (!"1".equals(manifestVersion)) {
            throw PluginManifestValidatorRules.invalid("manifestVersion must be \"1\"");
        }
        String id = PluginManifestValidatorRules.requireField(root, "id", 1, 128, ID_PATTERN);
        String version = PluginManifestValidatorRules.requireField(root, "version", 1, 64, SEMVER_PATTERN);
        String digest = PluginManifestValidatorRules.requireField(root, "digest", 1, 80, DIGEST_PATTERN);
        PluginManifestValidatorRules.optionalText(root, "title", 1, 80, null);
        PluginManifestValidatorRules.optionalText(root, "description", 0, 800, null);
        String declaredSource = PluginManifestValidatorRules.optionalText(root, "source", 1, 16, null);
        if (declaredSource != null) {
            if (!Plugin.SOURCE_BUILTIN.equals(declaredSource)
                    && !Plugin.SOURCE_THIRD_PARTY.equals(declaredSource)) {
                throw PluginManifestValidatorRules.invalid("source must be builtin or third-party");
            }
            if (!declaredSource.equals(expectedSource)) {
                throw PluginManifestValidatorRules.invalid("source " + declaredSource + " does not match the package directory");
            }
        }
        boolean builtin = Plugin.SOURCE_BUILTIN.equals(expectedSource);
        if (builtin && !id.startsWith("official.")) {
            throw PluginManifestValidatorRules.invalid("a builtin plugin id must start with official.");
        }
        if (!builtin && id.startsWith("official.")) {
            throw PluginManifestValidatorRules.invalid("the official. prefix is reserved for builtin packages");
        }
        String runtimeKind = validateRuntime(root.get("runtime"));
        List<PluginManifest.Action> actions = validateActions(root.get("actions"));
        List<String> requestedAtoms = validateRequestedAtoms(root.get("requestedAtoms"));
        PluginManifest.Limits limits = validateLimits(root.get("limits"));
        validateStorage(root.get("storage"));
        PluginManifestValidatorRules.validateCompatibility(root.get("compatibility"));
        String computed = computeDigest(root);
        if (!computed.equals(digest)) {
            throw PluginManifestValidatorRules.invalid("digest mismatch: manifest declares " + digest + " but canonical form is "
                    + computed);
        }
        String effectiveSource = declaredSource == null ? expectedSource : declaredSource;
        return new PluginManifest(id, version, digest, effectiveSource, manifestVersion, actions,
                requestedAtoms, limits, root);
    }
    public static String computeDigest(JsonNode manifest) {
        ObjectNode canonical = (ObjectNode) manifest.deepCopy();
        canonical.remove("digest");
        String json = PluginManifestValidatorRules.canonicalJson(canonical);
        return "sha256:" + PluginManifestValidatorRules.sha256Hex(json.getBytes(StandardCharsets.UTF_8));
    }
    public static boolean isNewerVersion(String candidate, String current) {
        int[] left = versionNumbers(candidate);
        int[] right = versionNumbers(current);
        for (int i = 0; i < Math.min(left.length, right.length); i++) {
            if (left[i] != right[i]) {
                return left[i] > right[i];
            }
        }
        return left.length > right.length;
    }
    private static int[] versionNumbers(String version) {
        return version.split("-")[0].split("\\.").length == 0 ? new int[0] : java.util.Arrays.stream(
                version.split("-")[0].split("\\.")).mapToInt(Integer::parseInt).toArray();
    }
    private static String validateRuntime(JsonNode runtime) {
        if (!runtime.isObject()) {
            throw PluginManifestValidatorRules.invalid("runtime must be an object");
        }
        String kind = PluginManifestValidatorRules.requireField(runtime, "kind", 1, 32, null);
        if ("mcp-http".equals(kind)) {
            PluginManifestValidatorRules.requireObject(runtime, "runtime", HTTP_FIELDS, Set.of("kind", "endpoint"));
            PluginManifestValidatorRules.requireValue(runtime.get("endpoint"), "runtime.endpoint", 1, 512, ENDPOINT_PATTERN);
            return kind;
        }
        if ("mcp-stdio".equals(kind)) {
            PluginManifestValidatorRules.requireObject(runtime, "runtime", STDIO_FIELDS, Set.of("kind", "command"));
            PluginManifestValidatorRules.requireValue(runtime.get("command"), "runtime.command", 1, 256, null);
            JsonNode args = runtime.get("args");
            if (args != null && !args.isNull()) {
                if (!args.isArray()) {
                    throw PluginManifestValidatorRules.invalid("runtime.args must be an array");
                }
                if (args.size() > 32) {
                    throw PluginManifestValidatorRules.invalid("runtime.args allows at most 32 entries");
                }
                for (JsonNode arg : args) {
                    if (!arg.isTextual() || arg.asText().length() > 512) {
                        throw PluginManifestValidatorRules.invalid("runtime.args entries must be strings of at most 512 chars");
                    }
                }
            }
            JsonNode workdir = runtime.get("workdir");
            if (workdir != null && !workdir.isNull()) {
                if (!workdir.isTextual() || workdir.asText().length() > 256) {
                    throw PluginManifestValidatorRules.invalid("runtime.workdir must be a string of at most 256 chars");
                }
            }
            return kind;
        }
        throw PluginManifestValidatorRules.invalid("runtime.kind must be mcp-http or mcp-stdio");
    }
    private static List<PluginManifest.Action> validateActions(JsonNode actions) {
        if (!actions.isArray()) {
            throw PluginManifestValidatorRules.invalid("actions must be an array");
        }
        if (actions.size() < 1 || actions.size() > 64) {
            throw PluginManifestValidatorRules.invalid("actions must declare 1 to 64 entries");
        }
        Set<String> names = new HashSet<>();
        List<PluginManifest.Action> parsed = new ArrayList<>();
        for (int i = 0; i < actions.size(); i++) {
            JsonNode action = actions.get(i);
            if (!action.isObject()) {
                throw PluginManifestValidatorRules.invalid("actions[" + i + "] must be an object");
            }
            PluginManifestValidatorRules.requireObject(action, "actions[" + i + "]", ACTION_FIELDS, Set.of("name", "actionClass"));
            String name = PluginManifestValidatorRules.requireField(action, "name", 1, 64, ACTION_NAME_PATTERN);
            if (name.startsWith("sys_") || name.startsWith("_")) {
                throw PluginManifestValidatorRules.invalid("actions[" + i + "].name uses a reserved prefix");
            }
            if (!names.add(name)) {
                throw PluginManifestValidatorRules.invalid("action names must be unique: " + name);
            }
            String title = PluginManifestValidatorRules.optionalText(action, "title", 0, 80, null);
            String actionClass = PluginManifestValidatorRules.requireField(action, "actionClass", 1, 16, null);
            if (!ACTION_CLASSES.contains(actionClass)) {
                throw PluginManifestValidatorRules.invalid("actions[" + i + "].actionClass must be read|write|exec|network");
            }
            String resourceType = PluginManifestValidatorRules.optionalText(action, "resourceType", 1, 32,
                    ATOM_NAME_PATTERN);
            parsed.add(new PluginManifest.Action(name, title, actionClass, resourceType));
        }
        return parsed;
    }
    private static List<String> validateRequestedAtoms(JsonNode atoms) {
        if (!atoms.isArray()) {
            throw PluginManifestValidatorRules.invalid("requestedAtoms must be an array");
        }
        if (atoms.size() > 4) {
            throw PluginManifestValidatorRules.invalid("requestedAtoms allows at most 4 entries");
        }
        List<String> parsed = new ArrayList<>();
        for (int i = 0; i < atoms.size(); i++) {
            JsonNode atom = atoms.get(i);
            if (!atom.isTextual() || !ATOM_VALUES.contains(atom.asText())) {
                throw PluginManifestValidatorRules.invalid("requestedAtoms[" + i + "] must be one of " + ATOM_VALUES);
            }
            if (parsed.contains(atom.asText())) {
                throw PluginManifestValidatorRules.invalid("requestedAtoms must be unique");
            }
            parsed.add(atom.asText());
        }
        return parsed;
    }
    private static PluginManifest.Limits validateLimits(JsonNode limits) {
        int timeoutMs = 5000;
        int maxConcurrency = 4;
        if (limits == null || limits.isNull()) {
            return new PluginManifest.Limits(timeoutMs, maxConcurrency);
        }
        if (!limits.isObject()) {
            throw PluginManifestValidatorRules.invalid("limits must be an object");
        }
        PluginManifestValidatorRules.rejectUnknownFields(limits, "limits", LIMITS_FIELDS);
        timeoutMs = PluginManifestValidatorRules.integer(limits, "timeoutMs", 1000, 60000, timeoutMs);
        maxConcurrency = PluginManifestValidatorRules.integer(limits, "maxConcurrency", 1, 32, maxConcurrency);
        return new PluginManifest.Limits(timeoutMs, maxConcurrency);
    }
    private static void validateStorage(JsonNode storage) {
        if (storage == null || storage.isNull()) {
            return;
        }
        if (!storage.isObject()) {
            throw PluginManifestValidatorRules.invalid("storage must be an object");
        }
        PluginManifestValidatorRules.rejectUnknownFields(storage, "storage", STORAGE_FIELDS);
        validateKv(storage.get("kv"));
        validateCollections(storage.get("collections"));
        PluginManifestValidatorRules.validateBlobs(storage.get("blobs"));
    }
    private static void validateKv(JsonNode kv) {
        if (kv == null || kv.isNull()) {
            return;
        }
        if (!kv.isObject()) {
            throw PluginManifestValidatorRules.invalid("storage.kv must be an object");
        }
        PluginManifestValidatorRules.rejectUnknownFields(kv, "storage.kv", KV_FIELDS);
        JsonNode namespaces = kv.get("namespaces");
        if (namespaces != null && !namespaces.isNull()) {
            if (!namespaces.isArray() || namespaces.size() < 1 || namespaces.size() > 8) {
                throw PluginManifestValidatorRules.invalid("storage.kv.namespaces must declare 1 to 8 entries");
            }
            Set<String> seen = new HashSet<>();
            int index = 0;
            for (JsonNode namespace : namespaces) {
                PluginManifestValidatorRules.requireValue(namespace, "storage.kv.namespaces[" + index + "]", 1, 32,
                        ATOM_NAME_PATTERN);
                if (!seen.add(namespace.asText())) {
                    throw PluginManifestValidatorRules.invalid("storage.kv.namespaces must be unique");
                }
                index++;
            }
        }
        PluginManifestValidatorRules.integer(kv, "maxKeys", 1, 20000, 10000);
        PluginManifestValidatorRules.integer(kv, "maxValueBytes", 1, 262144, 65536);
        PluginManifestValidatorRules.integer(kv, "ttlSecondsMax", 60, 7_776_000, 2_592_000);
    }
    private static void validateCollections(JsonNode collections) {
        if (collections == null || collections.isNull()) {
            return;
        }
        if (!collections.isArray()) {
            throw PluginManifestValidatorRules.invalid("storage.collections must be an array");
        }
        if (collections.size() > 8) {
            throw PluginManifestValidatorRules.invalid("storage.collections allows at most 8 entries");
        }
        Set<String> names = new HashSet<>();
        int totalIndexes = 0;
        for (int i = 0; i < collections.size(); i++) {
            JsonNode collection = collections.get(i);
            String path = "storage.collections[" + i + "]";
            if (!collection.isObject()) {
                throw PluginManifestValidatorRules.invalid(path + " must be an object");
            }
            PluginManifestValidatorRules.requireObject(collection, path, COLLECTION_FIELDS, Set.of("name", "fields"));
            String name = PluginManifestValidatorRules.requireField(collection, "name", 1, 32, ATOM_NAME_PATTERN);
            if (!names.add(name)) {
                throw PluginManifestValidatorRules.invalid("storage.collections names must be unique: " + name);
            }
            PluginManifestValidatorRules.integer(collection, "docBytesMax", 1, 1_048_576, 262_144);
            List<PluginIndexDeclaration.DeclaredField> fields = PluginManifestValidatorRules.declaredFields(collection, path);
            List<String> fieldNames = new ArrayList<>(fields.size());
            for (PluginIndexDeclaration.DeclaredField field : fields) {
                fieldNames.add(field.name());
            }
            totalIndexes += PluginManifestValidatorRules.validateIndexes(collection.get("indexes"), path, name, fieldNames);
        }
        if (totalIndexes > MAX_INDEXES_PER_PLUGIN) {
            throw PluginManifestValidatorRules.invalid("declared indexes exceed " + MAX_INDEXES_PER_PLUGIN + " per plugin");
        }
    }
}
