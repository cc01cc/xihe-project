package com.cc01cc.p.xihe.cp.config;

/**
 * Published after a successful {@code logging} instance-layer write, so the runtime can re-apply log
 * levels dynamically.
 */
public record LoggingConfigChangedEvent(String source) {}
