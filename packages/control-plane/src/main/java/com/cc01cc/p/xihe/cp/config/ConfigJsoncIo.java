package com.cc01cc.p.xihe.cp.config;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import com.cc01cc.p.xihe.cp.entity.ConfigEntity;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;

/**
 * JSONC import/export cluster formerly embedded in {@link ConfigService}.
 *
 * <p>The write path and row reads are passed in as callbacks so this class never depends on
 * {@link ConfigService}; transaction boundaries stay on the public service wrappers.</p>
 */
@Component
public class ConfigJsoncIo {

    private static final Logger log =
            LoggerFactory.getLogger("com.cc01cc.p.xihe.cp.config.ConfigService");

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ProviderConnectionService providerConnectionService;

    @Autowired
    private EnvOverlayRegistry envOverlay;

    @Autowired
    private ConfigLockService configLocks;

    /** The config service's transactional layer writer. */
    @FunctionalInterface
    public interface LayerWriter {
        void putLayer(String layer, String domain, Map<String, String> entries,
                      String changedBy, UUID userId, UUID workspaceId);
    }

    /** The config service's raw layer read used by export. */
    @FunctionalInterface
    public interface LayerRows {
        List<ConfigEntity> rowsForLayer(String layer, String domain, UUID userId, UUID workspaceId);
    }

    /** PLAN-0307 T2.21: import outcome (credentials are never restored). */
    public record ImportReport(int imported, int skipped, List<String> warnings) {}

    public void importJsoncFromClasspath(String classpath, String layer, UUID userId, UUID workspaceId,
                                         LayerWriter writer) {
        try {
            ClassPathResource resource = new ClassPathResource(classpath);
            if (!resource.exists()) {
                log.warn("JSONC file not found: {}", classpath);
                return;
            }
            try (InputStream is = resource.getInputStream()) {
                String content = new String(is.readAllBytes(), StandardCharsets.UTF_8);
                JsonNode root = objectMapper.readTree(stripJsoncComments(content));
                ImportReport report = importJsoncNode(root, layer, userId, workspaceId, "import", writer);
                if (!report.warnings().isEmpty()) {
                    log.warn("Config import warnings from {}: {}", classpath, report.warnings());
                }
            }
        } catch (IOException e) {
            log.error("Failed to import JSONC from {}: {}", classpath, e.getMessage(), e);
        }
    }

    public ImportReport importJsonc(String jsoncContent, String layer, UUID userId, UUID workspaceId,
                                    String changedBy, LayerWriter writer) {
        String stripped = stripJsoncComments(jsoncContent);
        try {
            JsonNode root = objectMapper.readTree(stripped);
            return importJsoncNode(root, layer, userId, workspaceId, changedBy, writer);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid JSONC content: " + e.getMessage(), e);
        }
    }

    public Optional<Map<String, String>> importDomainEntries(String jsoncContent, String domain) {
        String stripped = stripJsoncComments(jsoncContent);
        try {
            JsonNode root = objectMapper.readTree(stripped);
            JsonNode domainNode = root == null ? null : root.get(domain);
            if (domainNode == null) {
                return Optional.empty();
            }
            if (!domainNode.isObject()) {
                throw new IllegalArgumentException("Imported config domain must be an object: " + domain);
            }
            return Optional.of(configEntries(domainNode));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid JSONC content: " + e.getMessage(), e);
        }
    }

    private ImportReport importJsoncNode(JsonNode root, String layer, UUID userId, UUID workspaceId,
                                         String changedBy, LayerWriter writer) {
        int imported = 0;
        int skipped = 0;
        List<String> warnings = new ArrayList<>();
        Iterator<Map.Entry<String, JsonNode>> fields = root.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String domain = entry.getKey();
            JsonNode domainNode = entry.getValue();
            if ("provider-connections".equals(domain)) {
                // PLAN-0307 T2.21 (decision #37): never restore credentials on
                // import — owner/workspace ids are not portable across instances.
                if (domainNode.isArray() && !domainNode.isEmpty()) {
                    skipped += domainNode.size();
                    warnings.add("provider-connections: " + domainNode.size()
                        + " credential(s) skipped - imports never restore credentials; "
                        + "rebuild them via the provider connections API/UI");
                }
                continue;
            }
            if (domainNode.isObject()) {
                Map<String, String> entries = configEntries(domainNode);
                int before = entries.size();
                Set<String> envLocked = envOverlay.activeOverrides(domain).keySet();
                if (!envLocked.isEmpty()) {
                    entries.keySet().removeIf(envLocked::contains);
                }
                int removed = before - entries.size();
                if (removed > 0) {
                    skipped += removed;
                    warnings.add(domain + ": " + removed + " env-locked key(s) skipped");
                }
                // PLAN-0556: an admin lock is not bypassed by import either.
                Set<String> adminLocked = adminLockedKeys(domain);
                if (!adminLocked.isEmpty()) {
                    int lockedBefore = entries.size();
                    entries.keySet().removeIf(adminLocked::contains);
                    int lockedSkipped = lockedBefore - entries.size();
                    if (lockedSkipped > 0) {
                        skipped += lockedSkipped;
                        warnings.add(domain + ": " + lockedSkipped + " admin-locked key(s) skipped");
                    }
                }
                if (!entries.isEmpty()) {
                    writer.putLayer(layer, domain, entries, changedBy, userId, workspaceId);
                    imported += entries.size();
                }
            }
        }
        return new ImportReport(imported, skipped, warnings);
    }

    private Set<String> adminLockedKeys(String domain) {
        // task-1537 item 1: no config-schemas read on the config write/import path. A domain has
        // lockable keys exactly when the declaration table says so.
        boolean applicable = ConfigPolicy.isAdminLockApplicable(domain);
        return applicable ? configLocks.lockReasons(domain).keySet() : Set.of();
    }

    private static Map<String, String> configEntries(JsonNode domainNode) {
        Map<String, String> entries = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> fields = domainNode.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            // PLAN-0307 T2.17: nested values round-trip as JSON text, not empty scalars.
            JsonNode valueNode = field.getValue();
            String value = valueNode.isNull()
                ? ""
                : (valueNode.isContainerNode() ? valueNode.toString() : valueNode.asText());
            entries.put(field.getKey(), value);
        }
        return entries;
    }

    /**
     * PLAN-0307 T2.21/T2.25: export = config KV (never key columns) + provider
     * connection metadata; `includeSecrets=false` additionally drops plaintext
     * credentials (ciphertext and key version are never exported either way).
     */
    public String exportJsonc(String layer, UUID userId, UUID workspaceId, boolean includeSecrets,
                              LayerRows rows) {
        List<ConfigEntity> configs = new ArrayList<>();
        if ("instance".equals(layer)) {
            for (String domain : ConfigPolicy.DOMAINS) {
                configs.addAll(rows.rowsForLayer(layer, domain, null, null));
            }
        } else {
            for (String domain : ConfigPolicy.DOMAINS) {
                configs.addAll(rows.rowsForLayer(layer, domain, userId, workspaceId));
            }
        }
        Map<String, Map<String, String>> byDomain = new LinkedHashMap<>();
        for (ConfigEntity c : configs) {
            byDomain.computeIfAbsent(c.getDomain(), k -> new LinkedHashMap<>())
                .put(c.getConfigKey(), c.getConfigValue());
        }
        try {
            ObjectNode root = objectMapper.createObjectNode();
            for (Map.Entry<String, Map<String, String>> domainEntry : byDomain.entrySet()) {
                ObjectNode domainNode = root.putObject(domainEntry.getKey());
                domainEntry.getValue().forEach(domainNode::put);
            }
            List<ProviderConnectionService.ConfigExportView> connections =
                    providerConnectionService.listForConfigExport(includeSecrets);
            if (!connections.isEmpty()) {
                ArrayNode connectionNodes = objectMapper.createArrayNode();
                for (ProviderConnectionService.ConfigExportView connection : connections) {
                    ObjectNode node = objectMapper.createObjectNode();
                    node.put("providerId", connection.providerId());
                    node.put("label", connection.label());
                    node.put("ownerType", connection.ownerType());
                    node.put("ownerId", connection.ownerId());
                    if (connection.baseUrl() != null) {
                        node.put("baseUrl", connection.baseUrl());
                    }
                    node.put("status", connection.status());
                    node.put("enabled", connection.enabled());
                    node.put("modelDiscovery", connection.modelDiscovery());
                    if (connection.manualModels() != null) {
                        node.set("manualModels", objectMapper.readTree(connection.manualModels()));
                    }
                    if (includeSecrets && connection.apiKey() != null) {
                        node.put("apiKey", connection.apiKey());
                    }
                    connectionNodes.add(node);
                }
                root.set("provider-connections", connectionNodes);
            }
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(root);
        } catch (JsonProcessingException e) {
            throw new RuntimeException("Failed to serialize export", e);
        }
    }

    static String stripJsoncComments(String jsonc) {
        String[] lines = jsonc.split("\n", -1);
        StringBuilder sb = new StringBuilder(jsonc.length());
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("//")) {
                sb.append('\n');
            } else {
                sb.append(line).append('\n');
            }
        }
        if (sb.length() > 0) {
            sb.setLength(sb.length() - 1);
        }
        return sb.toString();
    }
}
