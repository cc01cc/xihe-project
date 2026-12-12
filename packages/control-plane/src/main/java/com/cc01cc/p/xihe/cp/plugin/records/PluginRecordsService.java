package com.cc01cc.p.xihe.cp.plugin.records;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.plugin.Plugin;
import com.cc01cc.p.xihe.cp.plugin.PluginBinding;
import com.cc01cc.p.xihe.cp.plugin.PluginBindingRepository;
import com.cc01cc.p.xihe.cp.plugin.PluginBindingState;
import com.cc01cc.p.xihe.cp.plugin.PluginRepository;
import com.cc01cc.p.xihe.cp.plugin.kv.PluginKvClaims;
import com.cc01cc.p.xihe.cp.plugin.kv.PluginKvRateLimiter;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
public class PluginRecordsService {
    public static final String CODE_NOT_FOUND = "PLUGIN_NOT_FOUND";
    public static final String CODE_GRANT_DENIED = "PLUGIN_GRANT_DENIED";
    public static final String CODE_BINDING_INACTIVE = "PLUGIN_BINDING_INACTIVE";
    public static final String CODE_VALUE_TOO_LARGE = "PLUGIN_VALUE_TOO_LARGE";
    public static final String CODE_RECORDS_QUOTA_EXCEEDED = "PLUGIN_RECORDS_QUOTA_EXCEEDED";
    public static final String CODE_RECORD_CONFLICT = "PLUGIN_RECORD_CONFLICT";
    public static final String CODE_INVALID_REQUEST = "INVALID_REQUEST";
    public static final String CODE_RATE_LIMITED = "PLUGIN_RATE_LIMITED";
    public static final String ACTION_READ = "plugin.data.read";
    public static final String ACTION_WRITE = "plugin.data.write";
    public static final String ACTION_DELETE = "plugin.data.delete";
    private static final String RESOURCE_TYPE = "plugin_record";
    static final Pattern NORMALIZED_UTC_INSTANT = Pattern.compile(
            "^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$");
    private static final String DATE_TYPE = "date";
    private final PluginRecordsRepository repository;
    private final PluginRecordsLimits limits;
    private final PluginRecordsCursorCodec cursorCodec;
    private final PluginBindingRepository bindingRepository;
    private final PluginRepository pluginRepository;
    private final PluginKvRateLimiter rateLimiter;
    private final AuditLogger auditLogger;
    private final ObjectMapper objectMapper;
    public PluginRecordsService(PluginRecordsRepository repository, PluginRecordsLimits limits,
            PluginRecordsCursorCodec cursorCodec, PluginBindingRepository bindingRepository,
            PluginRepository pluginRepository, PluginKvRateLimiter rateLimiter,
            AuditLogger auditLogger, ObjectMapper objectMapper) {
        this.repository = repository;
        this.limits = limits;
        this.cursorCodec = cursorCodec;
        this.bindingRepository = bindingRepository;
        this.pluginRepository = pluginRepository;
        this.rateLimiter = rateLimiter;
        this.auditLogger = auditLogger;
        this.objectMapper = objectMapper;
    }
    public record Item(String id, JsonNode doc, long version, Instant updatedAt) {
    }
    public record Page(List<Item> items, String nextCursor) {
    }
    public Item read(PluginKvClaims claims, UUID bindingId, String collection, String id) {
        Audit trail = new Audit(ACTION_READ, bindingId, collection, id);
        try {
            Authorized authorized = authorize(claims, bindingId, trail);
            try (PluginKvRateLimiter.Permit permit = rateLimiter.acquire(bindingId)) {
                requireDeclared(authorized, collection);
                return repository.find(bindingId, collection, id)
                        .map(row -> toItem(row, trail))
                        .orElseThrow(() -> notFound(collection, id));
            }
        } catch (CpApiException e) {
            throw trail.rejected(e);
        } finally {
            trail.flush();
        }
    }
    public Page list(PluginKvClaims claims, UUID bindingId, String collection, String filter,
            String sort, Integer limit, String cursor) {
        Audit trail = new Audit(ACTION_READ, bindingId, collection, null);
        try {
            Authorized authorized = authorize(claims, bindingId, trail);
            try (PluginKvRateLimiter.Permit permit = rateLimiter.acquire(bindingId)) {
                PluginRecordSchema.Collection declared = requireDeclared(authorized, collection);
                PluginQueryCompiler.Sort requestedSort =
                        PluginQueryCompiler.parseSort(declared, sort);
                PluginQueryCompiler.Anchor anchor = anchor(bindingId, collection, requestedSort,
                        cursor);
                PluginQueryCompiler.Plan plan =
                        PluginQueryCompiler.compile(declared, filter, sort, limit, anchor);
                List<PluginRecordsRepository.Row> rows = guardTimeout(
                        () -> repository.page(bindingId, collection, plan, plan.limit() + 1));
                boolean hasMore = rows.size() > plan.limit();
                List<PluginRecordsRepository.Row> pageRows =
                        hasMore ? rows.subList(0, plan.limit()) : rows;
                List<Item> items = new ArrayList<>(pageRows.size());
                for (PluginRecordsRepository.Row row : pageRows) {
                    items.add(toItem(row, trail));
                }
                String next = hasMore
                        ? nextPosition(bindingId, collection, plan, pageRows.getLast())
                        : null;
                return new Page(List.copyOf(items), next);
            }
        } catch (CpApiException e) {
            throw trail.rejected(e);
        } finally {
            trail.flush();
        }
    }
    public Item write(PluginKvClaims claims, UUID bindingId, String collection, String id,
            JsonNode doc) {
        Audit trail = new Audit(ACTION_WRITE, bindingId, collection, id);
        try {
            Authorized authorized = authorize(claims, bindingId, trail);
            try (PluginKvRateLimiter.Permit permit = rateLimiter.acquire(bindingId)) {
                PluginRecordSchema.Collection declared = requireDeclared(authorized, collection);
                if (doc == null || !doc.isObject()) {
                    throw invalidRequest("a record document must be a JSON object");
                }
                String docJson = serialise(doc);
                requireWithinDocBytes(declared, docJson);
                requireNormalizedDates(declared, doc);
                String targetId = id == null ? mintId() : id;
                trail.documentId(targetId);
                if (id == null) {
                    long stored = guardTimeout(
                            () -> repository.count(bindingId, collection));
                    if (stored >= limits.maxDocs()) {
                        throw recordsQuota();
                    }
                }
                PluginRecordsRepository.Row row = guardTimeout(() -> id == null
                        ? repository.insert(bindingId, collection, targetId, docJson)
                        : repository.upsert(bindingId, collection, targetId, docJson));
                return toItem(row, trail);
            }
        } catch (CpApiException e) {
            throw trail.rejected(e);
        } finally {
            trail.flush();
        }
    }
    public void delete(PluginKvClaims claims, UUID bindingId, String collection, String id) {
        Audit trail = new Audit(ACTION_DELETE, bindingId, collection, id);
        try {
            Authorized authorized = authorize(claims, bindingId, trail);
            try (PluginKvRateLimiter.Permit permit = rateLimiter.acquire(bindingId)) {
                requireDeclared(authorized, collection);
                boolean removed = guardTimeout(() -> repository.delete(bindingId, collection, id));
                if (!removed) {
                    throw notFound(collection, id);
                }
                trail.succeeded();
            }
        } catch (CpApiException e) {
            throw trail.rejected(e);
        } finally {
            trail.flush();
        }
    }
    private Authorized authorize(PluginKvClaims claims, UUID bindingId, Audit trail) {
        if (claims == null) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "a binding-scoped token is required on the plugin records data plane (SEC-1)");
        }
        if (!bindingId.equals(claims.bindingId())) {
            throw new CpApiException(HttpStatus.FORBIDDEN, CODE_GRANT_DENIED,
                    "token is not scoped to this binding (SEC-2)");
        }
        trail.matchedSource("binding-token");
        PluginBinding binding = bindingRepository.findById(bindingId)
                .orElseThrow(() -> new CpApiException(HttpStatus.FORBIDDEN, CODE_BINDING_INACTIVE,
                        "plugin binding is not enabled (SEC-2)"));
        trail.workspaceId(binding.getWorkspaceId() == null ? null
                : binding.getWorkspaceId().toString());
        if (binding.state() != PluginBindingState.ENABLED) {
            throw new CpApiException(HttpStatus.FORBIDDEN, CODE_BINDING_INACTIVE,
                    "plugin binding is not enabled (SEC-2)");
        }
        if (!binding.getPluginId().equals(claims.pluginId())
                || !binding.getDigest().equals(claims.digest())) {
            throw new CpApiException(HttpStatus.FORBIDDEN, CODE_GRANT_DENIED,
                    "token was issued for a different plugin version (SEC-2)");
        }
        Plugin plugin = pluginRepository.findVersion(binding.getPluginId(), binding.getDigest())
                .orElseThrow(() -> new CpApiException(HttpStatus.FORBIDDEN, CODE_BINDING_INACTIVE,
                        "plugin version is no longer installed (SEC-2)"));
        return new Authorized(binding, plugin, PluginRecordSchema.from(plugin.getManifest()));
    }
    private PluginRecordSchema.Collection requireDeclared(Authorized authorized, String collection) {
        return authorized.schema().find(collection).orElseThrow(() -> new CpApiException(
                HttpStatus.NOT_FOUND, CODE_NOT_FOUND,
                "collection '" + collection + "' is not declared by the manifest (API-12)"));
    }
    private PluginQueryCompiler.Anchor anchor(UUID bindingId, String collection,
            PluginQueryCompiler.Sort sort, String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return null;
        }
        PluginRecordsCursorCodec.Cursor decoded = cursorCodec.decode(cursor);
        if (!bindingId.equals(decoded.bindingId())) {
            throw new CpApiException(HttpStatus.FORBIDDEN, CODE_GRANT_DENIED,
                    "cursor was issued for another binding (SEC-2)");
        }
        if (decoded.version() != PluginRecordsCursorCodec.VERSION) {
            throw invalidFilter("cursor version " + decoded.version() + " is not supported");
        }
        if (!collection.equals(decoded.collection())) {
            throw invalidFilter("cursor was issued for another collection");
        }
        if (!sort.wire().equals(decoded.sort())) {
            throw invalidFilter("cursor was issued for sort '" + decoded.sort()
                    + "' but this request sorts by '" + sort.wire() + "'");
        }
        return new PluginQueryCompiler.Anchor(decoded.lastKey(), decoded.lastId());
    }
    private String nextPosition(UUID bindingId, String collection, PluginQueryCompiler.Plan plan,
            PluginRecordsRepository.Row last) {
        String key = "id".equals(plan.sort().field()) ? null : last.sortKey();
        return cursorCodec.encode(new PluginRecordsCursorCodec.Cursor(
                PluginRecordsCursorCodec.VERSION, collection, bindingId, plan.sort().wire(), key,
                last.id()));
    }
    private Item toItem(PluginRecordsRepository.Row row, Audit trail) {
        JsonNode doc;
        try {
            doc = objectMapper.readTree(row.docJson());
        } catch (JacksonException e) {
            throw new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR",
                    "stored record is not valid JSON", e);
        }
        trail.succeeded();
        return new Item(row.id(), doc, row.version(), row.updatedAt());
    }
    private String serialise(JsonNode doc) {
        try {
            return objectMapper.writeValueAsString(doc);
        } catch (JacksonException e) {
            throw invalidRequest("record document could not be serialised");
        }
    }
    private void requireWithinDocBytes(PluginRecordSchema.Collection declared, String docJson) {
        int ceiling = declared.docBytesMax() == null ? limits.docBytesMax()
                : Math.min(limits.docBytesMax(), declared.docBytesMax());
        int bytes = docJson.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > ceiling) {
            throw new CpApiException(HttpStatus.CONTENT_TOO_LARGE, CODE_VALUE_TOO_LARGE,
                    "document is " + bytes + " bytes; collection '" + declared.name()
                            + "' allows " + ceiling + " (QUOTA-7)");
        }
    }
    private void requireNormalizedDates(PluginRecordSchema.Collection declared, JsonNode doc) {
        for (String field : declared.fields()) {
            if (!DATE_TYPE.equals(declared.typeOf(field))) {
                continue;
            }
            JsonNode value = doc.path(field);
            if (value.isMissingNode() || value.isNull()) {
                continue;
            }
            if (value.isTextual() && NORMALIZED_UTC_INSTANT.matcher(value.asText()).matches()) {
                continue;
            }
            throw invalidRequest("declared date field '" + field + "' must be a normalized UTC"
                    + " instant 2026-11-08T13:40:00Z (20 characters, no offset, no fraction,"
                    + " trailing Z); got " + (value.isTextual()
                            ? "a string of " + value.asText().length() + " characters"
                            : "a JSON " + value.getNodeType()));
        }
    }
    private <T> T guardTimeout(java.util.function.Supplier<T> body) {
        try {
            return body.get();
        } catch (QueryTimeoutException e) {
            throw new CpApiException(HttpStatus.TOO_MANY_REQUESTS, CODE_RATE_LIMITED,
                    "the statement exceeded the plugin statement timeout (QUOTA-13)", e);
        } catch (DuplicateKeyException e) {
            throw new CpApiException(HttpStatus.CONFLICT, CODE_RECORD_CONFLICT,
                    "the document collides with a declared unique index (API-5)", e);
        }
    }
    private String mintId() {
        return UUID.randomUUID().toString();
    }
    private static CpApiException notFound(String collection, String id) {
        return new CpApiException(HttpStatus.NOT_FOUND, CODE_NOT_FOUND,
                "record '" + id + "' does not exist in collection '" + collection + "' (API-7)");
    }
    private static CpApiException invalidRequest(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, CODE_INVALID_REQUEST, detail);
    }
    private static CpApiException invalidFilter(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, PluginQueryCompiler.CODE_INVALID_FILTER,
                detail);
    }
    private CpApiException recordsQuota() {
        return new CpApiException(HttpStatus.TOO_MANY_REQUESTS, CODE_RECORDS_QUOTA_EXCEEDED,
                "binding already holds " + limits.maxDocs() + " records (QUOTA-6)");
    }
    private record Authorized(PluginBinding binding, Plugin plugin, PluginRecordSchema schema) {
    }
    private final class Audit {
        private final String action;
        private final UUID bindingId;
        private final String collection;
        private String documentId;
        private String matchedSource = "none";
        private String result = "ok";
        private String workspaceId;
        Audit(String action, UUID bindingId, String collection, String documentId) {
            this.action = action;
            this.bindingId = bindingId;
            this.collection = collection;
            this.documentId = documentId;
        }
        void matchedSource(String source) {
            this.matchedSource = source;
        }
        void workspaceId(String id) {
            this.workspaceId = id;
        }
        void documentId(String id) {
            this.documentId = id;
        }
        void succeeded() {
            this.result = "ok";
        }
        CpApiException rejected(CpApiException e) {
            this.result = "denied:" + e.getCode();
            return e;
        }
        void flush() {
            auditLogger.recordDurableChange(null, workspaceId, action, RESOURCE_TYPE,
                    bindingId.toString(), detail());
        }
        private String detail() {
            return "op=" + action + "; result=" + result + "; matchedSource=" + matchedSource
                    + "; collection=" + collection
                    + "; id=" + (documentId == null ? "-" : documentId);
        }
    }
}
