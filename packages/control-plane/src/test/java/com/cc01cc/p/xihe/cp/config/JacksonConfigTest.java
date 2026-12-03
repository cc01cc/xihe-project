package com.cc01cc.p.xihe.cp.config;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

class JacksonConfigTest {

    @Test
    void datesRemainIsoStringsOnTheJsonMapper() {
        JsonMapper.Builder builder = JsonMapper.builder();
        new JacksonConfig().jacksonDateDefaults().customize(builder);
        ObjectMapper mapper = builder.build();

        assertEquals(
                "\"2026-12-04T00:00:00Z\"",
                mapper.writeValueAsString(Instant.parse("2026-12-04T00:00:00Z")));
    }
}
