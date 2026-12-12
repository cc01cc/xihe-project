package com.cc01cc.p.xihe.cp.plugin.kv;

import java.time.Instant;
import java.util.UUID;

public record PluginKvClaims(UUID bindingId, String pluginId, String digest, String scope,
        Instant expiresAt) {
}
