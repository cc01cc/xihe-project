package com.cc01cc.p.xihe.cp.plugin.kv;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.plugin.PluginBinding;
import com.cc01cc.p.xihe.cp.plugin.PluginBindingRepository;
import com.cc01cc.p.xihe.cp.plugin.PluginBindingState;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class PluginKvService {
    public static final String CODE_NOT_FOUND = "PLUGIN_NOT_FOUND";
    public static final String CODE_VALUE_TOO_LARGE = "PLUGIN_VALUE_TOO_LARGE";
    public static final String CODE_QUOTA_EXCEEDED = "PLUGIN_KV_QUOTA_EXCEEDED";
    public static final String CODE_PRECONDITION_REQUIRED = "PLUGIN_PRECONDITION_REQUIRED";
    public static final String CODE_PRECONDITION_FAILED = "PLUGIN_PRECONDITION_FAILED";
    public static final String CODE_GRANT_DENIED = "PLUGIN_GRANT_DENIED";
    public static final String CODE_BINDING_INACTIVE = "PLUGIN_BINDING_INACTIVE";
    public static final String CODE_INVALID_REQUEST = "INVALID_REQUEST";
    public static final String CODE_CONCURRENT_MODIFICATION = "CONCURRENT_MODIFICATION";
    static final int MAX_NAMESPACE_LENGTH = 64;
    static final int MAX_KEY_LENGTH = 256;
    static final int MAX_LIST_LIMIT = 200;
    static final int DEFAULT_LIST_LIMIT = MAX_LIST_LIMIT;
    private final PluginKvRepository repository;
    private final PluginBindingRepository bindingRepository;
    private final PluginKvLimits limits;
    private final PluginKvRateLimiter rateLimiter;
    private final ObjectMapper objectMapper;
    public PluginKvService(PluginKvRepository repository, PluginBindingRepository bindingRepository,
                           PluginKvLimits limits, PluginKvRateLimiter rateLimiter,
                           ObjectMapper objectMapper) {
        this.repository = repository;
        this.bindingRepository = bindingRepository;
        this.limits = limits;
        this.rateLimiter = rateLimiter;
        this.objectMapper = objectMapper;
    }
    public Item read(PluginKvClaims claims, UUID bindingId, String namespace, String key) {
        authorize(claims, bindingId);
        requireName(namespace, MAX_NAMESPACE_LENGTH, "namespace");
        requireName(key, MAX_KEY_LENGTH, "key");
        try (PluginKvRateLimiter.Permit ignored = rateLimiter.acquire(bindingId)) {
            return repository.find(bindingId, namespace, key)
                    .map(this::toItem)
                    .orElseThrow(() -> notFound(namespace, key));
        }
    }
    public Item write(PluginKvClaims claims, UUID bindingId, String namespace, String key,
                      JsonNode value, Long ttlSeconds, Long ifMatchVersion, boolean force) {
        authorize(claims, bindingId);
        requireName(namespace, MAX_NAMESPACE_LENGTH, "namespace");
        requireName(key, MAX_KEY_LENGTH, "key");
        try (PluginKvRateLimiter.Permit ignored = rateLimiter.acquire(bindingId)) {
            String valueJson = requireValueJson(value);
            Instant expiresAt = resolveExpiresAt(ttlSeconds);
            Optional<PluginKvRow> current = repository.find(bindingId, namespace, key);
            if (force) {
                if (repository.updateAnyVersion(bindingId, namespace, key, valueJson, expiresAt) == 0) {
                    requireKeyBudget(bindingId);
                    if (!repository.insert(bindingId, namespace, key, valueJson, expiresAt)
                            && repository.updateAnyVersion(bindingId, namespace, key, valueJson, expiresAt) == 0) {
                        throw concurrentModification(key);
                    }
                }
            } else if (current.isPresent()) {
                long storedVersion = current.get().version();
                if (ifMatchVersion == null) {
                    throw preconditionRequired(namespace, key, storedVersion);
                }
                if (ifMatchVersion != storedVersion) {
                    throw preconditionFailed(key, ifMatchVersion, storedVersion);
                }
                if (repository.updateWithVersion(bindingId, namespace, key, ifMatchVersion, valueJson,
                        expiresAt) == 0) {
                    throw preconditionFailed(key, ifMatchVersion, null);
                }
            } else {
                requireKeyBudget(bindingId);
                if (!repository.insert(bindingId, namespace, key, valueJson, expiresAt)) {
                    if (ifMatchVersion == null) {
                        throw preconditionRequired(namespace, key, null);
                    }
                    if (repository.updateWithVersion(bindingId, namespace, key, ifMatchVersion, valueJson,
                            expiresAt) == 0) {
                        throw preconditionFailed(key, ifMatchVersion, null);
                    }
                }
            }
            return repository.find(bindingId, namespace, key)
                    .map(this::toItem)
                    .orElseThrow(() -> new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                            "INTERNAL_ERROR", "plugin kv row vanished after write"));
        }
    }
    public void delete(PluginKvClaims claims, UUID bindingId, String namespace, String key,
                       Long ifMatchVersion) {
        authorize(claims, bindingId);
        requireName(namespace, MAX_NAMESPACE_LENGTH, "namespace");
        requireName(key, MAX_KEY_LENGTH, "key");
        try (PluginKvRateLimiter.Permit ignored = rateLimiter.acquire(bindingId)) {
            PluginKvRow current = repository.find(bindingId, namespace, key)
                    .orElseThrow(() -> notFound(namespace, key));
            if (ifMatchVersion != null && ifMatchVersion != current.version()) {
                throw preconditionFailed(key, ifMatchVersion, current.version());
            }
            int deleted = ifMatchVersion == null
                    ? repository.delete(bindingId, namespace, key)
                    : repository.deleteWithVersion(bindingId, namespace, key, ifMatchVersion);
            if (deleted == 0) {
                throw preconditionFailed(key, ifMatchVersion, null);
            }
        }
    }
    public Page list(PluginKvClaims claims, UUID bindingId, String namespace, String prefix,
                     String cursor, Integer limit) {
        authorize(claims, bindingId);
        requireName(namespace, MAX_NAMESPACE_LENGTH, "namespace");
        int effectiveLimit = limit == null ? DEFAULT_LIST_LIMIT : limit;
        if (effectiveLimit < 1 || effectiveLimit > MAX_LIST_LIMIT) {
            throw invalidRequest("limit must be between 1 and " + MAX_LIST_LIMIT + " (API-4)");
        }
        String likePattern = prefix == null || prefix.isEmpty() ? null : escapeLike(prefix) + "%";
        String afterKey = decodeCursor(cursor);
        try (PluginKvRateLimiter.Permit ignored = rateLimiter.acquire(bindingId)) {
            List<PluginKvRow> rows = repository.list(bindingId, namespace, likePattern, afterKey,
                    effectiveLimit + 1);
            boolean hasMore = rows.size() > effectiveLimit;
            List<PluginKvRow> pageRows = hasMore ? rows.subList(0, effectiveLimit) : rows;
            List<Item> items = new ArrayList<>(pageRows.size());
            for (PluginKvRow row : pageRows) {
                items.add(toItem(row));
            }
            String nextCursor = hasMore ? encodeCursor(pageRows.get(pageRows.size() - 1).key()) : null;
            return new Page(List.copyOf(items), nextCursor);
        }
    }
    private void authorize(PluginKvClaims claims, UUID bindingId) {
        if (claims == null) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "a binding-scoped token is required on the plugin KV data plane (SEC-1)");
        }
        if (!bindingId.equals(claims.bindingId())) {
            throw new CpApiException(HttpStatus.FORBIDDEN, CODE_GRANT_DENIED,
                    "token is not scoped to this binding (SEC-2)");
        }
        PluginBinding binding = bindingRepository.findById(bindingId)
                .orElseThrow(() -> new CpApiException(HttpStatus.FORBIDDEN, CODE_BINDING_INACTIVE,
                        "plugin binding is not enabled (SEC-2)"));
        if (binding.state() != PluginBindingState.ENABLED) {
            throw new CpApiException(HttpStatus.FORBIDDEN, CODE_BINDING_INACTIVE,
                    "plugin binding state is " + binding.state().wire() + " (SEC-2)");
        }
        if (!binding.getPluginId().equals(claims.pluginId()) || !binding.getDigest().equals(claims.digest())) {
            throw new CpApiException(HttpStatus.FORBIDDEN, CODE_GRANT_DENIED,
                    "token does not match the binding's plugin/digest (SEC-2)");
        }
    }
    private String requireValueJson(JsonNode value) {
        if (value == null || value.isNull()) {
            throw invalidRequest("value is required (API-2)");
        }
        String valueJson;
        try {
            valueJson = objectMapper.writeValueAsString(value);
        } catch (JacksonException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, CODE_INVALID_REQUEST,
                    "value is not serialisable JSON", e);
        }
        int bytes = valueJson.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > limits.maxValueBytes()) {
            throw new CpApiException(HttpStatus.CONTENT_TOO_LARGE, CODE_VALUE_TOO_LARGE,
                    "value is " + bytes + " bytes, kv.maxValueBytes is " + limits.maxValueBytes()
                            + " (QUOTA-2)");
        }
        return valueJson;
    }
    private Instant resolveExpiresAt(Long ttlSeconds) {
        if (ttlSeconds == null) {
            return null;
        }
        if (ttlSeconds < 1) {
            throw invalidRequest("ttlSeconds must be a positive integer");
        }
        if (ttlSeconds > limits.ttlSecondsMax()) {
            throw new CpApiException(HttpStatus.TOO_MANY_REQUESTS, CODE_QUOTA_EXCEEDED,
                    "ttlSeconds " + ttlSeconds + " exceeds kv.ttlSecondsMax " + limits.ttlSecondsMax()
                            + " (QUOTA-3)");
        }
        return Instant.now().plusSeconds(ttlSeconds);
    }
    private void requireKeyBudget(UUID bindingId) {
        long live = repository.countLiveKeys(bindingId);
        if (live >= limits.maxKeys()) {
            throw new CpApiException(HttpStatus.TOO_MANY_REQUESTS, CODE_QUOTA_EXCEEDED,
                    "binding already holds " + live + " keys, kv.maxKeys is " + limits.maxKeys()
                            + " (QUOTA-1)");
        }
    }
    private Item toItem(PluginKvRow row) {
        return new Item(row.key(), readTree(row.valueJson()), row.version(), row.expiresAt());
    }
    private JsonNode readTree(String valueJson) {
        try {
            return objectMapper.readTree(valueJson);
        } catch (JacksonException e) {
            throw new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR",
                    "stored plugin kv value is not valid JSON", e);
        }
    }
    private static void requireName(String value, int maxLength, String what) {
        if (value == null || value.isBlank()) {
            throw invalidRequest(what + " is required");
        }
        if (value.length() > maxLength) {
            throw invalidRequest(what + " must be at most " + maxLength + " characters");
        }
    }
    private static CpApiException notFound(String namespace, String key) {
        return new CpApiException(HttpStatus.NOT_FOUND, CODE_NOT_FOUND,
                "no live value for " + namespace + "/" + key);
    }
    private static CpApiException invalidRequest(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, CODE_INVALID_REQUEST, detail);
    }
    private static CpApiException preconditionRequired(String namespace, String key, Long storedVersion) {
        return new CpApiException(HttpStatus.PRECONDITION_FAILED, CODE_PRECONDITION_REQUIRED,
                "key " + namespace + "/" + key + " already exists (version "
                        + (storedVersion == null ? "unknown" : storedVersion)
                        + "); send If-Match with the current version or If-Match: * to force (API-9)");
    }
    private static CpApiException preconditionFailed(String key, Long expected, Long stored) {
        return new CpApiException(HttpStatus.PRECONDITION_FAILED, CODE_PRECONDITION_FAILED,
                "version mismatch for key " + key + ": expected " + expected + ", stored "
                        + (stored == null ? "changed concurrently" : stored) + " (API-9)");
    }
    private static CpApiException concurrentModification(String key) {
        return new CpApiException(HttpStatus.CONFLICT, CODE_CONCURRENT_MODIFICATION,
                "key " + key + " changed concurrently; retry the request");
    }
    private static String encodeCursor(String key) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(key.getBytes(StandardCharsets.UTF_8));
    }
    private static String decodeCursor(String cursor) {
        if (cursor == null || cursor.isEmpty()) {
            return null;
        }
        try {
            return new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw invalidRequest("cursor is not a valid listing cursor");
        }
    }
    private static String escapeLike(String raw) {
        StringBuilder escaped = new StringBuilder(raw.length() + 8);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\\' || c == '%' || c == '_') {
                escaped.append('\\');
            }
            escaped.append(c);
        }
        return escaped.toString();
    }
    public record Item(String key, JsonNode value, long version, Instant expiresAt) {
    }
    public record Page(List<Item> items, String nextCursor) {
    }
}
