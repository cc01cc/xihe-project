package com.cc01cc.p.xihe.cp.policy;

import java.util.List;
import java.util.Objects;

/**
 * One authorization request. See {@code spec/approval.md} for the approval model.
 *
 * <p>{@code actionClasses} carries every domain the call touches (e.g. a move touches delete and
 * write); multi-domain verdicts combine as "any DENY wins, else any ASK, else ALLOW"
 * (the combining rule of the request contract).</p>
 */
public record PolicyRequest(
        String tool,
        List<String> actionClasses,
        List<String> resources,
        ToolShape shape,
        String userId,
        String workspaceId,
        String sessionId,
        // The principal that actually answers this Run. Null for user-only paths; a
        // tool call must carry it so authorization follows the responder, never the default TO.
        String responderPrincipalId,
        String responderParticipantId) {

    public PolicyRequest {
        Objects.requireNonNull(tool, "tool");
        actionClasses = List.copyOf(actionClasses == null || actionClasses.isEmpty()
                ? List.of(PolicyLayer.UNCLASSIFIED_ACTION)
                : actionClasses);
        resources = List.copyOf(resources == null ? List.of("*") : resources);
        // Credential evaluation requests must carry a concrete
        // credential:<uuid> resource; `credential:*` and bare `*` fail fast (fail-closed).
        if (actionClasses.stream().anyMatch(ToolFaceRegistry::isCredentialActionClass)) {
            for (String resource : resources) {
                if (!ToolFaceRegistry.isConcreteCredentialResource(resource)) {
                    // An MCP gateway call adds `mcp:<serverId>` to the same list as the
                    // concrete credential. Other registered namespaces are identities, not a
                    // credential wildcard, so they do not weaken the concrete-uuid rule.
                    String namespace = ResourceNamespaces.namespaceOf(resource);
                    if (namespace != null
                            && !ResourceNamespaces.CREDENTIAL.equals(namespace)
                            && ResourceNamespaces.matcherOf(resource) != null) {
                        continue;
                    }
                    throw new IllegalArgumentException(
                            "credential requests must carry a concrete credential:<uuid> resource: " + resource);
                }
            }
        }
        shape = shape == null ? ToolShape.OPAQUE : shape;
    }
}
