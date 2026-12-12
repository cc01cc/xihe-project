package com.cc01cc.p.xihe.cp.api;

import com.cc01cc.p.xihe.cp.policy.GrantSources;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenApiYamlContractIdentityTest extends OpenApiYamlContractTestBase {
    @Test
    void openApiContainsInstanceIdentityRouteAndSpecShapedSchema() throws Exception {
        Path contract = Path.of("..", "..", "spec", "protocol", "http", "openapi.yaml");
        try (InputStream input = Files.newInputStream(contract)) {
            Map<?, ?> document = (Map<?, ?>) new Yaml().load(input);
            Map<?, ?> paths = (Map<?, ?>) document.get("paths");
            assertTrue(paths.containsKey("/api/v1/instance/identity"),
                    "GET /api/v1/instance/identity is contracted (contract-first, PLAN-0767 M1)");
            Map<?, ?> identityPath = (Map<?, ?>) paths.get("/api/v1/instance/identity");
            Map<?, ?> get = (Map<?, ?>) identityPath.get("get");
            assertInstanceOf(Map.class, get, "the identity read operation is contracted");
            assertEquals("getInstanceIdentity", get.get("operationId"));
            Map<?, ?> responses = (Map<?, ?>) get.get("responses");
            assertTrue(responses.containsKey("200"), "identity read contracts a 200");
            assertTrue(responses.containsKey("401"), "unauthenticated callers get 401 from the JWT filter");
            assertTrue(responses.containsKey("403"), "authenticated callers without READ_INSTANCE_CONTENT get 403");
            Map<?, ?> schemas = (Map<?, ?>) ((Map<?, ?>) document.get("components")).get("schemas");
            Map<?, ?> view = (Map<?, ?>) schemas.get("InstanceIdentityView");
            assertInstanceOf(Map.class, view, "InstanceIdentityView schema is contracted");
            Map<?, ?> properties = (Map<?, ?>) view.get("properties");
            for (String field : List.of("instanceId", "createdAt", "schemaVersion")) {
                assertTrue(properties.containsKey(field), "InstanceIdentityView must carry " + field);
            }
            assertFalse(properties.containsKey("moduleVersions"),
                    "module versions stay on GET /api/v1/version (spec §5 / §8.3)");
            assertFalse(properties.containsKey("ownerPrincipalId"),
                    "ownership is a separate audited surface, not part of the identity card");
            assertFalse(properties.containsKey("envOverride"),
                    "the boot-time env override state is not exposed on a READ_INSTANCE_CONTENT read");
            assertEquals(Boolean.FALSE, view.get("additionalProperties"),
                    "the identity card is closed (additionalProperties: false)");
            List<?> required = (List<?>) view.get("required");
            assertTrue(required.contains("instanceId") && required.contains("createdAt"));
        }
    }

    @Test
    void openApiContainsUserManagementRoutesAndRegistrationPolicyCode() throws Exception {
        Path contract = Path.of("..", "..", "spec", "protocol", "http", "openapi.yaml");
        try (InputStream input = Files.newInputStream(contract)) {
            Map<?, ?> document = new Yaml().load(input);
            Map<?, ?> paths = (Map<?, ?>) document.get("paths");
            assertTrue(paths.containsKey("/api/v1/users"), "collection route is contracted");
            assertTrue(paths.containsKey("/api/v1/users/{userId}"), "detail/delete route is contracted");
            assertTrue(paths.containsKey("/api/v1/users/{userId}/status"), "status route is contracted");
            assertTrue(paths.containsKey("/api/v1/users/{userId}/password-reset"),
                    "password-reset route is contracted");
            assertFalse(paths.containsKey("/api/v1/users/{userId}/role"),
                    "the 0580 role route is retired");
            Map<?, ?> collection = (Map<?, ?>) paths.get("/api/v1/users");
            assertTrue(collection.containsKey("get"), "list is contracted");
            assertTrue(collection.containsKey("post"), "admin create is contracted");
            Map<?, ?> detail = (Map<?, ?>) paths.get("/api/v1/users/{userId}");
            assertTrue(detail.containsKey("get"), "detail is contracted");
            assertTrue(detail.containsKey("delete"), "soft delete is contracted");
            assertTrue(((Map<?, ?>) paths.get("/api/v1/users/{userId}/status")).containsKey("patch"));
            assertTrue(((Map<?, ?>) paths.get("/api/v1/users/{userId}/password-reset")).containsKey("post"));
            Map<?, ?> schemas = (Map<?, ?>) ((Map<?, ?>) document.get("components")).get("schemas");
            Map<?, ?> adminView = (Map<?, ?>) schemas.get("UserAdminView");
            assertInstanceOf(Map.class, adminView, "UserAdminView schema is contracted");
            Map<?, ?> viewProps = (Map<?, ?>) adminView.get("properties");
            for (String field : List.of("id", "email", "username", "name", "capabilities", "status",
                    "deletedAt", "createdAt")) {
                assertTrue(viewProps.containsKey(field), "UserAdminView must carry " + field);
            }
            assertFalse(viewProps.containsKey("role"),
                    "PLAN-0610 W3-2b: UserAdminView no longer exposes the legacy role string");
            for (String forbidden : List.of("passwordHash", "tokenVersion", "sessionVersion")) {
                assertTrue(!viewProps.containsKey(forbidden),
                        "UserAdminView must not expose " + forbidden);
            }
            String statusSchema = String.valueOf(
                    ((Map<?, ?>) ((Map<?, ?>) schemas.get("UserStatusRequest")).get("properties")).get("status"));
            assertTrue(statusSchema.contains("ACTIVE") && statusSchema.contains("DISABLED"),
                    "status enum is contracted: " + statusSchema);
            assertTrue(schemas.containsKey("UserAdminPage"), "UserAdminPage schema is contracted");
            assertTrue(schemas.containsKey("UserCreateRequest"), "UserCreateRequest schema is contracted");
            assertTrue(schemas.containsKey("UserCreatedResponse"), "UserCreatedResponse schema is contracted");
            assertTrue(schemas.containsKey("UserPasswordResetResponse"),
                    "UserPasswordResetResponse schema is contracted");
        }
    }

    @Test
    void openApiContainsWorkspaceAddressedSessionRouteAndContextErrorCodes() throws Exception {
        Path contract = Path.of("..", "..", "spec", "protocol", "http", "openapi.yaml");
        String raw = Files.readString(contract);
        try (InputStream input = Files.newInputStream(contract)) {
            Object parsed = new Yaml().load(input);
            assertInstanceOf(Map.class, parsed);
            Map<?, ?> document = (Map<?, ?>) parsed;
            Map<?, ?> paths = (Map<?, ?>) document.get("paths");
            assertTrue(paths.containsKey("/api/v1/workspaces/{workspaceId}/sessions"),
                    "workspace-addressed session creation is contracted");
            Map<?, ?> pathItem = (Map<?, ?>) paths.get("/api/v1/workspaces/{workspaceId}/sessions");
            assertTrue(pathItem.containsKey("post"), "the create operation is contracted");
            Map<?, ?> post = (Map<?, ?>) pathItem.get("post");
            assertEquals("createWorkspaceSession", post.get("operationId"),
                    "operationId is the one the implementation registers");
            Map<?, ?> responses = (Map<?, ?>) post.get("responses");
            assertInstanceOf(Map.class, responses, "responses are contracted");
            for (String status : List.of("201", "400", "401", "403")) {
                assertTrue(responses.containsKey(status),
                        "the operation must contract " + status + ", got " + responses.keySet());
            }
            assertFalse(responses.containsKey("404"),
                    "the create operation must not declare 404 (it is unreachable), got "
                            + responses.keySet());
            List<?> parameters = (List<?>) post.get("parameters");
            boolean workspacePathParam = parameters.stream().anyMatch(parameter -> {
                Map<?, ?> entry = (Map<?, ?>) parameter;
                return "path".equals(entry.get("in")) && "workspaceId".equals(entry.get("name"));
            });
            assertTrue(workspacePathParam, "workspaceId must be a required path parameter");
            String description = String.valueOf(post.get("description"));
            assertTrue(description.contains("WORKSPACE_CONTEXT_CONFLICT"),
                    "400 WORKSPACE_CONTEXT_CONFLICT must be named on the new route: " + description);
            assertTrue(description.contains("WORKSPACE_CONTEXT_REQUIRED"),
                    "409 WORKSPACE_CONTEXT_REQUIRED must be named in the document: " + description);
            Map<?, ?> legacyPath = (Map<?, ?>) paths.get("/api/v1/sessions");
            assertInstanceOf(Map.class, legacyPath, "the legacy sessions path is still contracted");
            Map<?, ?> legacyPost = (Map<?, ?>) legacyPath.get("post");
            assertInstanceOf(Map.class, legacyPost, "the legacy create operation is still contracted");
            Map<?, ?> legacyResponses = (Map<?, ?>) legacyPost.get("responses");
            assertTrue(legacyResponses.containsKey("409"),
                    "the legacy create operation must declare the 409 fallback, got " + legacyResponses.keySet());
            assertTrue(raw.contains("WORKSPACE_READ_ONLY"),
                    "WORKSPACE_READ_ONLY must stay documented (write guard contract)");
            Map<?, ?> forbidden = (Map<?, ?>) responses.get("403");
            assertInstanceOf(Map.class, forbidden, "the 403 response is contracted");
            String forbiddenText = String.valueOf(forbidden.get("description"));
            assertTrue(forbiddenText.contains("WORKSPACE_FORBIDDEN") && forbiddenText.contains("WORKSPACE_READ_ONLY"),
                    "403 must name both WORKSPACE_FORBIDDEN and WORKSPACE_READ_ONLY: " + forbiddenText);
        }
    }

    @Test
    void openApiContractsTheDerivedRunToolSurfaceOnTheSubjectDocument() throws Exception {
        Path contract = Path.of("..", "..", "spec", "protocol", "http", "openapi.yaml");
        try (InputStream input = Files.newInputStream(contract)) {
            Map<?, ?> document = (Map<?, ?>) new Yaml().load(input);
            Map<?, ?> paths = (Map<?, ?>) document.get("paths");
            String route = "/api/v1/agent-principals/{principalId}";
            Map<?, ?> patch = (Map<?, ?>) ((Map<?, ?>) paths.get(route)).get("patch");
            assertInstanceOf(Map.class, patch, route + " PATCH is contracted");
            String description = String.valueOf(patch.get("description"));
            assertTrue(description.contains("derivedRunToolMode"),
                    route + " PATCH must document the derived-run tool surface: " + description);
            String badRequest = String.valueOf(
                    ((Map<?, ?>) ((Map<?, ?>) patch.get("responses")).get("400")).get("description"));
            assertTrue(badRequest.contains("derivedRunToolMode"),
                    route + " 400 must name the key whose shape is refused: " + badRequest);
            assertTrue(paths.keySet().stream()
                            .noneMatch(path -> String.valueOf(path)
                                    .startsWith("/api/v1/instance/agent-principals")),
                    "the retired instance principal route family must stay uncontracted; "
                            + "no controller serves it, so its runtime answer is 404");
            Map<?, ?> schemas = (Map<?, ?>) ((Map<?, ?>) document.get("components")).get("schemas");
            for (String schema : List.of("AgentPrincipalUpdateRequest", "WorkspaceAgentView")) {
                Map<?, ?> properties = (Map<?, ?>) ((Map<?, ?>) schemas.get(schema)).get("properties");
                String policyDescription = String.valueOf(
                        ((Map<?, ?>) properties.get("contextPolicy")).get("description"));
                assertTrue(policyDescription.contains("derivedRunToolMode"),
                        schema + ".contextPolicy must name the second top-level key: " + policyDescription);
            }
            Map<?, ?> updateRequest = (Map<?, ?>) ((Map<?, ?>) schemas.get("AgentPrincipalUpdateRequest"))
                    .get("properties");
            String updatePolicy = String.valueOf(
                    ((Map<?, ?>) updateRequest.get("contextPolicy")).get("description"));
            assertTrue(updatePolicy.contains("none") && updatePolicy.contains("workspace"),
                    "the two accepted values must be named in the update schema: " + updatePolicy);
        }
    }

    @Test
    void openApiContainsAgentPrincipalScopeAndResourceGovernorContracts() throws Exception {
        Path contract = Path.of("..", "..", "spec", "protocol", "http", "openapi.yaml");
        String raw = Files.readString(contract);
        try (InputStream input = Files.newInputStream(contract)) {
            Map<?, ?> document = (Map<?, ?>) new Yaml().load(input);
            Map<?, ?> paths = (Map<?, ?>) document.get("paths");
            Map<?, ?> schemas = (Map<?, ?>) ((Map<?, ?>) document.get("components")).get("schemas");
            Map<?, ?> responses = (Map<?, ?>) ((Map<?, ?>) document.get("components")).get("responses");
            Map<?, ?> principals = (Map<?, ?>) paths.get("/api/v1/agent-principals");
            assertInstanceOf(Map.class, principals, "agent-principals collection is contracted");
            assertTrue(principals.containsKey("post"), "create is contracted");
            assertTrue(principals.containsKey("get"), "the list is contracted (M1.2)");
            List<?> listParams = (List<?>) ((Map<?, ?>) principals.get("get")).get("parameters");
            assertTrue(listParams.stream().anyMatch(candidate -> "query".equals(((Map<?, ?>) candidate).get("in"))
                            && "workspaceId".equals(((Map<?, ?>) candidate).get("name"))),
                    "the list must keep the workspaceId query parameter");
            assertTrue(listParams.stream().noneMatch(candidate -> "scope".equals(((Map<?, ?>) candidate).get("name"))),
                    "D-174: the tier scope query must not be contracted");
            Map<?, ?> createRequest = (Map<?, ?>) schemas.get("AgentPrincipalCreateRequest");
            assertTrue(((Map<?, ?>) createRequest.get("properties")).keySet().stream()
                            .noneMatch(key -> "scope".equals(key)),
                    "D-174: the create body no longer contracts a scope field");
            Map<?, ?> createView = (Map<?, ?>) schemas.get("AgentPrincipalCreateView");
            assertTrue(((Map<?, ?>) createView.get("properties")).keySet().stream()
                            .noneMatch(key -> "scope".equals(key)),
                    "D-174: the create response no longer contracts a scope field");
            Map<?, ?> workspaceAgentView = (Map<?, ?>) schemas.get("WorkspaceAgentView");
            assertTrue(((Map<?, ?>) workspaceAgentView.get("properties")).keySet().stream()
                            .noneMatch(key -> "source".equals(key)),
                    "D-174: the tier source badge left the workspace-agent view");
            Map<?, ?> disable = (Map<?, ?>) paths.get("/api/v1/agent-principals/{principalId}/disable");
            assertInstanceOf(Map.class, disable, "disable route is contracted");
            Map<?, ?> disableResponses = (Map<?, ?>) ((Map<?, ?>) disable.get("post")).get("responses");
            assertTrue(disableResponses.containsKey("204"), "disable answers 204");
            Map<?, ?> principalUpdate = (Map<?, ?>) paths.get("/api/v1/agent-principals/{principalId}");
            assertInstanceOf(Map.class, principalUpdate, "the principal update surface is contracted");
            assertInstanceOf(Map.class, principalUpdate.get("patch"),
                    "PATCH /api/v1/agent-principals/{principalId} carries the subject documents");
            Map<?, ?> updateBody = (Map<?, ?>) schemas.get("AgentPrincipalUpdateRequest");
            assertInstanceOf(Map.class, updateBody, "AgentPrincipalUpdateRequest is contracted");
            assertEquals(Boolean.FALSE, updateBody.get("additionalProperties"),
                    "D25-14/D29-21: only hooks/contextPolicy are accepted; any other key is a 400");
            assertEquals(1, updateBody.get("minProperties"),
                    "at least one document must be named (an empty PATCH body is a 400)");
            Map<?, ?> documentProps = (Map<?, ?>) updateBody.get("properties");
            for (String field : List.of("hooks", "contextPolicy")) {
                assertTrue(documentProps.containsKey(field), "the update body must carry " + field);
            }
            Map<?, ?> updateViewProps = (Map<?, ?>) ((Map<?, ?>) schemas.get("AgentPrincipalUpdateView"))
                    .get("properties");
            for (String field : List.of("principalId", "hooks", "contextPolicy")) {
                assertTrue(updateViewProps.containsKey(field), "the update view must echo " + field);
            }
            assertTrue(raw.contains("GUARD_HOOKS_IMMUTABLE"),
                    "the preset-guard refusal code is named on the wire contract");
            assertTrue(raw.contains("GUARD_CONTEXT_POLICY_IMMUTABLE"),
                    "the guard's memory-policy refusal keeps its own code (distinct semantics, D25-14)");
            assertTrue(raw.contains("writeMode judge is not implemented in v1")
                            || raw.contains("judge` is reserved for M2"),
                    "the v1-reserved writeMode value is documented");
            assertTrue(raw.contains("`passive` is `off|summary|judge`")
                            || raw.contains("passive: off|summary|judge"),
                    "the passive write mode is documented on the policy surface");
            assertTrue(raw.contains("status=candidate"),
                    "the wire contract states that passive writes only land as candidates");
            Map<?, ?> createProps = (Map<?, ?>) ((Map<?, ?>) schemas.get("AgentPrincipalCreateRequest"))
                    .get("properties");
            for (String field : List.of("name", "templateId", "defaultModelProvider",
                    "defaultModelName", "allowedModels")) {
                assertTrue(createProps.containsKey(field), "create request must carry " + field);
            }
            assertFalse(createProps.containsKey("scope"),
                    "D-174: the create request no longer carries a scope field");
            for (String schemaName : List.of("AgentPrincipalCreateView", "AgentPrincipalView")) {
                Map<?, ?> view = (Map<?, ?>) schemas.get(schemaName);
                assertInstanceOf(Map.class, view, schemaName + " is contracted");
                Map<?, ?> properties = (Map<?, ?>) view.get("properties");
                for (String field : List.of("principalId", "defaultModelProvider",
                        "defaultModelName", "allowedModels", "contextPolicy")) {
                    assertTrue(properties.containsKey(field), schemaName + " must carry " + field);
                }
                assertFalse(properties.containsKey("ownerUserId"),
                        schemaName + " must not carry the retired ownerUserId field");
                assertFalse(properties.containsKey("scope"),
                        schemaName + " no longer carries a scope field (D-174)");
            }
            Map<?, ?> list = (Map<?, ?>) schemas.get("WorkspaceAgentListResponse");
            assertInstanceOf(Map.class, list, "WorkspaceAgentListResponse is contracted");
            assertTrue(((Map<?, ?>) list.get("properties")).containsKey("agents"),
                    "the list is delivered as {agents:[...]}");
            Map<?, ?> agentProps = (Map<?, ?>) ((Map<?, ?>) schemas.get("WorkspaceAgentView")).get("properties");
            for (String field : List.of("principalId", "name", "templateId", "templateName", "createdAt",
                    "permissionsSnapshot", "hooks", "contextPolicy")) {
                assertTrue(agentProps.containsKey(field), "WorkspaceAgentView must carry " + field);
            }
            assertFalse(agentProps.containsKey("source"),
                    "WorkspaceAgentView no longer carries the tier source badge (D-174)");
            Map<?, ?> updateProps = (Map<?, ?>) ((Map<?, ?>) schemas.get("ProviderConnectionUpdateRequest"))
                    .get("properties");
            Map<?, ?> connectionProps = (Map<?, ?>) ((Map<?, ?>) schemas.get("ProviderConnection"))
                    .get("properties");
            for (String field : List.of("maxInflight", "maxQueue", "windowTokenBudget", "windowSeconds",
                    "modelLimits")) {
                assertTrue(updateProps.containsKey(field), "connection update must carry " + field);
                assertTrue(connectionProps.containsKey(field), "ProviderConnection must carry " + field);
            }
            Map<?, ?> modelLimitProps = (Map<?, ?>) ((Map<?, ?>) schemas.get("ModelLimit")).get("properties");
            for (String field : List.of("provider", "model", "maxInflight", "windowTokenBudget",
                    "windowSeconds")) {
                assertTrue(modelLimitProps.containsKey(field), "ModelLimit must carry " + field);
            }
            Map<?, ?> exhausted = (Map<?, ?>) responses.get("ResourceExhausted");
            assertInstanceOf(Map.class, exhausted, "ResourceExhausted response is contracted");
            assertTrue(((Map<?, ?>) exhausted.get("headers")).containsKey("Retry-After"),
                    "RESOURCE_EXHAUSTED carries Retry-After");
            assertTrue(String.valueOf(schemas.get("ResourceExhaustedProblem")).contains("RESOURCE_EXHAUSTED"),
                    "the 429 body names the RESOURCE_EXHAUSTED code");
            Map<?, ?> leasePost = (Map<?, ?>) ((Map<?, ?>) paths.get("/internal/v1/provider-leases/redeem")).get("post");
            assertTrue(((Map<?, ?>) leasePost.get("responses")).containsKey("429"),
                    "the lease admission path declares the 429 refusal");
            assertTrue(raw.contains("CREATE_OWN_AGENT"),
                    "PLAN-0750 M1: the contract must name the user-level create atom");
        }
    }

    @Test
    void openApiCreateAgentPrincipalDeclaresTwoDoorSemanticsNotContextPrecondition() throws Exception {
        Path contract = Path.of("..", "..", "spec", "protocol", "http", "openapi.yaml");
        String raw = Files.readString(contract);
        try (InputStream input = Files.newInputStream(contract)) {
            Map<?, ?> document = (Map<?, ?>) new Yaml().load(input);
            Map<?, ?> paths = (Map<?, ?>) document.get("paths");
            Map<?, ?> create = (Map<?, ?>) paths.get("/api/v1/agent-principals");
            assertInstanceOf(Map.class, create, "agent-principals collection is contracted");
            Map<?, ?> post = (Map<?, ?>) create.get("post");
            assertInstanceOf(Map.class, post, "create is contracted");
            Map<?, ?> createResponses = (Map<?, ?>) post.get("responses");
            assertTrue(createResponses.containsKey("201"),
                    "the create must declare 201 (authorized door outcome)");
            assertTrue(createResponses.containsKey("403"),
                    "the create must declare 403 (missing-atom refusal)");
            assertFalse(createResponses.containsKey("409"),
                    "PLAN-0750 M1 two-door contract: a contextless create is 201/403, never 409 — "
                            + "the dead WORKSPACE_CONTEXT_REQUIRED declaration must be removed, got "
                            + createResponses.keySet());
            String description = String.valueOf(post.get("description"));
            assertTrue(description.contains("user-level create") && description.contains("CREATE_OWN_AGENT"),
                    "the user-level door (no workspace context, CREATE_OWN_AGENT) must be named: "
                            + description);
            assertTrue(description.contains("workspace-tier create") && description.contains("MANAGE_WORKSPACE_AGENTS"),
                    "the workspace-tier door (explicit context, MANAGE_WORKSPACE_AGENTS) must be named: "
                            + description);
            assertTrue(description.contains("X-Workspace-Id"),
                    "G3=(b): the workspace context stays a header carrier, never a body field");
        }
    }

    @Test
    void openApiCatalogStatusVocabularyIsDerivedFromTheProducer() throws Exception {
        Map<?, ?> document = parseContract();
        Map<?, ?> schemas = (Map<?, ?>) ((Map<?, ?>) document.get("components")).get("schemas");
        Map<?, ?> scoped = (Map<?, ?>) schemas.get("ScopedProviderModelProvider");
        Map<?, ?> legacy = (Map<?, ?>) schemas.get("LegacyProviderModelProvider");
        assertInstanceOf(Map.class, scoped,
                "the scoped catalog shape must be contracted by name, not inlined");
        assertInstanceOf(Map.class, legacy,
                "the legacy catalog shape must be contracted by name, not inlined");
        Set<String> probeVocabulary = producerStatusLiterals();
        assertFalse(probeVocabulary.isEmpty(),
                "the producer vocabulary must be discoverable from CP ProviderModelDescriptorService");
        Set<String> documented = enumValuesOf(
                ((Map<?, ?>) scoped.get("properties")).get("status"));
        assertFalse(documented.isEmpty(),
                "ScopedProviderModelProvider.status must carry a readable enum (empty set would make "
                        + "every assertion below vacuously true)");
        assertTrue(probeVocabulary.containsAll(documented),
                "ScopedProviderModelProvider.status documents values the producer never emits: "
                        + minus(documented, probeVocabulary) + " (producer emits " + probeVocabulary + ")");
        Set<String> scopedDocumented = enumValuesOf(
                ((Map<?, ?>) scoped.get("properties")).get("status"));
        assertFalse(scopedDocumented.isEmpty(),
                "the scoped enum must be readable, not an empty set — an unreadable enum would make "
                        + "every vocabulary assertion below vacuously true (the task-55 failure mode)");
        for (String unreachable : List.of("unverified", "verifying", "disabled")) {
            assertFalse(scopedDocumented.contains(unreachable),
                    "task-58: '" + unreachable + "' is unreachable on the scoped catalog (the CP forwards "
                            + "only DB-READY connections), so it must not be documented: " + scopedDocumented);
        }
        for (Map.Entry<String, Map<?, ?>> shape : Map.of(
                "ScopedProviderModelProvider", scoped,
                "LegacyProviderModelProvider", legacy).entrySet()) {
            assertEquals(false, ((Map<?, ?>) shape.getValue()).get("additionalProperties"),
                    shape.getKey() + " must declare additionalProperties: false, otherwise extra keys "
                            + "(like the removed connectionStatus twin) pass silently");
        }
        assertEquals(Set.of("connectionId", "connectionKey", "providerId", "apiTypeId", "apiTypeVersion",
                        "operation", "scope", "displayName", "status", "reasonCode", "models", "verifiedAt",
                        "connectionRevision", "configRevision"),
                requiredOf(scoped), "scoped catalog required keys drifted from the producer");
        assertEquals(Set.of("status", "reasonCode", "models", "verifiedAt", "configRevision"),
                requiredOf(legacy), "legacy catalog required keys drifted from the producer");
        for (Map.Entry<String, Map<?, ?>> shape : Map.of(
                "ScopedProviderModelProvider", scoped,
                "LegacyProviderModelProvider", legacy).entrySet()) {
            Set<String> properties = ((Map<?, ?>) shape.getValue()).get("properties") instanceof Map
                    ? ((Map<?, ?>) ((Map<?, ?>) shape.getValue()).get("properties")).keySet().stream()
                            .map(String::valueOf).collect(Collectors.toSet())
                    : Set.of();
            for (String key : properties) {
                assertFalse(key.toLowerCase().contains("connectionstatus"),
                        shape.getKey() + " must not reintroduce the removed connectionStatus twin, got " + key);
            }
            assertTrue(properties.contains("status"),
                    shape.getKey() + " must name the probe result 'status', got " + properties);
        }
    }

    @Test
    void openApiRetiresSessionTierAndContractsMemberSessionPermission() throws Exception {
        Map<?, ?> document = parseContract();
        Map<?, ?> paths = (Map<?, ?>) document.get("paths");
        assertFalse(paths.containsKey("/api/v1/sessions/{sessionId}/tier"),
                "the retired whole-session tier route must not remain in the contract");
        Map<?, ?> schemas = (Map<?, ?>) ((Map<?, ?>) document.get("components")).get("schemas");
        assertFalse(schemas.containsKey("SessionTierState"), "SessionTierState is retired");
        assertFalse(schemas.containsKey("SessionTierUpdateRequest"),
                "SessionTierUpdateRequest is retired");
        Map<?, ?> atom = (Map<?, ?>) schemas.get("SessionPermissionAtom");
        assertInstanceOf(Map.class, atom, "SessionPermissionAtom is contracted");
        assertEquals(Set.of("actionClass", "resource"), requiredOf(atom));
        Map<?, ?> view = (Map<?, ?>) schemas.get("SessionParticipantView");
        assertInstanceOf(Map.class, view, "SessionParticipantView is contracted");
        assertTrue(requiredOf(view).containsAll(
                        Set.of("basePermission", "sessionPermission", "effectivePermission")),
                "the participant view carries base/session/effective permission");
        Map<?, ?> viewProperties = (Map<?, ?>) view.get("properties");
        for (String key : Set.of("basePermission", "sessionPermission", "effectivePermission")) {
            assertTrue(viewProperties.containsKey(key), key + " is projected");
        }
        Map<?, ?> update = (Map<?, ?>) schemas.get("SessionParticipantUpdateRequest");
        assertInstanceOf(Map.class, update, "SessionParticipantUpdateRequest is contracted");
        assertTrue(((Map<?, ?>) update.get("properties")).containsKey("sessionPermission"),
                "the update face accepts sessionPermission");
    }

    @Test
    void openApiGrantSourcesEnumMatchesTheGrantSourcesConstants() throws Exception {
        Map<?, ?> document = parseContract();
        Map<?, ?> components = (Map<?, ?>) document.get("components");
        Map<?, ?> schemas = (Map<?, ?>) components.get("schemas");
        Map<?, ?> view = (Map<?, ?>) schemas.get("EffectiveCapView");
        assertInstanceOf(Map.class, view, "EffectiveCapView must be contracted");
        Map<?, ?> properties = (Map<?, ?>) view.get("properties");
        Map<?, ?> provenance = (Map<?, ?>) properties.get("provenance");
        assertInstanceOf(Map.class, provenance);
        Map<?, ?> provenanceProperties = (Map<?, ?>) provenance.get("properties");
        assertTrue(provenanceProperties.containsKey("grantSources"),
                "task-87: provenance 必须声明 grantSources");
        assertTrue(requiredOf(provenance).contains("grantSources"),
                "grantSources 在 required 里 —— 缺键读成「无标签面」和「暂无标签」是两回事");
        Map<?, ?> grantSources = (Map<?, ?>) provenanceProperties.get("grantSources");
        Map<?, ?> additional = (Map<?, ?>) grantSources.get("additionalProperties");
        assertInstanceOf(Map.class, additional, "grantSources 必须声明 additionalProperties（map 形状）");
        List<?> contractedValues = (List<?>) additional.get("enum");
        assertInstanceOf(List.class, contractedValues, "additionalProperties 必须带 enum 词表");
        Set<String> contracted = new LinkedHashSet<>();
        contractedValues.forEach(value -> contracted.add(String.valueOf(value)));
        Set<String> constants = new LinkedHashSet<>(GrantSources.PROVENANCE_SOURCES);
        constants.add(GrantSources.UNKNOWN);
        assertEquals(constants, contracted,
                "契约枚举必须恰好等于 GrantSources 常量（双向：任一侧多/少一个都红）");
        for (String arrayField : List.of("principalGrantIds", "bindingGrantIds")) {
            Map<?, ?> field = (Map<?, ?>) provenanceProperties.get(arrayField);
            assertInstanceOf(Map.class, field, arrayField + " must stay declared");
            assertEquals("array", field.get("type"), arrayField + " 形状不得被 task-87 改动");
            Map<?, ?> items = (Map<?, ?>) field.get("items");
            assertEquals("string", items.get("type"));
            assertEquals("uuid", items.get("format"));
        }
    }
}
