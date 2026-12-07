package com.cc01cc.p.xihe.cp.proxy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;

/**
 * D-2004 §2: every proxy rejection carries its own stable problem code, so a caller can tell
 * "workspace tried to widen the boundary" apart from "the proxy key does not exist" without
 * parsing a message. The codes are part of the foundation contract; renaming one is a breaking
 * change for the later Provider / MCP / Node slices that consume this package.
 */
public final class ProxyProblem {

    /** The registry has no enabled entry with this key (or it belongs to another exit kind). */
    public static final String PROXY_NOT_FOUND = "PROXY_NOT_FOUND";
    /** Two registry rows would share one key; uniqueness is enforced before the insert. */
    public static final String PROXY_KEY_CONFLICT = "PROXY_KEY_CONFLICT";
    /** The request names a credential that does not exist. */
    public static final String PROXY_CREDENTIAL_NOT_FOUND = "PROXY_CREDENTIAL_NOT_FOUND";
    /** The request names a credential that is disabled or already deleted. */
    public static final String PROXY_CREDENTIAL_UNAVAILABLE = "PROXY_CREDENTIAL_UNAVAILABLE";
    /** The instance policy does not approve the requested default, or approves an unknown key. */
    public static final String PROXY_OUTSIDE_INSTANCE_BOUNDARY = "PROXY_OUTSIDE_INSTANCE_BOUNDARY";
    /** A workspace row adds a proxy or turns `direct` on outside the instance boundary. */
    public static final String PROXY_WORKSPACE_WIDENS_BOUNDARY = "PROXY_WORKSPACE_WIDENS_BOUNDARY";
    /** A session row names a proxy outside the resolved boundary. */
    public static final String PROXY_SESSION_OUTSIDE_BOUNDARY = "PROXY_SESSION_OUTSIDE_BOUNDARY";
    /** The instance hard boundary forbids a session override at all. */
    public static final String PROXY_SESSION_OVERRIDE_FORBIDDEN = "PROXY_SESSION_OVERRIDE_FORBIDDEN";
    /** The instance boundary disallows `direct`; the request still asks for it. */
    public static final String PROXY_DIRECT_FORBIDDEN = "PROXY_DIRECT_FORBIDDEN";
    /** The registry row is disabled and therefore cannot be selected as a default. */
    public static final String PROXY_DISABLED = "PROXY_DISABLED";
    /** A frozen Run already exists for this (run, exit kind); freezing is write-once. */
    public static final String PROXY_RUN_FREEZE_IMMUTABLE = "PROXY_RUN_FREEZE_IMMUTABLE";
    /** A continuation child cannot inherit from a source Run that has no freeze row. */
    public static final String PROXY_RUN_FREEZE_MISSING = "PROXY_RUN_FREEZE_MISSING";
    /** A registry entry may only be deleted when no policy or freeze row references its key. */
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
