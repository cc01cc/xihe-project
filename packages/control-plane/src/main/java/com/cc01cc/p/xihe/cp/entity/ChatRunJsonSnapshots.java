package com.cc01cc.p.xihe.cp.entity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

/** Keeps the NOT NULL run-snapshot columns from being merged as null. */
final class ChatRunJsonSnapshots {

    private ChatRunJsonSnapshots() {
    }

    static JsonNode orEmptyObject(JsonNode snapshot) {
        return snapshot == null ? JsonNodeFactory.instance.objectNode() : snapshot;
    }
}
