package com.cc01cc.p.xihe.cp.error;

import org.springframework.http.HttpStatus;

import java.util.LinkedHashMap;
import java.util.Map;

/** Cross-slice domain failure rendered as an RFC 9457 problem response. */
public class ProblemException extends IllegalArgumentException {

    private final HttpStatus status;
    private final String code;
    private final String requestId;
    private Map<String, Object> extra = Map.of();

    public ProblemException(HttpStatus status, String code, String detail) {
        super(detail);
        this.status = status;
        this.code = code;
        this.requestId = null;
    }

    public ProblemException(HttpStatus status, String code, String detail, Throwable cause) {
        super(detail, cause);
        this.status = status;
        this.code = code;
        this.requestId = null;
    }

    public ProblemException(HttpStatus status, String code, String detail, String requestId) {
        super(detail);
        this.status = status;
        this.code = code;
        this.requestId = requestId;
    }

    public ProblemException withExtra(Map<String, Object> extra) {
        this.extra = extra == null ? Map.of() : new LinkedHashMap<>(extra);
        return this;
    }

    public Map<String, Object> getExtra() {
        return extra;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getCode() {
        return code;
    }

    public String getRequestId() {
        return requestId;
    }
}
