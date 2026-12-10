package com.cc01cc.p.xihe.cp.runtime;

import org.springframework.http.HttpHeaders;

import java.net.http.HttpRequest;

/** CP -> Runtime inbound credential header. */
public final class RuntimeInboundAuth {

    public static final String HEADER = "X-Runtime-Inbound-Token";

    private RuntimeInboundAuth() {}

    public static void apply(HttpHeaders headers, String token) {
        headers.set(HEADER, token);
    }

    public static void apply(HttpRequest.Builder builder, String token) {
        builder.header(HEADER, token);
    }
}
