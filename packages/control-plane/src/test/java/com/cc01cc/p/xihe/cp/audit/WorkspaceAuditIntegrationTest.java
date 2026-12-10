package com.cc01cc.p.xihe.cp.audit;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-2275 / Wave 3 T3.3: the workspace governance log over real HTTP and PostgreSQL.
 *
 * <p>The fixture covers the boundaries the card names: member-only access, the persisted
 * workspace/unattributed scope split, stable pagination, inclusive/exclusive dates, action and
 * actor filters, cross-workspace isolation, and detail redaction. Rows are inserted directly so
 * the read projection can be measured without going through any write-path convenience.</p>
 */
class WorkspaceAuditIntegrationTest extends AbstractReusableIntegrationTest {

    private static final String SECRET_MARKER = "TASK2275_SHOULD_NOT_LEAK_987654321";
    private static final String TOKEN_MARKER = "xhcred_task2275_deadbeefdeadbeefdeadbeef";

    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper objectMapper;

    private final List<UUID> auditIds = new ArrayList<>();

    @AfterEach
    void cleanFixtures() {
        auditIds.forEach(id -> jdbc.update("DELETE FROM audit_logs WHERE id = ?", id));
        auditIds.clear();
    }

    @Test
    void memberReadsWorkspaceAndUnattributedRowsButNeverInstanceOrForeignWorkspaceRows() {
        Fixture fixture = fixture();
        String action = action("scope");
        UUID workspaceRow = seed(fixture.workspaceId(), fixture.ownerId(), action,
                Instant.now().minusSeconds(40), "workspace", "workspace row", null);
        UUID historicalRow = seed(fixture.workspaceId(), fixture.ownerId(), action,
                Instant.now().minusSeconds(30), "unattributed", "historical row", null);
        UUID instanceRow = seed(fixture.workspaceId(), fixture.ownerId(), action,
                Instant.now().minusSeconds(20), "instance", "instance must stay out", null);
        UUID foreignRow = seed(fixture.otherWorkspaceId(), fixture.ownerId(), action,
                Instant.now().minusSeconds(10), "workspace", "foreign workspace", null);
        UUID workspacelessRow = seed(null, fixture.ownerId(), action,
                Instant.now(), "workspace", "no workspace", null);

        JsonNode page = list(fixture.owner(), fixture.workspaceId(), "?action=" + action + "&size=10");

        assertEquals(2, entries(page).size(), page.toString());
        assertTrue(ids(page).contains(workspaceRow.toString()));
        assertTrue(ids(page).contains(historicalRow.toString()));
        assertFalse(ids(page).contains(instanceRow.toString()), "instance scope must stay out");
        assertFalse(ids(page).contains(foreignRow.toString()), "another workspace must stay out");
        assertFalse(ids(page).contains(workspacelessRow.toString()), "null workspace must stay out");
        assertTrue(entries(page).stream()
                .allMatch(row -> List.of("workspace", "unattributed")
                        .contains(row.path("auditScope").asText())));

        JsonNode otherPage = list(fixture.owner(), fixture.otherWorkspaceId(),
                "?action=" + action + "&size=10");
        assertEquals(List.of(foreignRow.toString()), ids(otherPage));
    }

    @Test
    void paginationIsStableAndEmptyResultsHaveZeroPages() {
        Fixture fixture = fixture();
        String action = action("paging");
        Instant sameInstant = Instant.parse("2026-12-10T10:00:00Z");
        for (int index = 1; index <= 5; index += 1) {
            seedWithId(UUID.fromString("00000000-0000-0000-0000-00000000000" + index),
                    fixture.workspaceId(), fixture.ownerId(), action, sameInstant,
                    "workspace", "row " + index, null);
        }

        JsonNode first = list(fixture.owner(), fixture.workspaceId(),
                "?action=" + action + "&page=0&size=2");
        assertEquals(5, first.path("totalElements").asLong());
        assertEquals(3, first.path("totalPages").asInt());
        assertEquals(List.of(
                        "00000000-0000-0000-0000-000000000005",
                        "00000000-0000-0000-0000-000000000004"),
                ids(first));

        JsonNode second = list(fixture.owner(), fixture.workspaceId(),
                "?action=" + action + "&page=1&size=2");
        assertEquals(List.of(
                        "00000000-0000-0000-0000-000000000003",
                        "00000000-0000-0000-0000-000000000002"),
                ids(second));

        JsonNode third = list(fixture.owner(), fixture.workspaceId(),
                "?action=" + action + "&page=2&size=2");
        assertEquals(List.of("00000000-0000-0000-0000-000000000001"), ids(third));

        JsonNode clamped = list(fixture.owner(), fixture.workspaceId(),
                "?action=" + action + "&page=-2&size=500");
        assertEquals(0, clamped.path("page").asInt());
        assertEquals(100, clamped.path("size").asInt());
        assertEquals(5, entries(clamped).size());

        JsonNode empty = list(fixture.owner(), fixture.workspaceId(),
                "?action=" + action("empty") + "&size=20");
        assertTrue(entries(empty).isEmpty());
        assertEquals(0, empty.path("totalElements").asLong());
        assertEquals(0, empty.path("totalPages").asInt());
    }

    @Test
    void boundaryDatesActionAndActorFiltersAreApplied() {
        Fixture fixture = fixture();
        String action = action("filters");
        Instant from = Instant.parse("2026-12-10T10:00:00Z");
        Instant middle = Instant.parse("2026-12-10T10:30:00Z");
        Instant to = Instant.parse("2026-12-10T11:00:00Z");
        UUID atFrom = seed(fixture.workspaceId(), fixture.ownerId(), action, from,
                "workspace", "inclusive from", null);
        UUID inWindow = seed(fixture.workspaceId(), fixture.outsiderId(), action, middle,
                "workspace", "inside", null);
        UUID atTo = seed(fixture.workspaceId(), fixture.ownerId(), action, to,
                "workspace", "exclusive to", null);

        JsonNode window = list(fixture.owner(), fixture.workspaceId(),
                "?action=" + action + "&from=" + from + "&to=" + to + "&size=10");
        assertEquals(List.of(inWindow.toString(), atFrom.toString()), ids(window));
        assertFalse(ids(window).contains(atTo.toString()), "to must be exclusive");

        JsonNode ownerActor = list(fixture.owner(), fixture.workspaceId(),
                "?action=" + action + "&actorId=" + fixture.ownerId() + "&size=10");
        assertEquals(List.of(atTo.toString(), atFrom.toString()), ids(ownerActor));
        assertTrue(entries(ownerActor).stream()
                .allMatch(row -> fixture.ownerId().toString()
                        .equals(row.path("actorUserId").asText())));

        JsonNode outsiderActor = list(fixture.owner(), fixture.workspaceId(),
                "?action=" + action + "&actorId=" + fixture.outsiderId() + "&size=10");
        assertEquals(List.of(inWindow.toString()), ids(outsiderActor));

        ResponseEntity<String> reversed = exchange(fixture.owner(), fixture.workspaceId(),
                "?from=" + to + "&to=" + from);
        assertEquals(HttpStatus.BAD_REQUEST, reversed.getStatusCode(), reversed.getBody());
        assertEquals("INVALID_REQUEST", problemCode(reversed));

        ResponseEntity<String> malformedInstant = exchange(fixture.owner(), fixture.workspaceId(),
                "?from=not-an-instant");
        assertEquals(HttpStatus.BAD_REQUEST, malformedInstant.getStatusCode(),
                malformedInstant.getBody());
        assertEquals("INVALID_REQUEST", problemCode(malformedInstant));

        ResponseEntity<String> malformedActor = exchange(fixture.owner(), fixture.workspaceId(),
                "?actorId=not-a-uuid");
        assertEquals(HttpStatus.BAD_REQUEST, malformedActor.getStatusCode(),
                malformedActor.getBody());
        assertEquals("INVALID_REQUEST", problemCode(malformedActor));
    }

    @Test
    void nonMemberAndAnonymousCannotReadTheGovernanceLog() {
        Fixture fixture = fixture();
        UUID row = seed(fixture.workspaceId(), fixture.ownerId(), action("auth"),
                Instant.now(), "workspace", "visible only to members", null);

        ResponseEntity<String> foreign = exchange(fixture.outsider(), fixture.workspaceId(), "");
        assertEquals(HttpStatus.NOT_FOUND, foreign.getStatusCode(), foreign.getBody());
        assertEquals("WORKSPACE_NOT_FOUND", problemCode(foreign));
        assertFalse(foreign.getBody() == null || foreign.getBody().contains(row.toString()),
                "a refusal must not echo the row");

        ResponseEntity<String> unknown = exchange(fixture.owner(), UUID.randomUUID().toString(), "");
        assertEquals(HttpStatus.NOT_FOUND, unknown.getStatusCode(), unknown.getBody());
        assertEquals("WORKSPACE_NOT_FOUND", problemCode(unknown));

        ResponseEntity<String> anonymous = exchange(null, fixture.workspaceId(), "");
        assertEquals(HttpStatus.UNAUTHORIZED, anonymous.getStatusCode(), anonymous.getBody());
        assertEquals("AUTHORIZATION_REQUIRED", problemCode(anonymous));
    }

    @Test
    void detailsAreRedactedBoundedAndNullStaysNull() {
        Fixture fixture = fixture();
        String action = action("redaction");
        String requestId = "task2275-request-" + mark();
        String details = "Authorization: Bearer " + TOKEN_MARKER
                + "; credential=" + SECRET_MARKER + "; " + "x".repeat(600);
        UUID redacted = seed(fixture.workspaceId(), fixture.ownerId(), action, Instant.now(),
                "workspace", details, requestId);
        UUID blank = seed(fixture.workspaceId(), fixture.ownerId(), action,
                Instant.now().minusSeconds(1), "workspace", null, null);

        String raw = listRaw(fixture.owner(), fixture.workspaceId(),
                "?action=" + action + "&size=10");
        assertTrue(raw.contains(redacted.toString()));
        assertTrue(raw.contains(blank.toString()));
        assertFalse(raw.contains(TOKEN_MARKER), "token-shaped material must not reach the wire");
        assertFalse(raw.contains(SECRET_MARKER), "credential material must not reach the wire");

        JsonNode entries = parse(raw).path("entries");
        JsonNode redactedRow = entry(entries, redacted);
        assertEquals(requestId, redactedRow.path("requestId").asText(),
                "requestId is deliberately part of this governance DTO");
        assertTrue(redactedRow.path("detail").asText().endsWith("..."));
        assertTrue(redactedRow.path("detail").asText().length() <= 403,
                "detail is capped at 400 chars plus the ellipsis");

        JsonNode blankRow = entry(entries, blank);
        assertTrue(blankRow.path("detail").isNull(), "blank detail must stay null, not \"null\"");
        assertTrue(blankRow.path("requestId").isNull());
    }

    // --- fixtures ---------------------------------------------------------------------------

    private record Fixture(AuthResponse owner, UUID ownerId, AuthResponse outsider,
                           UUID outsiderId, String workspaceId, String otherWorkspaceId) {}

    private Fixture fixture() {
        AuthResponse owner = register("owner");
        UUID ownerId = UUID.fromString(owner.getUser().getId());
        String workspaceId = workspaceFixture.ensureOwnedWorkspace(
                ownerId, "Audit governance " + mark()).getId().toString();
        String otherWorkspaceId = workspaceFixture.createOwnedWorkspace(
                "Audit governance other " + mark(), ownerId.toString()).getId().toString();
        AuthResponse outsider = register("outsider");
        return new Fixture(owner, ownerId, outsider,
                UUID.fromString(outsider.getUser().getId()), workspaceId, otherWorkspaceId);
    }

    private AuthResponse register(String prefix) {
        String email = "task2275-" + prefix + "-" + mark() + "@test.com";
        ResponseEntity<AuthResponse> response = restClient.postForEntity(
                url("/api/v1/auth/register"),
                new RegisterRequest(email, TestDataFactory.PASSWORD, "Workspace Audit API"),
                AuthResponse.class);
        assertEquals(HttpStatus.CREATED, response.getStatusCode(), String.valueOf(response.getBody()));
        assertNotNull(response.getBody());
        return response.getBody();
    }

    private UUID seed(String workspaceId, UUID actorId, String action, Instant at,
                      String scope, String details, String requestId) {
        return seedWithId(UUID.randomUUID(), workspaceId, actorId, action, at, scope, details,
                requestId);
    }

    private UUID seedWithId(UUID id, String workspaceId, UUID actorId, String action, Instant at,
                            String scope, String details, String requestId) {
        auditIds.add(id);
        jdbc.update("INSERT INTO audit_logs (id, user_id, workspace_id, action, resource_type,"
                        + " resource_id, details, created_at, audit_scope, request_id)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, actorId, workspaceId == null ? null : UUID.fromString(workspaceId),
                action, "workspace_task", id.toString(), details, Timestamp.from(at),
                scope, requestId);
        return id;
    }

    private JsonNode list(AuthResponse caller, String workspaceId, String query) {
        return parse(listRaw(caller, workspaceId, query));
    }

    private String listRaw(AuthResponse caller, String workspaceId, String query) {
        ResponseEntity<String> response = exchange(caller, workspaceId, query);
        assertEquals(HttpStatus.OK, response.getStatusCode(), response.getBody());
        assertNotNull(response.getBody());
        return response.getBody();
    }

    private ResponseEntity<String> exchange(AuthResponse caller, String workspaceId, String query) {
        HttpHeaders headers = new HttpHeaders();
        if (caller != null) {
            headers.setBearerAuth(caller.getAccessToken());
        }
        return restClient.exchange(
                url("/api/v1/workspaces/" + workspaceId + "/audit-logs" + query),
                HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    private JsonNode parse(String body) {
        try {
            return objectMapper.readTree(body);
        } catch (Exception cause) {
            throw new IllegalStateException("response is not JSON: " + body, cause);
        }
    }

    private String problemCode(ResponseEntity<String> response) {
        try {
            return objectMapper.readTree(response.getBody()).path("code").asText("");
        } catch (Exception cause) {
            return "";
        }
    }

    private static List<JsonNode> entries(JsonNode body) {
        List<JsonNode> rows = new ArrayList<>();
        body.path("entries").forEach(rows::add);
        return rows;
    }

    private static List<String> ids(JsonNode body) {
        return entries(body).stream().map(row -> row.path("id").asText()).toList();
    }

    private static JsonNode entry(JsonNode entries, UUID id) {
        for (JsonNode row : entries) {
            if (id.toString().equals(row.path("id").asText())) {
                return row;
            }
        }
        throw new AssertionError("entry not found: " + id);
    }

    private String action(String suffix) {
        return "task2275_" + suffix + "_" + mark();
    }

    private String mark() {
        return Unique.now();
    }

    /** A monotonic fixture suffix; the class runs serially, so no clock race is needed. */
    private static final class Unique {
        private static int last;

        private static synchronized String now() {
            last += 1;
            return Long.toHexString(System.nanoTime()) + "-" + last;
        }
    }
}
