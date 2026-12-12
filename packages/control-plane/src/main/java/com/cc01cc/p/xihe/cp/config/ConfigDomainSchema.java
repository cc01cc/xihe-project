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

@Component
public class ConfigDomainSchema {
    private static final Logger log = LoggerFactory.getLogger(ConfigDomainSchema.class);
    private final Map<String, Schema> schemas = new HashMap<>();
    private final Map<String, JsonNode> schemaNodes = new HashMap<>();
    private final Map<String, Set<String>> properties = new HashMap<>();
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
    public Set<String> propertyNames(String domain) {
        return properties.getOrDefault(domain, Set.of());
    }
    public boolean isScalarProperty(String domain, String key) {
        return properties.getOrDefault(domain, Set.of()).contains(key)
                && !nonScalarProperties.getOrDefault(domain, Set.of()).contains(key);
    }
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
