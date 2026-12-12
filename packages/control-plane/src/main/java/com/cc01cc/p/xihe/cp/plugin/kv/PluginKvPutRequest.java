package com.cc01cc.p.xihe.cp.plugin.kv;

import tools.jackson.databind.JsonNode;

public record PluginKvPutRequest(JsonNode value, Long ttlSeconds, Long ifMatch) {
}
