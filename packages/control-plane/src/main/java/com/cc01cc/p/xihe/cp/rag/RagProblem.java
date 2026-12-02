package com.cc01cc.p.xihe.cp.rag;

import org.springframework.http.HttpStatus;

import java.util.Map;

/** RAG-owned domain failure with a stable HTTP problem code. */
public class RagProblem extends com.cc01cc.p.xihe.cp.error.ProblemException {

    public RagProblem(HttpStatus status, String code, String detail) {
        super(status, code, detail);
    }

    public RagProblem(HttpStatus status, String code, String detail, Throwable cause) {
        super(status, code, detail, cause);
    }

    public RagProblem(HttpStatus status, String code, String detail, String requestId) {
        super(status, code, detail, requestId);
    }

    @Override
    public RagProblem withExtra(Map<String, Object> extra) {
        super.withExtra(extra);
        return this;
    }
}
