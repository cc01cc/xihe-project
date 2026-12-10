package com.cc01cc.p.xihe.cp.context.service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;

final class ContextProjectionWindow {

    private ContextProjectionWindow() {
    }

    static ObjectNode applyWindow(ObjectNode context, ObjectMapper mapper,
                                         int maxMessages, long maxBytes) {
        JsonNode node = context.get("messages");
        if (!(node instanceof ArrayNode messages)) {
            return context;
        }
        int size = messages.size();
        JsonNode previousWindow = context.get("window");
        long previousDropped = previousWindow == null ? 0L : previousWindow.path("droppedMessages").asLong(0L);
        JsonNode previousRange = previousWindow == null ? null : previousWindow.get("droppedRange");
        Long previousFrom = sequenceOrNull(previousRange, "fromSequence");
        Long previousTo = sequenceOrNull(previousRange, "toSequence");

        long[] suffixBytes = new long[size + 1];
        for (int i = size - 1; i >= 0; i--) {
            suffixBytes[i] = utf8Length(messages.get(i).toString())
                    + (i + 1 < size ? 1L : 0L) + suffixBytes[i + 1];
        }
        java.util.List<Integer> boundaries = new java.util.ArrayList<>();
        boundaries.add(0);
        for (int i = 1; i < size; i++) {
            if ("human".equals(messages.get(i).path("role").asText(""))) {
                boundaries.add(i);
            }
        }
        // Largest suffix of whole turns within budget; the last turn is kept even when alone it
        // exceeds the budget (a turn / tool pair is never split).
        int start = boundaries.get(boundaries.size() - 1);
        for (int boundary : boundaries) {
            int kept = size - boundary;
            long bytes = 2L + suffixBytes[boundary];
            if (kept <= maxMessages && bytes <= maxBytes) {
                start = boundary;
                break;
            }
        }
        Long droppedFirst = start > 0 ? sequenceOf(messages.get(0)) : null;
        Long droppedLast = start > 0 ? sequenceOf(messages.get(start - 1)) : null;
        if (start > 0) {
            ArrayNode kept = mapper.createArrayNode();
            for (int i = start; i < size; i++) {
                kept.add(messages.get(i));
            }
            context.set("messages", kept);
        }
        ArrayNode keptMessages = (ArrayNode) context.get("messages");
        ObjectNode window = mapper.createObjectNode();
        window.put("version", ContextProjectionService.WINDOW_VERSION);
        window.put("keptMessages", keptMessages.size());
        window.put("keptBytes", utf8Length(keptMessages.toString()));
        window.put("droppedMessages", previousDropped + start);
        ObjectNode droppedRange = mapper.createObjectNode();
        Long rangeFrom = previousFrom != null ? previousFrom : droppedFirst;
        Long rangeTo = previousTo;
        if (droppedLast != null) {
            rangeTo = rangeTo == null ? droppedLast : Math.max(rangeTo, droppedLast);
        }
        if (rangeFrom != null) {
            droppedRange.put("fromSequence", rangeFrom);
        }
        if (rangeTo != null) {
            droppedRange.put("toSequence", rangeTo);
        }
        window.set("droppedRange", droppedRange);
        if (keptMessages.size() > 0) {
            Long firstKept = sequenceOf(keptMessages.get(0));
            if (firstKept != null) {
                window.put("firstKeptSequence", firstKept);
            }
        }
        window.put("windowHash", ContextProjectionPruneSupport.sha256Hex(keptMessages.toString()));
        context.set("window", window);
        return context;
    }

    static boolean hasCurrentWindow(ObjectNode context) {
        JsonNode window = context.get("window");
        return window != null && window.isObject() && window.path("version").asInt(-1) == ContextProjectionService.WINDOW_VERSION;
    }

    static Long sequenceOrNull(JsonNode node, String field) {
        if (node == null || !node.isObject()) {
            return null;
        }
        JsonNode value = node.get(field);
        return value != null && value.isNumber() ? value.asLong() : null;
    }

    static Long sequenceOf(JsonNode message) {
        if (message == null || !message.isObject()) {
            return null;
        }
        JsonNode sequence = message.get("sequence");
        return sequence != null && sequence.isNumber() ? sequence.asLong() : null;
    }

    static long utf8Length(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length;
    }

    static boolean containsNativeRecords(JsonNode messages) {
        for (JsonNode message : messages) {
            if (message.has("nativeRecords")) {
                return true;
            }
        }
        return false;
    }
}
