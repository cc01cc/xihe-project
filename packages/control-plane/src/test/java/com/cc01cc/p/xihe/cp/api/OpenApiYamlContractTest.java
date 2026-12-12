package com.cc01cc.p.xihe.cp.api;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenApiYamlContractTest extends OpenApiYamlContractTestBase {
    @Test
    void openApiParsesAndContainsFollowUpQueueRoutes() throws Exception {
        Path contract = Path.of("..", "..", "spec", "protocol", "http", "openapi.yaml");
        try (InputStream input = Files.newInputStream(contract)) {
            Object parsed = new Yaml().load(input);
            assertInstanceOf(Map.class, parsed);
            Map<?, ?> document = (Map<?, ?>) parsed;
            assertInstanceOf(Map.class, document.get("paths"));
            Map<?, ?> paths = (Map<?, ?>) document.get("paths");
            assertTrue(paths.containsKey("/api/v1/sessions/{sessionId}/follow-ups"));
            assertTrue(paths.containsKey("/api/v1/sessions/{sessionId}/follow-ups/{itemId}"));
            assertTrue(paths.containsKey("/api/v1/sessions/{sessionId}/follow-ups/continue"));
        }
    }

    @Test
    void openApiContainsScheduledTaskRoutesAndSourceEnum() throws Exception {
        Path contract = Path.of("..", "..", "spec", "protocol", "http", "openapi.yaml");
        try (InputStream input = Files.newInputStream(contract)) {
            Map<?, ?> document = new Yaml().load(input);
            Map<?, ?> paths = (Map<?, ?>) document.get("paths");
            String base = "/api/v1/workspaces/{workspaceId}/scheduled-tasks";
            assertTrue(paths.containsKey(base), "scheduled-tasks collection route is contracted");
            assertTrue(paths.containsKey(base + "/{taskId}"), "scheduled-tasks item route is contracted");
            assertTrue(paths.containsKey(base + "/{taskId}/rerun"), "rerun disposition route is contracted");
            assertTrue(paths.containsKey(base + "/{taskId}/remove"), "remove disposition route is contracted");
            assertTrue(paths.containsKey(base + "/{taskId}/postpone"), "postpone disposition route is contracted");
            Map<?, ?> schemas = (Map<?, ?>) ((Map<?, ?>) document.get("components")).get("schemas");
            assertSourceEnumContains(schemas, "WorkspaceJob");
            assertSourceEnumContains(schemas, "WorkspaceJobStartRequest");
            Map<?, ?> scheduledTask = (Map<?, ?>) schemas.get("ScheduledTask");
            assertInstanceOf(Map.class, scheduledTask, "ScheduledTask schema is contracted");
            Map<?, ?> properties = (Map<?, ?>) scheduledTask.get("properties");
            assertTrue(properties.containsKey("createdBy"), "read DTO carries createdBy");
            assertTrue(properties.containsKey("missedReason"), "read DTO carries missedReason");
        }
    }

    @Test
    void openApiContainsSessionMonitorRouteAndSchemaBlocks() throws Exception {
        Path contract = Path.of("..", "..", "spec", "protocol", "http", "openapi.yaml");
        try (InputStream input = Files.newInputStream(contract)) {
            Map<?, ?> document = new Yaml().load(input);
            Map<?, ?> paths = (Map<?, ?>) document.get("paths");
            assertTrue(paths.containsKey("/api/v1/chat/sessions/{sessionId}/monitor"),
                    "session monitor route is contracted");
            Map<?, ?> schemas = (Map<?, ?>) ((Map<?, ?>) document.get("components")).get("schemas");
            Map<?, ?> monitor = (Map<?, ?>) schemas.get("SessionMonitorResponse");
            assertInstanceOf(Map.class, monitor, "SessionMonitorResponse schema is contracted");
            Map<?, ?> properties = (Map<?, ?>) monitor.get("properties");
            assertTrue(properties.containsKey("generatedAt"));
            assertTrue(properties.containsKey("session"));
            assertTrue(properties.containsKey("activity"));
            assertTrue(properties.containsKey("history"));
            assertTrue(properties.containsKey("readiness"));
            Map<?, ?> history = (Map<?, ?>) schemas.get("SessionMonitorHistory");
            assertInstanceOf(Map.class, history, "SessionMonitorHistory schema is contracted");
            Map<?, ?> historyProperties = (Map<?, ?>) history.get("properties");
            assertTrue(historyProperties.containsKey("windowSize"));
            assertTrue(historyProperties.containsKey("counts"));
            assertTrue(historyProperties.containsKey("recent"));
            Map<?, ?> readiness = (Map<?, ?>) schemas.get("SessionMonitorReadiness");
            assertInstanceOf(Map.class, readiness, "SessionMonitorReadiness schema is contracted");
            Map<?, ?> readinessProperties = (Map<?, ?>) readiness.get("properties");
            assertTrue(readinessProperties.containsKey("connection"));
            assertTrue(readinessProperties.containsKey("agent"));
            assertTrue(readinessProperties.containsKey("lastObservedRun"));
        }
    }

    @Test
    void openApiContractsTheRunReadFaceSkillsSnapshotReplay() throws Exception {
        Path contract = Path.of("..", "..", "spec", "protocol", "http", "openapi.yaml");
        try (InputStream input = Files.newInputStream(contract)) {
            Map<?, ?> document = (Map<?, ?>) new Yaml().load(input);
            Map<?, ?> schemas = (Map<?, ?>) ((Map<?, ?>) document.get("components")).get("schemas");
            Map<?, ?> status = (Map<?, ?>) schemas.get("ChatRunStatusResponse");
            assertInstanceOf(Map.class, status, "ChatRunStatusResponse is contracted");
            Map<?, ?> field = (Map<?, ?>) ((Map<?, ?>) status.get("properties")).get("skillsSnapshot");
            assertInstanceOf(Map.class, field, "the read face carries skillsSnapshot");
            assertTrue(String.valueOf(field.get("description")).contains("null"),
                    "the null contract must be stated on the field: " + field.get("description"));
            String cases = String.valueOf(field.get("oneOf"));
            assertTrue(cases.contains("ChatRunSkillsSnapshot") && cases.contains("null"),
                    "skillsSnapshot is the document or null, never an empty object: " + cases);
            Map<?, ?> snapshot = (Map<?, ?>) schemas.get("ChatRunSkillsSnapshot");
            assertInstanceOf(Map.class, snapshot, "ChatRunSkillsSnapshot is contracted");
            Map<?, ?> snapshotProperties = (Map<?, ?>) snapshot.get("properties");
            for (String name : List.of("version", "status", "source", "capturedAt", "snapshotSource",
                    "maxSkills", "truncated", "diagnostics", "items")) {
                assertTrue(snapshotProperties.containsKey(name),
                        "ChatRunSkillsSnapshot must carry " + name);
            }
            String snapshotSource = String.valueOf(snapshotProperties.get("snapshotSource"));
            assertTrue(snapshotSource.contains("frozen") && snapshotSource.contains("inherited"),
                    "snapshotSource must name both origins (D28-39 ②): " + snapshotSource);
            Map<?, ?> item = (Map<?, ?>) schemas.get("ChatRunSkillsSnapshotItem");
            assertInstanceOf(Map.class, item, "ChatRunSkillsSnapshotItem is contracted");
            Map<?, ?> itemProperties = (Map<?, ?>) item.get("properties");
            for (String name : List.of("skillId", "qualifiedName", "name", "description", "version",
                    "contentHash", "oversize", "tier")) {
                assertTrue(itemProperties.containsKey(name), "the item must carry " + name);
            }
            assertFalse(itemProperties.containsKey("body"),
                    "D28-35: the replay must not contract a skill body");
            assertInstanceOf(Map.class, schemas.get("ChatRunSkillsSnapshotTier"),
                    "ChatRunSkillsSnapshotTier is contracted");
        }
    }

    @Test
    void openApiContractsTheRunReadFaceBudgetVisibility() throws Exception {
        Path contract = Path.of("..", "..", "spec", "protocol", "http", "openapi.yaml");
        try (InputStream input = Files.newInputStream(contract)) {
            Map<?, ?> document = (Map<?, ?>) new Yaml().load(input);
            Map<?, ?> schemas = (Map<?, ?>) ((Map<?, ?>) document.get("components")).get("schemas");
            Map<?, ?> status = (Map<?, ?>) schemas.get("ChatRunStatusResponse");
            assertInstanceOf(Map.class, status, "ChatRunStatusResponse is contracted");
            Map<?, ?> properties = (Map<?, ?>) status.get("properties");
            List<String> budgetFields = List.of("tokenCount", "budgetConsumed", "runMaxTokens",
                    "runMaxTokensCeiling", "budgetAccounting");
            for (String name : budgetFields) {
                assertInstanceOf(Map.class, properties.get(name), "the run view must contract " + name);
            }
            List<?> required = (List<?>) status.get("required");
            for (String name : budgetFields) {
                assertTrue(required.contains(name), "required must carry " + name + ": " + required);
            }
            Map<?, ?> budgetConsumed = (Map<?, ?>) properties.get("budgetConsumed");
            String budgetType = String.valueOf(budgetConsumed.get("type"));
            assertTrue(budgetType.contains("null"), "budgetConsumed is nullable: " + budgetType);
            String budgetDescription = String.valueOf(budgetConsumed.get("description"));
            assertTrue(budgetDescription.contains("never 0"),
                    "the null contract (not recorded, never 0) must be stated: " + budgetDescription);
            Map<?, ?> accounting = (Map<?, ?>) properties.get("budgetAccounting");
            String enumValues = String.valueOf(accounting.get("enum"));
            assertTrue(enumValues.contains("growth") && enumValues.contains("cumulative"),
                    "budgetAccounting names both bases: " + enumValues);
        }
    }

    @Test
    void openApiWorkspaceEventStreamDocumentsScheduledTasksChangedKind() throws Exception {
        Path contract = Path.of("..", "..", "spec", "protocol", "http", "openapi.yaml");
        try (InputStream input = Files.newInputStream(contract)) {
            Map<?, ?> document = new Yaml().load(input);
            Map<?, ?> paths = (Map<?, ?>) document.get("paths");
            Map<?, ?> events = (Map<?, ?>) paths.get("/api/v1/workspaces/{workspaceId}/events");
            assertInstanceOf(Map.class, events, "workspace event stream route is contracted");
            Map<?, ?> get = (Map<?, ?>) events.get("get");
            String description = String.valueOf(get.get("description"));
            assertTrue(description.contains("scheduled_tasks_changed"),
                    "workspace event stream must document the scheduled_tasks_changed invalidation kind");
            assertTrue(description.contains("scheduled-tasks"),
                    "scheduled_tasks_changed must point clients at the scheduled-tasks refetch route");
            String example = String.valueOf(((Map<?, ?>) ((Map<?, ?>) get.get("responses"))
                    .get("200")).get("content"));
            assertTrue(example.contains("scheduled_tasks_changed"),
                    "workspace event stream example must carry the scheduled_tasks_changed event");
        }
    }

    @Test
    void openApiContainsTransportAttemptRouteSchemasAndSessionEvents() throws Exception {
        Path contract = Path.of("..", "..", "spec", "protocol", "http", "openapi.yaml");
        try (InputStream input = Files.newInputStream(contract)) {
            Map<?, ?> document = new Yaml().load(input);
            Map<?, ?> paths = (Map<?, ?>) document.get("paths");
            assertTrue(paths.containsKey("/api/v1/chat/runs/{runId}/attempts"),
                    "per-run transport attempts route is contracted");
            Map<?, ?> schemas = (Map<?, ?>) ((Map<?, ?>) document.get("components")).get("schemas");
            assertInstanceOf(Map.class, schemas.get("RunTransportAttemptsResponse"),
                    "RunTransportAttemptsResponse schema is contracted");
            assertInstanceOf(Map.class, schemas.get("ChatTransportAggregate"),
                    "ChatTransportAggregate schema is contracted");
            Map<?, ?> attempt = (Map<?, ?>) schemas.get("ChatTransportAttempt");
            assertInstanceOf(Map.class, attempt, "ChatTransportAttempt schema is contracted");
            Map<?, ?> attemptProperties = (Map<?, ?>) attempt.get("properties");
            assertTrue(attemptProperties.containsKey("lastProgressStage"),
                    "bounded stage sample is part of the attempt projection");
            assertTrue(attemptProperties.containsKey("lastProgressElapsedMs"));
            assertTrue(attemptProperties.containsKey("uploadBytes"));
            assertTrue(attemptProperties.containsKey("downloadBytes"));
            Map<?, ?> monitor = (Map<?, ?>) schemas.get("SessionMonitorResponse");
            Map<?, ?> monitorProperties = (Map<?, ?>) monitor.get("properties");
            assertTrue(monitorProperties.containsKey("transport"),
                    "session monitor response carries the transport aggregate");
            Map<?, ?> events = (Map<?, ?>) paths.get("/api/v1/events");
            assertInstanceOf(Map.class, events, "session event stream route is contracted");
            Map<?, ?> get = (Map<?, ?>) events.get("get");
            String description = String.valueOf(get.get("description"));
            assertTrue(description.contains("transport_progress"),
                    "session channel must document transport_progress");
            assertTrue(description.contains("transport_attempt"),
                    "session channel must document transport_attempt");
            String example = String.valueOf(((Map<?, ?>) ((Map<?, ?>) get.get("responses"))
                    .get("200")).get("content"));
            assertTrue(example.contains("transport_progress"),
                    "session stream example must carry a transport_progress event");
            assertTrue(example.contains("transport_attempt"),
                    "session stream example must carry a transport_attempt event");
        }
    }

    @Test
    void openApiContainsCredentialDeliveryRoutesAndSchemas() throws Exception {
        Path contract = Path.of("..", "..", "spec", "protocol", "http", "openapi.yaml");
        try (InputStream input = Files.newInputStream(contract)) {
            Map<?, ?> document = new Yaml().load(input);
            Map<?, ?> paths = (Map<?, ?>) document.get("paths");
            assertTrue(paths.containsKey("/api/v1/credentials/{id}/reveal"),
                    "reveal route is contracted");
            assertTrue(paths.containsKey("/api/v1/credentials/{id}/events"),
                    "events read route is contracted");
            Map<?, ?> schemas = (Map<?, ?>) ((Map<?, ?>) document.get("components")).get("schemas");
            assertTrue(schemas.containsKey("CredentialRevealRequest"),
                    "CredentialRevealRequest schema is contracted");
            assertTrue(schemas.containsKey("CredentialRevealView"),
                    "CredentialRevealView schema is contracted");
            assertTrue(schemas.containsKey("CredentialEventsView"),
                    "CredentialEventsView schema is contracted");
        }
    }

    @Test
    void openApiContainsDeleteImpactRouteAndBlockedDeleteContract() throws Exception {
        Path contract = Path.of("..", "..", "spec", "protocol", "http", "openapi.yaml");
        try (InputStream input = Files.newInputStream(contract)) {
            Map<?, ?> document = new Yaml().load(input);
            Map<?, ?> paths = (Map<?, ?>) document.get("paths");
            assertTrue(paths.containsKey("/api/v1/provider-connections/{connectionId}/delete-impact"),
                    "delete-impact route is contracted");
            Map<?, ?> delete = (Map<?, ?>) paths.get("/api/v1/provider-connections/{connectionId}");
            assertInstanceOf(Map.class, delete, "provider connection item route is contracted");
            Map<?, ?> deleteMethod = (Map<?, ?>) delete.get("delete");
            assertInstanceOf(Map.class, deleteMethod, "DELETE method is contracted");
            Map<?, ?> responses = (Map<?, ?>) deleteMethod.get("responses");
            assertTrue(responses.containsKey("409"),
                    "DELETE must contract the CONNECTION_IN_USE 409 response");
            Map<?, ?> schemas = (Map<?, ?>) ((Map<?, ?>) document.get("components")).get("schemas");
            Map<?, ?> impact = (Map<?, ?>) schemas.get("DeleteImpactView");
            assertInstanceOf(Map.class, impact, "DeleteImpactView schema is contracted");
            Map<?, ?> properties = (Map<?, ?>) impact.get("properties");
            for (String field : List.of("bindingCount", "bindingUserScopes", "defaultTemplateRef",
                    "profileCount", "profileScopes", "sessionCount", "blocked")) {
                assertTrue(properties.containsKey(field),
                        "DeleteImpactView must carry " + field);
            }
            assertTrue(schemas.containsKey("ConnectionInUseProblem"),
                    "ConnectionInUseProblem schema is contracted");
        }
    }

    @Test
    void openApiContainsMemberRoutesAndAccountIdentifierSchemas() throws Exception {
        Path contract = Path.of("..", "..", "spec", "protocol", "http", "openapi.yaml");
        try (InputStream input = Files.newInputStream(contract)) {
            Map<?, ?> document = new Yaml().load(input);
            Map<?, ?> paths = (Map<?, ?>) document.get("paths");
            String base = "/api/v1/workspaces/{workspaceId}/members";
            assertTrue(paths.containsKey(base), "members collection route is contracted");
            assertTrue(paths.containsKey(base + "/{userId}"), "members item route is contracted");
            Map<?, ?> collection = (Map<?, ?>) paths.get(base);
            assertInstanceOf(Map.class, collection, "members collection methods are contracted");
            assertTrue(collection.containsKey("get"), "member list is contracted");
            assertTrue(collection.containsKey("post"), "member add is contracted");
            Map<?, ?> item = (Map<?, ?>) paths.get(base + "/{userId}");
            assertInstanceOf(Map.class, item, "members item methods are contracted");
            assertTrue(item.containsKey("patch"), "member role update is contracted");
            assertTrue(item.containsKey("delete"), "member removal is contracted");
            Map<?, ?> schemas = (Map<?, ?>) ((Map<?, ?>) document.get("components")).get("schemas");
            Map<?, ?> memberView = (Map<?, ?>) schemas.get("MemberView");
            assertInstanceOf(Map.class, memberView, "MemberView schema is contracted");
            Map<?, ?> properties = (Map<?, ?>) memberView.get("properties");
            for (String field : List.of("userId", "username", "email", "name", "role", "createdAt")) {
                assertTrue(properties.containsKey(field), "MemberView must carry " + field);
            }
            assertTrue(schemas.containsKey("MemberAddRequest"), "MemberAddRequest schema is contracted");
            assertTrue(schemas.containsKey("MemberPresetUpdateRequest"),
                    "MemberPresetUpdateRequest schema is contracted");
            Map<?, ?> register = (Map<?, ?>) schemas.get("RegisterRequest");
            assertInstanceOf(Map.class, register, "RegisterRequest schema is contracted");
            assertTrue(((Map<?, ?>) register.get("properties")).containsKey("username"),
                    "RegisterRequest must carry the optional username (ruling #7)");
            Map<?, ?> login = (Map<?, ?>) schemas.get("LoginRequest");
            assertInstanceOf(Map.class, login, "LoginRequest schema is contracted");
            assertTrue(((Map<?, ?>) login.get("properties")).containsKey("identifier"),
                    "LoginRequest must carry the dual identifier (ruling #7)");
        }
    }

    @Test
    void openApiContainsInstanceOwnershipRoutesAndRoleSchemas() throws Exception {
        Path contract = Path.of("..", "..", "spec", "protocol", "http", "openapi.yaml");
        try (InputStream input = Files.newInputStream(contract)) {
            Map<?, ?> parsed = new Yaml().load(input);
            assertInstanceOf(Map.class, parsed);
            Map<?, ?> document = (Map<?, ?>) parsed;
            Map<?, ?> paths = (Map<?, ?>) document.get("paths");
            assertTrue(paths.containsKey("/api/v1/instance/owner"),
                    "GET/PUT /api/v1/instance/owner is contracted");
            assertFalse(paths.containsKey("/api/v1/users/{userId}/role"),
                    "PATCH /api/v1/users/{userId}/role is retired");
            assertTrue(paths.containsKey("/api/v1/me/permissions"),
                    "the self-service capability summary is contracted");
            Map<?, ?> ownerPath = (Map<?, ?>) paths.get("/api/v1/instance/owner");
            assertTrue(ownerPath.containsKey("get"), "owner read is contracted");
            assertTrue(ownerPath.containsKey("put"), "owner transfer is contracted");
            Map<?, ?> mePath = (Map<?, ?>) paths.get("/api/v1/me/permissions");
            assertTrue(mePath.containsKey("get"), "me/permissions read is contracted");
            Map<?, ?> schemas = (Map<?, ?>) ((Map<?, ?>) document.get("components")).get("schemas");
            Map<?, ?> ownerView = (Map<?, ?>) schemas.get("InstanceOwnerView");
            assertInstanceOf(Map.class, ownerView, "InstanceOwnerView schema is contracted");
            Map<?, ?> ownerProps = (Map<?, ?>) ownerView.get("properties");
            for (String field : List.of("ownerUserId", "assignedAt", "isCurrentUser")) {
                assertTrue(ownerProps.containsKey(field), "InstanceOwnerView must carry " + field);
            }
            for (String forbidden : List.of("username", "email", "name")) {
                assertTrue(!ownerProps.containsKey(forbidden),
                        "InstanceOwnerView must not expose " + forbidden + " (account enumeration)");
            }
            assertFalse(schemas.containsKey("UserRoleChangeRequest"),
                    "UserRoleChangeRequest schema is retired");
            assertFalse(schemas.containsKey("UserRoleView"),
                    "UserRoleView schema is retired");
            assertTrue(schemas.containsKey("UserCapabilities"),
                    "UserCapabilities schema is contracted");
            assertTrue(schemas.containsKey("InstanceOwnerTransferRequest"),
                    "InstanceOwnerTransferRequest schema is contracted");
            Map<?, ?> transferRequest = (Map<?, ?>) schemas.get("InstanceOwnerTransferRequest");
            Map<?, ?> transferProperties = (Map<?, ?>) transferRequest.get("properties");
            assertTrue(transferProperties.containsKey("reason"),
                    "the emergency face carries a required-when-emergency reason");
            assertEquals(List.of("targetUserId", "password"), transferRequest.get("required"),
                    "reason stays optional on the wire; only the emergency face requires it");
            assertEquals(200, ((Map<?, ?>) transferProperties.get("reason")).get("maxLength"));
            assertTrue(String.valueOf(((Map<?, ?>) ownerPath.get("put")).get("description"))
                            .contains("instance_owner_emergency_transferred"),
                    "the emergency face and its audit row are contracted");
        }
    }
}
