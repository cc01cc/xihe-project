package com.cc01cc.p.xihe.cp.chat;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class ChatDeliveryPayload {
    private ChatDeliveryPayload() {}
    static String toJson(ObjectMapper objectMapper, List<UUID> toTargets,
                         List<UUID> ccParticipantIds) {
        List<String> to = new ArrayList<>();
        if (toTargets != null && !toTargets.isEmpty()) {
            toTargets.forEach(id -> to.add(id.toString()));
        }
        List<String> cc = new ArrayList<>();
        if (ccParticipantIds != null) {
            ccParticipantIds.forEach(id -> cc.add(id.toString()));
        }
        if (to.isEmpty() && cc.isEmpty()) {
            return null;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("to", to);
        payload.put("cc", cc);
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Unable to serialize message delivery payload", e);
        }
    }
}
