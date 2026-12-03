package com.cc01cc.p.xihe.cp.files;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Deployment wiring for the local blob backend. */
@Configuration(proxyBeanMethods = false)
public class FileStorageConfiguration {

    /** One LocalBlobStore belongs to one XH instance; this quota never spans instances. */
    private static final long DEFAULT_INSTANCE_QUOTA_BYTES = 50L * 1024 * 1024 * 1024;
    private static final String DEFAULT_BASE_PATH = "/data/xihe/blobs";
    private static final Set<String> ROOT_FIELDS = Set.of(
            "rootId", "kind", "path", "quotaBytes", "priority", "enabled");

    @Bean
    @Lazy
    public BlobStoreRegistry blobStoreRegistry(
            @Value("${XIHE_FILES_BASE_PATH:/data/xihe/blobs}") String basePath,
            @Value("${XIHE_BLOB_STORAGE_ROOTS:}") String rootsJson,
            ObjectMapper objectMapper) {
        String configured = basePath == null || basePath.isBlank()
                ? DEFAULT_BASE_PATH : basePath;
        return new BlobStoreRegistry(parseRoots(configured, rootsJson, objectMapper));
    }

    @Bean
    @Lazy
    public FileStorageRouter fileStorageRouter(BlobStoreRegistry registry) {
        return new FileStorageRouter(registry);
    }

    private static List<BlobStorageRoot> parseRoots(
            String basePath, String rootsJson, ObjectMapper objectMapper) {
        if (rootsJson == null || rootsJson.isBlank()) {
            return List.of(BlobStorageRoot.defaultRoot(
                    absolute(basePath), DEFAULT_INSTANCE_QUOTA_BYTES));
        }
        try {
            JsonNode configured = objectMapper.readTree(rootsJson);
            if (configured == null || !configured.isArray()) {
                throw invalid("Blob storage roots must be a JSON array");
            }
            List<BlobStorageRoot> roots = new ArrayList<>();
            boolean hasDefault = false;
            for (JsonNode node : configured) {
                BlobStorageRoot root = parseRoot(node);
                hasDefault |= BlobStorageRoot.DEFAULT_ROOT_ID.equals(root.rootId());
                roots.add(root);
            }
            if (!hasDefault) {
                roots.add(0, BlobStorageRoot.defaultRoot(
                        absolute(basePath), DEFAULT_INSTANCE_QUOTA_BYTES));
            }
            return roots;
        } catch (IOException e) {
            throw new IllegalStateException("Blob storage roots JSON is invalid", e);
        }
    }

    private static BlobStorageRoot parseRoot(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw invalid("Each blob storage root must be an object");
        }
        Set<String> unknown = new LinkedHashSet<>();
        Iterator<String> fields = node.fieldNames();
        while (fields.hasNext()) {
            String field = fields.next();
            if (!ROOT_FIELDS.contains(field)) {
                unknown.add(field);
            }
        }
        if (!unknown.isEmpty()) {
            throw invalid("Blob storage root contains an unknown field");
        }
        String rootId = requiredText(node, "rootId");
        String kind = optionalText(node, "kind", "local");
        String path = requiredText(node, "path");
        long quota = optionalLong(node, "quotaBytes", DEFAULT_INSTANCE_QUOTA_BYTES);
        int priority = optionalInt(node, "priority", 0);
        boolean enabled = optionalBoolean(node, "enabled", true);
        return new BlobStorageRoot(rootId, kind, Path.of(path), quota, priority, enabled);
    }

    private static Path absolute(String value) {
        return Path.of(value).toAbsolutePath().normalize();
    }

    private static String requiredText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw invalid("Blob storage root field is required: " + field);
        }
        return value.asText();
    }

    private static String optionalText(JsonNode node, String field, String fallback) {
        JsonNode value = node.get(field);
        if (value == null) {
            return fallback;
        }
        if (!value.isTextual() || value.asText().isBlank()) {
            throw invalid("Blob storage root field is invalid: " + field);
        }
        return value.asText();
    }

    private static long optionalLong(JsonNode node, String field, long fallback) {
        JsonNode value = node.get(field);
        if (value == null) {
            return fallback;
        }
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.asLong() <= 0) {
            throw invalid("Blob storage root field is invalid: " + field);
        }
        return value.asLong();
    }

    private static int optionalInt(JsonNode node, String field, int fallback) {
        JsonNode value = node.get(field);
        if (value == null) {
            return fallback;
        }
        if (!value.isIntegralNumber() || !value.canConvertToInt()) {
            throw invalid("Blob storage root field is invalid: " + field);
        }
        return value.asInt();
    }

    private static boolean optionalBoolean(JsonNode node, String field, boolean fallback) {
        JsonNode value = node.get(field);
        if (value == null) {
            return fallback;
        }
        if (!value.isBoolean()) {
            throw invalid("Blob storage root field is invalid: " + field);
        }
        return value.asBoolean();
    }

    private static IllegalStateException invalid(String message) {
        return new IllegalStateException(message);
    }
}
