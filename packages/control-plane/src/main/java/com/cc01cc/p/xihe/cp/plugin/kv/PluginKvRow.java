package com.cc01cc.p.xihe.cp.plugin.kv;

import java.time.Instant;

record PluginKvRow(String key, String valueJson, long version, Instant expiresAt) {
}
