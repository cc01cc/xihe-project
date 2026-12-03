package com.cc01cc.p.xihe.cp.config;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.networknt.schema.Error;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Loads {@code config-schemas/*.json} for structure/codegen purposes only.
 *
 * <p>task-1537: the generic config write path no longer validates through these JSON Schemas; the
 * single validation source is {@code config_keys.type} + {@code config_keys.constraint}
 * ({@link ConfigKeyValueValidator}). These files remain (a) the input to the UI catalog generators
 * {@code gen-config-schema.mjs} / {@code gen-mock-schema-catalog.mjs} and (b) a human-readable
 * structure example. They are NOT a second validator — do not add validation branches that read
 * them back.</p>
 */
@Component
public class ConfigDomainSchema {

    private static final Logger log = LoggerFactory.getLogger(ConfigDomainSchema.class);

    private final Map<String, Schema> schemas = new HashMap<>();

    /** Original schema nodes, used by the DEV-017 declaration-table startup check. */
    private final Map<String, JsonNode> schemaNodes = new HashMap<>();

    /** PLAN-0556: top-level property names per domain (lockable-key derivation). */
    private final Map<String, Set<String>> properties = new HashMap<>();

    /** PLAN-0556: properties whose declared type is array/object (not lockable scalars). */
    private final Map<String, Set<String>> nonScalarProperties = new HashMap<>();

    private final ObjectMapper objectMapper;

    public ConfigDomainSchema(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    public void init() throws IOException {
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        Resource[] resources = resolver.getResources("classpath:config-schemas/*.json");
        SchemaRegistry registry = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);

        for (Resource resource : resources) {
            String filename = resource.getFilename();
            if (filename == null) {
                continue;
            }
            String domain = filename.replace(".json", "");
            try (InputStream is = resource.getInputStream()) {
                JsonNode schemaNode = objectMapper.readTree(is);
                Schema schema = registry.getSchema(schemaNode.toString(), InputFormat.JSON);
                schemas.put(domain, schema);
                schemaNodes.put(domain, schemaNode);
                Set<String> names = new java.util.LinkedHashSet<>();
                Set<String> nonScalar = new java.util.LinkedHashSet<>();
                JsonNode props = schemaNode.path("properties");
                props.propertyNames().forEach(names::add);
                props.properties().forEach(property -> {
                    JsonNode type = property.getValue().path("type");
                    String typeName = type.isTextual() ? type.asText() : "";
                    boolean structured = "object".equals(typeName) || "array".equals(typeName)
                            || (type.isArray() && (type.toString().contains("\"object\"")
                                    || type.toString().contains("\"array\"")));
                    if (structured) {
                        nonScalar.add(property.getKey());
                    }
                });
                properties.put(domain, Set.copyOf(names));
                nonScalarProperties.put(domain, Set.copyOf(nonScalar));
                log.debug("Loaded JSON Schema for domain: {}", domain);
            }
        }
        log.info("Loaded {} config domain schemas", schemas.size());
    }

    public Set<String> getSupportedDomains() {
        return schemas.keySet();
    }

    public List<String> validate(String domain, JsonNode body) {
        Schema schema = schemas.get(domain);
        if (schema == null) {
            return List.of("Unsupported domain: " + domain);
        }
        List<Error> errors = schema.validate(body.toString(), InputFormat.JSON);
        return errors.stream()
            .map(Error::getMessage)
            .collect(Collectors.toList());
    }

    public boolean hasSchema(String domain) {
        return schemas.containsKey(domain);
    }

    /** PLAN-0556: top-level property names, used to derive the lockable key set. */
    public Set<String> propertyNames(String domain) {
        return properties.getOrDefault(domain, Set.of());
    }

    /** PLAN-0556: true when the key is a scalar (string/number/boolean), not array/object. */
    public boolean isScalarProperty(String domain, String key) {
        return properties.getOrDefault(domain, Set.of()).contains(key)
                && !nonScalarProperties.getOrDefault(domain, Set.of()).contains(key);
    }

    /**
     * DEV-017 §2: a declared key path may point at a nested object leaf (for example
     * {@code model-config.defaults.softThresholdPct}). Walk the schema's {@code properties}
     * chain so startup can reject declarations that name a key no schema owns.
     */
    public boolean hasPropertyPath(String domain, String path) {
        JsonNode schema = schemaNodes.get(domain);
        if (schema == null) {
            return false;
        }
        JsonNode properties = schema.path("properties");
        String remaining = path;
        while (true) {
            if (properties.has(remaining)) {
                return true;
            }
            int dot = remaining.indexOf('.');
            if (dot < 0) {
                return false;
            }
            JsonNode property = properties.path(remaining.substring(0, dot));
            if (property.isMissingNode()) {
                return false;
            }
            properties = property.path("properties");
            remaining = remaining.substring(dot + 1);
        }
    }
}
