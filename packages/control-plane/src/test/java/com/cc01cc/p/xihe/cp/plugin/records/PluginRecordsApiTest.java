package com.cc01cc.p.xihe.cp.plugin.records;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PluginRecordsApiTest extends AbstractPluginRecordsIntegrationTest {
    @Test
    void postCreatesDocumentWithGeneratedId() {
        SeededBinding binding = seedEnabledBinding();
        ResponseEntity<String> created = post(recordsPath(binding, "notes"), token(binding),
                body("{\"status\":\"live\",\"n\":\"1\"}"));
        assertEquals(HttpStatus.CREATED, created.getStatusCode());
        JsonNode item = json(created);
        String id = item.get("id").asText();
        assertFalse(id.isBlank(), "the CP must mint a non-empty id (API-10)");
        assertEquals(1, item.get("version").asInt());
        assertEquals("live", item.get("doc").get("status").asText());
        ResponseEntity<String> read = get(recordsPath(binding, "notes/" + id), token(binding));
        assertEquals(HttpStatus.OK, read.getStatusCode());
        assertEquals("live", json(read).get("doc").get("status").asText());
        assertEquals(1, storedRows(binding, "notes"));
    }
    @Test
    void putIsAnIdempotentUpsertThatIncrementsVersion() {
        SeededBinding binding = seedEnabledBinding();
        ResponseEntity<String> first = put(recordsPath(binding, "notes/doc-1"), token(binding),
                body("{\"status\":\"draft\"}"));
        ResponseEntity<String> second = put(recordsPath(binding, "notes/doc-1"), token(binding),
                body("{\"status\":\"live\"}"));
        assertEquals(HttpStatus.OK, first.getStatusCode());
        assertEquals(HttpStatus.OK, second.getStatusCode());
        assertEquals(1, json(first).get("version").asInt());
        assertEquals(2, json(second).get("version").asInt());
        assertEquals(1, storedRows(binding, "notes"));
        assertEquals("live",
                json(get(recordsPath(binding, "notes/doc-1"), token(binding))).get("doc")
                        .get("status").asText());
    }
    @Test
    void missingDocumentIsNotFoundAndDeleteRemovesIt() {
        SeededBinding binding = seedEnabledBinding();
        String path = recordsPath(binding, "notes/doc-1");
        ResponseEntity<String> missingRead = get(path, token(binding));
        assertEquals(HttpStatus.NOT_FOUND, missingRead.getStatusCode());
        assertEquals("PLUGIN_NOT_FOUND", code(missingRead));
        ResponseEntity<String> missingDelete = delete(path, token(binding));
        assertEquals(HttpStatus.NOT_FOUND, missingDelete.getStatusCode());
        assertEquals("PLUGIN_NOT_FOUND", code(missingDelete));
        put(path, token(binding), body("{\"status\":\"live\"}"));
        assertEquals(HttpStatus.NO_CONTENT, delete(path, token(binding)).getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, get(path, token(binding)).getStatusCode());
        assertEquals(0, storedRows(binding, "notes"));
    }
    @Test
    void listFiltersSortsAndLimitsWithinOneCollection() {
        SeededBinding binding = seedEnabledBinding();
        String token = token(binding);
        put(recordsPath(binding, "notes/a"), token, body("{\"status\":\"live\",\"name\":\"a\"}"));
        put(recordsPath(binding, "notes/b"), token, body("{\"status\":\"draft\",\"name\":\"b\"}"));
        put(recordsPath(binding, "notes/c"), token, body("{\"status\":\"live\",\"name\":\"c\"}"));
        put(recordsPath(binding, "tags/t1"), token, body("{\"label\":\"other\"}"));
        JsonNode live = items(get(recordsPath(binding, "notes?filter=eq(status,\"live\")"), token));
        assertEquals(2, live.size());
        for (JsonNode item : live) {
            assertEquals("live", item.get("doc").get("status").asText());
        }
        JsonNode sorted = items(get(recordsPath(binding, "notes?sort=name:desc&limit=2"), token));
        assertEquals(2, sorted.size());
        assertEquals("c", sorted.get(0).get("doc").get("name").asText());
        assertEquals("b", sorted.get(1).get("doc").get("name").asText());
        JsonNode tags = items(get(recordsPath(binding, "tags"), token));
        assertEquals(1, tags.size());
        assertEquals("other", tags.get(0).get("doc").get("label").asText());
    }
    @Test
    void cursorPagesThroughEveryDocumentExactlyOnce() {
        SeededBinding binding = seedEnabledBinding();
        String token = token(binding);
        for (int i = 1; i <= 5; i++) {
            put(recordsPath(binding, "notes/id-" + i), token,
                    body("{\"status\":\"live\",\"name\":\"" + i + "\"}"));
        }
        Set<String> seen = new LinkedHashSet<>();
        String cursor = null;
        int pages = 0;
        do {
            String query = "notes?sort=name:asc&limit=2" + (cursor == null ? ""
                    : "&cursor=" + cursor);
            JsonNode page = json(get(recordsPath(binding, query), token));
            pages++;
            for (JsonNode item : itemsOf(page, query)) {
                assertTrue(seen.add(item.get("id").asText()),
                        "page " + pages + " repeated " + item.get("id").asText());
            }
            cursor = page.get("nextCursor") == null || page.get("nextCursor").isNull() ? null
                    : page.get("nextCursor").asText();
        } while (cursor != null);
        assertEquals(5, seen.size());
        assertEquals(3, pages);
    }
    @Test
    void rangeComparisonIsLexicographicNotNumeric() {
        SeededBinding binding = seedEnabledBinding();
        String token = token(binding);
        put(recordsPath(binding, "notes/nine"), token, body("{\"n\":\"9\"}"));
        put(recordsPath(binding, "notes/ten"), token, body("{\"n\":\"10\"}"));
        put(recordsPath(binding, "notes/ninety-nine"), token, body("{\"n\":\"99\"}"));
        JsonNode greater = json(get(recordsPath(binding, "notes?filter=gt(n,\"9\")"), token));
        List<String> values = new ArrayList<>();
        for (JsonNode item : greater.get("items")) {
            values.add(item.get("doc").get("n").asText());
        }
        assertEquals(List.of("99"), values, "text order: \"10\" < \"9\" < \"99\"");
        JsonNode less = json(get(recordsPath(binding, "notes?filter=lt(n,\"9\")"), token));
        assertEquals(1, less.get("items").size());
        assertEquals("10", less.get("items").get(0).get("doc").get("n").asText());
    }
    @Test
    void queryGrammarViolationsAreInvalidFilter() {
        SeededBinding binding = seedEnabledBinding();
        String token = token(binding);
        for (String query : List.of(
                "notes?filter=eq(secret,\"x\")",
                "notes?filter=eq(status,\"live\")%20OR%20eq(n,\"1\")",
                "notes?filter=eq(owner.name,\"x\")",
                "notes?sort=secret",
                "notes?sort=secret:desc",
                "notes?sort=name:sideways",
                "notes?sort=name,status",
                "notes?limit=201",
                "notes?limit=0",
                "notes?cursor=not-a-cursor")) {
            ResponseEntity<String> response = get(recordsPath(binding, query), token);
            assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode(), query);
            assertEquals("INVALID_FILTER", code(response), query);
        }
        assertEquals(HttpStatus.OK,
                get(recordsPath(binding, "notes?filter=prefix(status,\"li\")"), token).getStatusCode());
    }
    @Test
    void authorizationSplitMatchesSec2() {
        SeededBinding binding = seedEnabledBinding();
        String path = recordsPath(binding, "notes/doc-1");
        ResponseEntity<String> anonymous = get(path, null);
        assertEquals(HttpStatus.UNAUTHORIZED, anonymous.getStatusCode());
        assertEquals("AUTHORIZATION_REQUIRED", code(anonymous));
        ResponseEntity<String> serviceToken = get(path, internalServiceToken);
        assertEquals(HttpStatus.FORBIDDEN, serviceToken.getStatusCode());
        SeededBinding other = seedEnabledBinding();
        ResponseEntity<String> foreign = get(path, token(other));
        assertEquals(HttpStatus.FORBIDDEN, foreign.getStatusCode());
        assertEquals("PLUGIN_GRANT_DENIED", code(foreign));
        ResponseEntity<String> staleDigest = get(path, token(binding, binding.pluginId(),
                "sha256:deadbeef"));
        assertEquals(HttpStatus.FORBIDDEN, staleDigest.getStatusCode());
        SeededBinding suspended = seedBinding("suspended");
        ResponseEntity<String> suspendedResponse = get(recordsPath(suspended, "notes/doc-1"),
                token(suspended));
        assertEquals(HttpStatus.FORBIDDEN, suspendedResponse.getStatusCode());
        assertEquals("PLUGIN_BINDING_INACTIVE", code(suspendedResponse));
        assertEquals(HttpStatus.UNAUTHORIZED, get(path, token(binding) + "tampered").getStatusCode());
    }
    @Test
    void documentOverCollectionCeilingIsTooLarge() {
        SeededBinding binding = seedEnabledBinding();
        String big = "{\"pad\":\"" + "x".repeat(4200) + "\"}";
        ResponseEntity<String> response = put(recordsPath(binding, "notes/big"), token(binding),
                body(big));
        assertEquals(HttpStatus.CONTENT_TOO_LARGE, response.getStatusCode());
        assertEquals("PLUGIN_VALUE_TOO_LARGE", code(response));
        assertEquals(0, storedRows(binding, "notes"), "a refused write must not become a row");
        assertEquals(HttpStatus.OK, put(recordsPath(binding, "tags/big"), token(binding), body(big))
                .getStatusCode());
    }
    @Test
    void nonObjectDocumentIsInvalidRequest() {
        SeededBinding binding = seedEnabledBinding();
        ResponseEntity<String> response = put(recordsPath(binding, "notes/arr"), token(binding),
                body("[1,2,3]"));
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("INVALID_REQUEST", code(response));
        assertEquals(0, storedRows(binding, "notes"));
    }
    @Test
    void dateValueIsAcceptedOnlyAsTheCanonicalFixedWidthUtcInstant() {
        SeededBinding binding = seedEnabledBinding();
        String token = token(binding);
        ResponseEntity<String> accepted = put(recordsPath(binding, "notes/when-ok"), token,
                body("{\"when\":\"2026-11-08T13:40:00Z\"}"));
        assertEquals(HttpStatus.OK, accepted.getStatusCode(), accepted.getBody());
        assertEquals("2026-11-08T13:40:00Z",
                json(get(recordsPath(binding, "notes/when-ok"), token)).get("doc").get("when").asText(),
                "the canonical value must be stored exactly as sent, not rewritten");
        for (String value : List.of(
                "2026-11-08T13:40:00+08:00",
                "2026-11-08T13:40:00+0800",
                "2026-11-08T13:40:00.123Z",
                "2026-11-08T13:40:00.123456Z",
                "2026-11-08 13:40:00Z",
                "2026-11-08",
                "2026-11-08T13:40:00z",
                "2026-11-08T13:40:00")) {
            ResponseEntity<String> refused = put(recordsPath(binding, "notes/when-bad"), token,
                    body("{\"when\":\"" + value + "\"}"));
            assertEquals(HttpStatus.BAD_REQUEST, refused.getStatusCode(), value);
            assertEquals("INVALID_REQUEST", code(refused), value);
            assertTrue(json(refused).get("detail").asText().contains("when"), value);
        }
        assertEquals(1, storedRows(binding, "notes"),
                "only the accepted document may exist: a refused write is not a row");
    }
    @Test
    void recordsNeverAnswerPreconditionStatuses() {
        SeededBinding binding = seedEnabledBinding();
        String token = token(binding);
        String path = recordsPath(binding, "notes/doc-1");
        ResponseEntity<String> putWithPrecondition =
                send(org.springframework.http.HttpMethod.PUT, path, token, body("{\"status\":\"a\"}"),
                        "999");
        assertEquals(HttpStatus.OK, putWithPrecondition.getStatusCode());
        assertNotEquals(HttpStatus.PRECONDITION_FAILED, putWithPrecondition.getStatusCode());
        ResponseEntity<String> again =
                send(org.springframework.http.HttpMethod.PUT, path, token, body("{\"status\":\"b\"}"),
                        "\"1\"");
        assertEquals(2, json(again).get("version").asInt());
        ResponseEntity<String> deleted =
                send(org.springframework.http.HttpMethod.DELETE, path, token, null, "999");
        assertEquals(HttpStatus.NO_CONTENT, deleted.getStatusCode());
        ResponseEntity<String> posted = send(org.springframework.http.HttpMethod.POST,
                recordsPath(binding, "notes"), token, body("{\"status\":\"c\"}"), "999");
        assertEquals(HttpStatus.CREATED, posted.getStatusCode());
    }
    @Test
    void everyRequestIsAuditedIncludingRefusals() {
        SeededBinding binding = seedEnabledBinding();
        String token = token(binding);
        put(recordsPath(binding, "notes/doc-1"), token, body("{\"status\":\"live\"}"));
        get(recordsPath(binding, "notes/doc-1"), token);
        assertEquals(HttpStatus.NOT_FOUND, delete(recordsPath(binding, "notes/absent"), token)
                .getStatusCode());
        List<String> actions = jdbcTemplate.queryForList(
                "SELECT action FROM audit_logs WHERE resource_id = ? AND resource_type = ?",
                String.class, binding.bindingId().toString(), "plugin_record");
        assertEquals(3, actions.size(), actions.toString());
        assertTrue(actions.contains("plugin.data.write"), actions.toString());
        assertTrue(actions.contains("plugin.data.read"), actions.toString());
        assertTrue(actions.contains("plugin.data.delete"), actions.toString());
        List<String> details = jdbcTemplate.queryForList(
                "SELECT details FROM audit_logs WHERE resource_id = ? AND action = ?",
                String.class, binding.bindingId().toString(), "plugin.data.delete");
        assertNotNull(details.getFirst());
        assertTrue(details.getFirst().contains("result=denied:PLUGIN_NOT_FOUND"),
                details.getFirst());
        assertTrue(details.getFirst().contains("matchedSource=binding-token"), details.getFirst());
        assertNull(jdbcTemplate.queryForObject(
                "SELECT user_id FROM audit_logs WHERE resource_id = ? AND action = ?", Object.class,
                binding.bindingId().toString(), "plugin.data.delete"),
                "a binding token is not a user; the audit actor stays null rather than invented");
    }
    private JsonNode items(ResponseEntity<String> response) {
        return itemsOf(json(response), response.getBody());
    }
    private JsonNode itemsOf(JsonNode page, String context) {
        JsonNode items = page.get("items");
        assertNotNull(items, "list response has no items: " + context);
        return items;
    }
}
