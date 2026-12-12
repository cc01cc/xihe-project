package com.cc01cc.p.xihe.cp.proxy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;

public final class ProxyProblem {
    public static final String PROXY_NOT_FOUND = "PROXY_NOT_FOUND";
    public static final String PROXY_KEY_CONFLICT = "PROXY_KEY_CONFLICT";
    public static final String PROXY_CREDENTIAL_NOT_FOUND = "PROXY_CREDENTIAL_NOT_FOUND";
    public static final String PROXY_CREDENTIAL_UNAVAILABLE = "PROXY_CREDENTIAL_UNAVAILABLE";
    public static final String PROXY_OUTSIDE_INSTANCE_BOUNDARY = "PROXY_OUTSIDE_INSTANCE_BOUNDARY";
    public static final String PROXY_WORKSPACE_WIDENS_BOUNDARY = "PROXY_WORKSPACE_WIDENS_BOUNDARY";
    public static final String PROXY_SESSION_OUTSIDE_BOUNDARY = "PROXY_SESSION_OUTSIDE_BOUNDARY";
    public static final String PROXY_SESSION_OVERRIDE_FORBIDDEN = "PROXY_SESSION_OVERRIDE_FORBIDDEN";
    public static final String PROXY_DIRECT_FORBIDDEN = "PROXY_DIRECT_FORBIDDEN";
    public static final String PROXY_DISABLED = "PROXY_DISABLED";
    public static final String PROXY_RUN_FREEZE_IMMUTABLE = "PROXY_RUN_FREEZE_IMMUTABLE";
    public static final String PROXY_RUN_FREEZE_MISSING = "PROXY_RUN_FREEZE_MISSING";
    public static final String PROXY_IN_USE = "PROXY_IN_USE";
    private ProxyProblem() {}
    public static CpApiException notFound(String proxyKey) {
        return new CpApiException(HttpStatus.NOT_FOUND, PROXY_NOT_FOUND,
                "No proxy registry entry with key " + proxyKey);
    }
    public static CpApiException keyConflict(String proxyKey) {
        return new CpApiException(HttpStatus.CONFLICT, PROXY_KEY_CONFLICT,
                "Proxy key already exists: " + proxyKey);
    }
    public static CpApiException credentialNotFound(String reference) {
        return new CpApiException(HttpStatus.NOT_FOUND, PROXY_CREDENTIAL_NOT_FOUND,
                "Unknown proxy credential reference: " + reference);
    }
    public static CpApiException credentialUnavailable(String reference) {
        return new CpApiException(HttpStatus.CONFLICT, PROXY_CREDENTIAL_UNAVAILABLE,
                "Proxy credential is disabled or deleted: " + reference);
    }
    public static CpApiException outsideInstanceBoundary(String detail) {
        return new CpApiException(HttpStatus.CONFLICT, PROXY_OUTSIDE_INSTANCE_BOUNDARY, detail);
    }
    public static CpApiException workspaceWidensBoundary(String detail) {
        return new CpApiException(HttpStatus.CONFLICT, PROXY_WORKSPACE_WIDENS_BOUNDARY, detail);
    }
    public static CpApiException sessionOutsideBoundary(String detail) {
        return new CpApiException(HttpStatus.CONFLICT, PROXY_SESSION_OUTSIDE_BOUNDARY, detail);
    }
    public static CpApiException sessionOverrideForbidden() {
        return new CpApiException(HttpStatus.CONFLICT, PROXY_SESSION_OVERRIDE_FORBIDDEN,
                "The instance hard boundary does not allow a session proxy override");
    }
    public static CpApiException directForbidden() {
        return new CpApiException(HttpStatus.CONFLICT, PROXY_DIRECT_FORBIDDEN,
                "direct is not approved for this exit kind");
    }
    public static CpApiException disabled(String proxyKey) {
        return new CpApiException(HttpStatus.CONFLICT, PROXY_DISABLED,
                "Proxy is disabled: " + proxyKey);
    }
    public static CpApiException runFreezeImmutable(String runId, String exitKind) {
        return new CpApiException(HttpStatus.CONFLICT, PROXY_RUN_FREEZE_IMMUTABLE,
                "Proxy selection is already frozen for run " + runId + " (" + exitKind + ")");
    }
    public static CpApiException runFreezeMissing(String runId, String exitKind) {
        return new CpApiException(HttpStatus.CONFLICT, PROXY_RUN_FREEZE_MISSING,
                "Proxy selection is not frozen for run " + runId + " (" + exitKind + ")");
    }
    public static CpApiException inUse(String proxyKey) {
        return new CpApiException(HttpStatus.CONFLICT, PROXY_IN_USE,
                "Proxy is referenced by an active policy or frozen run: " + proxyKey);
    }
    public static CpApiException invalid(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail);
    }
}
