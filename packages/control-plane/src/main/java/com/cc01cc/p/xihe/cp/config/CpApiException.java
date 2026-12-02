package com.cc01cc.p.xihe.cp.config;

import org.springframework.http.HttpStatus;

import java.util.Map;

/** A domain failure with a stable HTTP problem code. */
public class CpApiException extends com.cc01cc.p.xihe.cp.error.ProblemException {

    public CpApiException(HttpStatus status, String code, String detail) {
        super(status, code, detail);
    }

    public CpApiException(HttpStatus status, String code, String detail, Throwable cause) {
        super(status, code, detail, cause);
    }

    public CpApiException(HttpStatus status, String code, String detail, String requestId) {
        super(status, code, detail, requestId);
    }

    @Override
    public CpApiException withExtra(Map<String, Object> extra) {
        super.withExtra(extra);
        return this;
    }

    public static CpApiException workspaceContextRequired() {
        return new CpApiException(HttpStatus.CONFLICT,
                "WORKSPACE_CONTEXT_REQUIRED", "Workspace context is required");
    }

}
