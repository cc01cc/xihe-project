package com.cc01cc.p.xihe.cp.plugin.records;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PluginQueryCompilerCursorTest {
    private static final String SECRET = "unit-test-jwt-secret";
    private static final UUID BINDING = UUID.fromString("11111111-2222-3333-4444-555555555555");
    private static final String COLLECTION = "notes";
    private final ObjectMapper mapper = new ObjectMapper();
    private final PluginRecordsCursorCodec codec = new PluginRecordsCursorCodec(SECRET, mapper);
    @Test
    void cursorRoundTrips() {
        PluginRecordsCursorCodec.Cursor cursor = new PluginRecordsCursorCodec.Cursor(
                PluginRecordsCursorCodec.VERSION, COLLECTION, BINDING, "name:desc", "m", "id-7");
        PluginRecordsCursorCodec.Cursor decoded = codec.decode(codec.encode(cursor));
        assertEquals(cursor, decoded);
        assertEquals(PluginRecordsCursorCodec.VERSION, decoded.version());
        assertEquals("name:desc", decoded.sort());
        assertEquals("m", decoded.lastKey());
        assertEquals("id-7", decoded.lastId());
    }
    @Test
    void cursorIsUrlSafe() {
        String encoded = codec.encode(new PluginRecordsCursorCodec.Cursor(
                PluginRecordsCursorCodec.VERSION, COLLECTION, BINDING, "id:asc", null, "id-1"));
        assertTrue(encoded.matches("[A-Za-z0-9_\\-.]+"), encoded);
        assertTrue(encoded.contains("."), "payload and tag are dot-separated");
    }
    @Test
    void tamperedPayloadIsRefused() {
        String encoded = codec.encode(new PluginRecordsCursorCodec.Cursor(
                PluginRecordsCursorCodec.VERSION, COLLECTION, BINDING, "id:asc", null, "id-1"));
        int dot = encoded.lastIndexOf('.');
        byte[] payload = Base64.getUrlDecoder().decode(encoded.substring(0, dot));
        String json = new String(payload, StandardCharsets.UTF_8);
        String forged = json.replace("id-1", "id-9");
        assertNotEquals(json, forged);
        String rebuilt = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(forged.getBytes(StandardCharsets.UTF_8)) + encoded.substring(dot);
        assertInvalidCursor(rebuilt);
    }
    @Test
    void tamperedTagIsRefused() {
        String encoded = codec.encode(new PluginRecordsCursorCodec.Cursor(
                PluginRecordsCursorCodec.VERSION, COLLECTION, BINDING, "id:asc", null, "id-1"));
        char last = encoded.charAt(encoded.length() - 1);
        String forged = encoded.substring(0, encoded.length() - 1) + (last == 'a' ? 'b' : 'a');
        assertInvalidCursor(forged);
    }
    @Test
    void cursorFromAnotherDeploymentIsRefused() {
        PluginRecordsCursorCodec other = new PluginRecordsCursorCodec("another-secret", mapper);
        String foreign = other.encode(new PluginRecordsCursorCodec.Cursor(
                PluginRecordsCursorCodec.VERSION, COLLECTION, BINDING, "id:asc", null, "id-1"));
        assertInvalidCursor(foreign);
    }
    @Test
    void malformedCursorsAreRefused() {
        assertInvalidCursor("");
        assertInvalidCursor("   ");
        assertInvalidCursor("not-a-cursor");
        assertInvalidCursor("abc.def");
        assertInvalidCursor("e30.");            // empty JSON object, empty tag
        assertInvalidCursor(".abcdef0123456789");
        assertInvalidCursor(signed("[]"));
        assertInvalidCursor(signed("{\"v\":1}"));
        assertInvalidCursor(signed("{\"v\":1,\"c\":\"notes\",\"b\":\"not-a-uuid\",\"s\":\"id:asc\",\"l\":\"id-1\"}"));
        assertInvalidCursor(signed("{\"v\":\"1\",\"c\":\"notes\",\"b\":\"" + BINDING
                + "\",\"s\":\"id:asc\",\"l\":\"id-1\"}"));
    }
    @Test
    void unknownVersionIsSurfacedToTheCaller() {
        String future = codec.encode(new PluginRecordsCursorCodec.Cursor(
                PluginRecordsCursorCodec.VERSION + 1, COLLECTION, BINDING, "id:asc", null, "id-1"));
        assertEquals(PluginRecordsCursorCodec.VERSION + 1, codec.decode(future).version());
    }
    @Test
    void payloadCarriesNoOffset() throws Exception {
        String encoded = codec.encode(new PluginRecordsCursorCodec.Cursor(
                PluginRecordsCursorCodec.VERSION, COLLECTION, BINDING, "name:asc", "m", "id-3"));
        int dot = encoded.lastIndexOf('.');
        String json = new String(Base64.getUrlDecoder().decode(encoded.substring(0, dot)),
                StandardCharsets.UTF_8);
        java.util.Set<String> keys = mapper.readTree(json).propertyNames().stream()
                .map(name -> name).collect(java.util.stream.Collectors.toSet());
        assertEquals(java.util.Set.of("v", "c", "b", "s", "k", "l"), keys);
    }
    private String signed(String json) {
        String payload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(json.getBytes(StandardCharsets.UTF_8));
        return payload + "." + tag(payload);
    }
    private String tag(String payload) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(
                    (SECRET + "-plugin-records-cursor").getBytes(StandardCharsets.UTF_8),
                    "HmacSHA256"));
            byte[] full = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                hex.append(String.format("%02x", full[i]));
            }
            return hex.toString();
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
    private void assertInvalidCursor(String cursor) {
        CpApiException e = assertThrows(CpApiException.class, () -> codec.decode(cursor));
        assertEquals(HttpStatus.BAD_REQUEST, e.getStatus());
        assertEquals(PluginQueryCompiler.CODE_INVALID_FILTER, e.getCode());
    }
}
