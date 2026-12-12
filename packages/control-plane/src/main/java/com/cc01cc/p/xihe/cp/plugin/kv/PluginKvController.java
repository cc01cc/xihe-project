package com.cc01cc.p.xihe.cp.plugin.kv;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import java.util.UUID;

@RestController
@RequestMapping("/internal/v1/plugin-bindings/{bindingId}/kv")
@ConditionalOnProperty(name = "cp.plugin.enabled", havingValue = "true")
public class PluginKvController {
    private static final String CLAIMS = PluginKvTokenFilter.CLAIMS_ATTRIBUTE;
    private static final String IF_MATCH = "If-Match";
    private static final String FORCE = "*";
    private final PluginKvService service;
    public PluginKvController(PluginKvService service) {
        this.service = service;
    }
    @GetMapping("/{namespace}/{key}")
    public PluginKvService.Item read(
            @RequestAttribute(name = CLAIMS, required = false) PluginKvClaims claims,
            @PathVariable UUID bindingId,
            @PathVariable String namespace,
            @PathVariable String key) {
        return service.read(claims, bindingId, namespace, key);
    }
    @PutMapping("/{namespace}/{key}")
    public PluginKvService.Item write(
            @RequestAttribute(name = CLAIMS, required = false) PluginKvClaims claims,
            @PathVariable UUID bindingId,
            @PathVariable String namespace,
            @PathVariable String key,
            @RequestHeader(name = IF_MATCH, required = false) String ifMatchHeader,
            @RequestBody PluginKvPutRequest body) {
        Long headerVersion = null;
        boolean force = false;
        if (ifMatchHeader != null && !ifMatchHeader.isBlank()) {
            String trimmed = ifMatchHeader.trim();
            if (FORCE.equals(trimmed)) {
                force = true;
            } else {
                headerVersion = parseVersion(trimmed, IF_MATCH);
            }
        }
        Long bodyVersion = body.ifMatch();
        if (force && bodyVersion != null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, PluginKvService.CODE_INVALID_REQUEST,
                    "If-Match: * forces an overwrite and cannot be combined with ifMatch in the body");
        }
        if (headerVersion != null && bodyVersion != null && !headerVersion.equals(bodyVersion)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, PluginKvService.CODE_INVALID_REQUEST,
                    "If-Match header and body ifMatch disagree");
        }
        Long expectedVersion = headerVersion != null ? headerVersion : bodyVersion;
        return service.write(claims, bindingId, namespace, key, body.value(), body.ttlSeconds(),
                expectedVersion, force);
    }
    @DeleteMapping("/{namespace}/{key}")
    public ResponseEntity<Void> delete(
            @RequestAttribute(name = CLAIMS, required = false) PluginKvClaims claims,
            @PathVariable UUID bindingId,
            @PathVariable String namespace,
            @PathVariable String key,
            @RequestHeader(name = IF_MATCH, required = false) String ifMatchHeader) {
        Long expectedVersion = null;
        if (ifMatchHeader != null && !ifMatchHeader.isBlank()) {
            expectedVersion = parseVersion(ifMatchHeader.trim(), IF_MATCH);
        }
        service.delete(claims, bindingId, namespace, key, expectedVersion);
        return ResponseEntity.noContent().build();
    }
    @GetMapping("/{namespace}")
    public PluginKvService.Page list(
            @RequestAttribute(name = CLAIMS, required = false) PluginKvClaims claims,
            @PathVariable UUID bindingId,
            @PathVariable String namespace,
            @RequestParam(required = false) String prefix,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        return service.list(claims, bindingId, namespace, prefix, cursor, limit);
    }
    private static long parseVersion(String raw, String headerName) {
        String candidate = raw;
        if (candidate.length() >= 2 && candidate.startsWith("\"") && candidate.endsWith("\"")) {
            candidate = candidate.substring(1, candidate.length() - 1);
        }
        try {
            long version = Long.parseLong(candidate);
            if (version < 1) {
                throw new NumberFormatException("version must be positive");
            }
            return version;
        } catch (NumberFormatException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, PluginKvService.CODE_INVALID_REQUEST,
                    headerName + " must be a version number or * (API-9)");
        }
    }
}
