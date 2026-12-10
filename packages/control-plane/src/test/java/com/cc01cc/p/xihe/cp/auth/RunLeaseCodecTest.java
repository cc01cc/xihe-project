package com.cc01cc.p.xihe.cp.auth;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RunLeaseCodecTest {

    private static final String KEY = "test-runtime-inbound-token";
    private static final Instant NOW = Instant.parse("2026-12-11T07:00:00Z");
    private static final String FIXTURE =
            "xhlease.v1.eyJ2IjoxLCJqdGkiOiIxMTExMTExMS0xMTExLTQxMTEtODExMS0xMTExMTExMTExMTEiLCJydW5JZCI6IjIyMjIyMjIyLTIyMjI"
            + "tNDIyMi04MjIyLTIyMjIyMjIyMjIyMiIsInNlc3Npb25JZCI6IjMzMzMzMzMzLTMzMzMtNDMzMy04MzMzLTMzMzMzMzMzMzMzMyIsIndvcmtzc"
            + "GFjZUlkIjoiNDQ0NDQ0NDQtNDQ0NC00NDQ0LTg0NDQtNDQ0NDQ0NDQ0NDQ0IiwiYXVkIjoieGloZS1ydW4tYm91bmQiLCJvcHMiOjIwNDcsIml"
            + "hdCI6IjIwMjUtMDEtMDFUMDA6MDA6MDBaIiwiZXhwIjoiMjAzMC0xMi0xMVQwMDowMDowMFoifQ.F3wpoBO7WylNWODMvSFrbr7AMTaPl9eeft"
            + "yxLiwDvFw";

    private final RunLeaseCodec codec = new RunLeaseCodec(KEY, new ObjectMapper());

    @Test
    void verifiesTheCrossLanguageFixture() throws Exception {
        RunLeaseCodec.Claims claims = codec.verify(FIXTURE, NOW);

        assertEquals(UUID.fromString("11111111-1111-4111-8111-111111111111"), claims.jti());
        assertEquals(UUID.fromString("22222222-2222-4222-8222-222222222222"), claims.runId());
        assertEquals(RunLeaseCodec.AUDIENCE, claims.audience());
        assertEquals(RunLeaseOperations.ALL_RUN, claims.operations());
    }

    @Test
    void roundTripsTheCanonicalClaims() throws Exception {
        RunLeaseCodec.Claims claims = new RunLeaseCodec.Claims(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                RunLeaseCodec.AUDIENCE, RunLeaseOperations.MCP | RunLeaseOperations.CONTEXT,
                NOW.minusSeconds(5), NOW.plusSeconds(600));

        assertEquals(claims, codec.verify(codec.mint(claims), NOW));
    }

    @Test
    void rejectsTamperingWrongAudienceAndExpiry() {
        RunLeaseCodec.Claims claims = new RunLeaseCodec.Claims(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), null,
                RunLeaseCodec.AUDIENCE, RunLeaseOperations.MCP,
                NOW.minusSeconds(5), NOW.plusSeconds(600));
        String token = codec.mint(claims);
        String tampered = token.substring(0, token.length() - 2) + "AA";

        assertEquals(RunLeaseCodec.Reason.BAD_SIGNATURE,
                assertThrows(RunLeaseCodec.LeaseRejectedException.class,
                        () -> codec.verify(tampered, NOW)).reason());

        RunLeaseCodec.Claims wrongAudience = new RunLeaseCodec.Claims(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), null,
                "some-other-audience", RunLeaseOperations.MCP,
                NOW.minusSeconds(5), NOW.plusSeconds(600));
        assertEquals(RunLeaseCodec.Reason.AUDIENCE_MISMATCH,
                assertThrows(RunLeaseCodec.LeaseRejectedException.class,
                        () -> codec.verify(codec.mint(wrongAudience), NOW)).reason());

        RunLeaseCodec.Claims expired = new RunLeaseCodec.Claims(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), null,
                RunLeaseCodec.AUDIENCE, RunLeaseOperations.MCP,
                NOW.minusSeconds(600), NOW.minusSeconds(1));
        assertEquals(RunLeaseCodec.Reason.EXPIRED,
                assertThrows(RunLeaseCodec.LeaseRejectedException.class,
                        () -> codec.verify(codec.mint(expired), NOW)).reason());
    }

    @Test
    void refusesToStartWithoutASigningKey() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> new RunLeaseCodec("  ", new ObjectMapper()));
        assertTrue(error.getMessage().contains("signing key"));
    }
}
