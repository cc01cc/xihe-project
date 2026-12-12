package com.cc01cc.p.xihe.cp.policy;

import java.util.List;
import java.util.Objects;

public record PolicyRequest(
        String tool,
        List<String> actionClasses,
        List<String> resources,
        ToolShape shape,
        String userId,
        String workspaceId,
        String sessionId,
        String responderPrincipalId,
        String responderParticipantId) {
    public PolicyRequest {
        Objects.requireNonNull(tool, "tool");
        actionClasses = List.copyOf(actionClasses == null || actionClasses.isEmpty()
                ? List.of(PolicyLayer.UNCLASSIFIED_ACTION)
                : actionClasses);
        resources = List.copyOf(resources == null ? List.of("*") : resources);
        if (actionClasses.stream().anyMatch(ToolFaceRegistry::isCredentialActionClass)) {
            for (String resource : resources) {
                if (!ToolFaceRegistry.isConcreteCredentialResource(resource)) {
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
