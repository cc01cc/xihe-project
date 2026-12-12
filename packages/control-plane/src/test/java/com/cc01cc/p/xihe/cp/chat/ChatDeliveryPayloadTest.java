package com.cc01cc.p.xihe.cp.chat;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.UUID;
import static org.assertj.core.api.Assertions.assertThat;

class ChatDeliveryPayloadTest {
    private final ObjectMapper objectMapper = new ObjectMapper();
    private static final UUID ALPHA = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID BETA = UUID.fromString("22222222-2222-4222-8222-222222222222");
    @Test
    void nothingToPersist_isNull() {
        assertThat(ChatDeliveryPayload.toJson(objectMapper, List.of(), null)).isNull();
        assertThat(ChatDeliveryPayload.toJson(objectMapper, null, List.of())).isNull();
    }
    @Test
    void toSetIsPersistedOnce() {
        String json = ChatDeliveryPayload.toJson(objectMapper, List.of(ALPHA, BETA), null);
        assertThat(json).isNotNull();
        assertThat(json).contains("11111111-1111-4111-8111-111111111111")
                .contains("22222222-2222-4222-8222-222222222222");
        assertThat(json.indexOf(ALPHA.toString())).isEqualTo(json.lastIndexOf(ALPHA.toString()));
    }
    @Test
    void ccIsPersistedEvenWithoutAnyTo() {
        String json = ChatDeliveryPayload.toJson(objectMapper, null, List.of(BETA));
        assertThat(json).isEqualTo("{\"to\":[],\"cc\":[\"" + BETA + "\"]}");
    }
    @Test
    void orderingIsPreserved_forBothLists() {
        String json = ChatDeliveryPayload.toJson(objectMapper, List.of(BETA, ALPHA), List.of(ALPHA, BETA));
        assertThat(json).isEqualTo("{\"to\":[\"" + BETA + "\",\"" + ALPHA + "\"],\"cc\":[\""
                + ALPHA + "\",\"" + BETA + "\"]}");
    }
}
