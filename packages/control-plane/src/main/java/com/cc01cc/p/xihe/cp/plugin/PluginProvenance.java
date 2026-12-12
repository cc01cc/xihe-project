package com.cc01cc.p.xihe.cp.plugin;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

public record PluginProvenance(
        String pluginId,
        String version,
        String digest,
        String bindingId,
        String actor,
        String requestId) {
    public static final int DIGEST_SHORT_CHARS = 12;
    public PluginProvenance {
        pluginId = requireText(pluginId, "pluginId");
        version = requireText(version, "version");
        digest = requireText(digest, "digest");
        bindingId = requireText(bindingId, "bindingId");
        actor = actor == null ? "" : actor;
        requestId = requestId == null ? "" : requestId;
    }
    public static PluginProvenance of(Plugin plugin, String bindingId, String actor, String requestId) {
        Objects.requireNonNull(plugin, "plugin");
        return new PluginProvenance(plugin.getId(), plugin.getVersion(), plugin.getDigest(),
                bindingId, actor, requestId);
    }
    public Map<String, Object> wireFields() {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("pluginId", pluginId);
        fields.put("version", version);
        fields.put("digest", digest);
        return fields;
    }
    public Map<String, Object> auditFields() {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("pluginId", pluginId);
        fields.put("pluginVersion", version);
        fields.put("pluginDigest", digest);
        fields.put("bindingId", bindingId);
        if (!actor.isEmpty()) {
            fields.put("actor", actor);
        }
        return fields;
    }
    public String digestShort() {
        return digest.length() <= DIGEST_SHORT_CHARS ? digest : digest.substring(0, DIGEST_SHORT_CHARS);
    }
    public Denial deny(DenialCode code, String detail) {
        Objects.requireNonNull(code, "code");
        Map<String, Object> extra = auditFields();
        if (!requestId.isEmpty()) {
            extra.put("requestId", requestId);
        }
        return new Denial(code.status(), code.name(), detail, extra);
    }
    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value;
    }
    public record Denial(HttpStatus httpStatus, String code, String detail,
                         Map<String, Object> extra) {
        public Denial {
            Objects.requireNonNull(httpStatus, "httpStatus");
            code = requireText(code, "code");
            detail = detail == null || detail.isBlank() ? code : detail;
            extra = extra == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(extra));
        }
        public int status() {
            return httpStatus.value();
        }
        public CpApiException toException() {
            CpApiException error = new CpApiException(httpStatus, code, detail);
            return error.withExtra(extra);
        }
    }
    public enum DenialCode {
        PLUGIN_NOT_FOUND(404),
        PLUGIN_BINDING_INACTIVE(403),
        PLUGIN_GRANT_DENIED(403),
        PLUGIN_MANIFEST_INVALID(422),
        PLUGIN_PRECONDITION_REQUIRED(412),
        PLUGIN_PRECONDITION_FAILED(412);
        private final int status;
        DenialCode(int status) {
            this.status = status;
        }
        public HttpStatus status() {
            return HttpStatus.valueOf(status);
        }
        public int statusCode() {
            return status;
        }
    }
}
