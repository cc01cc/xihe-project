package com.cc01cc.p.xihe.cp.plugin;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class PluginRunCatalogSnapshotService {
    private static final Logger log = LoggerFactory.getLogger(PluginRunCatalogSnapshotService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String KEY_CATALOG_VERSION = "catalogVersion";
    private static final String KEY_ITEMS = "items";
    private static final String KEY_CAPTURED_AT = "capturedAt";
    private static final String KEY_SNAPSHOT_SOURCE = "snapshotSource";
    private static final String SOURCE_ADMISSION = "admission";
    private static final String SOURCE_INHERITED = "inherited";
    private final SessionPluginBindingRepository attachments;
    private final ChatRunRepository runs;
    private final boolean enabled;
    public PluginRunCatalogSnapshotService(SessionPluginBindingRepository attachments,
            ChatRunRepository runs,
            @Value("${cp.plugin.enabled:false}") boolean enabled) {
        this.attachments = attachments;
        this.runs = runs;
        this.enabled = enabled;
    }
    public JsonNode capture(UUID sessionId) {
        if (!enabled || sessionId == null) {
            return MAPPER.createObjectNode();
        }
        try {
            List<SessionPluginBinding> active =
                    attachments.findBySessionIdAndDetachedAtIsNullOrderByAttachedAtAsc(sessionId);
            ObjectNode document = MAPPER.createObjectNode();
            document.put(KEY_CATALOG_VERSION, attachments.maxRevision(sessionId));
            document.put(KEY_CAPTURED_AT, Instant.now().toString());
            document.put(KEY_SNAPSHOT_SOURCE, SOURCE_ADMISSION);
            ArrayNode items = document.putArray(KEY_ITEMS);
            for (SessionPluginBinding attachment : active) {
                JsonNode frozen = attachment.getSnapshot();
                if (frozen == null || !frozen.isObject()) {
                    continue;
                }
                ObjectNode item = items.addObject();
                item.put("bindingId", attachment.getBindingId().toString());
                item.put("pluginId", frozen.path("pluginId").asText(""));
                item.put("version", frozen.path("version").asText(""));
                item.put("digest", frozen.path("digest").asText(""));
                item.put("state", frozen.path("state").asText(""));
                item.put("revision", attachment.getRevision());
            }
            return document;
        } catch (RuntimeException failure) {
            log.warn("plugin catalog snapshot capture failed session={} failureType={}",
                    sessionId, failure.getClass().getSimpleName(), failure);
            return MAPPER.createObjectNode();
        }
    }
    public Optional<PluginRunSnapshot> snapshotOf(ChatRun run) {
        return run == null ? Optional.empty() : parse(run.getPluginSnapshot());
    }
    public Optional<PluginRunSnapshot> snapshotForRun(String runId) {
        if (runId == null || runId.isBlank()) {
            return Optional.empty();
        }
        UUID id;
        try {
            id = UUID.fromString(runId.trim());
        } catch (IllegalArgumentException notAnId) {
            return Optional.empty();
        }
        return runs.findById(id).flatMap(this::snapshotOf);
    }
    public static JsonNode inherited(JsonNode source) {
        if (source == null || source.isEmpty()) {
            return MAPPER.createObjectNode();
        }
        JsonNode copy = source.deepCopy();
        if (copy.isObject()) {
            ((ObjectNode) copy).put(KEY_SNAPSHOT_SOURCE, SOURCE_INHERITED);
        }
        return copy;
    }
    private Optional<PluginRunSnapshot> parse(JsonNode document) {
        if (document == null || document.isEmpty() || !document.has(KEY_ITEMS)) {
            return Optional.empty();
        }
        JsonNode itemNodes = document.get(KEY_ITEMS);
        if (!itemNodes.isArray()) {
            return Optional.empty();
        }
        List<Item> items = new ArrayList<>();
        for (JsonNode itemNode : itemNodes) {
            if (!itemNode.isObject()) {
                return Optional.empty();
            }
            String pluginId = itemNode.path("pluginId").asText("");
            String version = itemNode.path("version").asText("");
            String digest = itemNode.path("digest").asText("");
            if (pluginId.isEmpty() || version.isEmpty() || digest.isEmpty()) {
                return Optional.empty();
            }
            UUID bindingId;
            try {
                bindingId = UUID.fromString(itemNode.path("bindingId").asText(""));
            } catch (IllegalArgumentException notAnId) {
                return Optional.empty();
            }
            items.add(new Item(bindingId, pluginId, version, digest,
                    itemNode.path("state").asText(""), itemNode.path("revision").asInt(0)));
        }
        return Optional.of(new PluginRunSnapshot(document.path(KEY_CATALOG_VERSION).asInt(0),
                List.copyOf(items)));
    }
    public record Item(UUID bindingId, String pluginId, String version, String digest,
            String state, int revision) {
    }
    public record PluginRunSnapshot(int catalogVersion, List<Item> items) {
        public boolean contains(String pluginId, String version, String digest) {
            for (Item item : items) {
                if (item.pluginId().equals(pluginId) && item.version().equals(version)
                        && item.digest().equals(digest)) {
                    return true;
                }
            }
            return false;
        }
    }
}
