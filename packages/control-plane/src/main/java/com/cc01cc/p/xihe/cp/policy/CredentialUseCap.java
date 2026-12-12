package com.cc01cc.p.xihe.cp.policy;

import tools.jackson.databind.JsonNode;

public final class CredentialUseCap {
    private CredentialUseCap() {
    }
    public static boolean grants(JsonNode cap, String credentialId) {
        if (cap == null || credentialId == null || credentialId.isBlank() || !cap.isArray()) {
            return false;
        }
        String resource = ToolFaceRegistry.CREDENTIAL_RESOURCE_PREFIX + credentialId;
        for (JsonNode atom : cap) {
            if (atom == null || !atom.isObject()) {
                continue;
            }
            String actionClass = atom.path("actionClass").asText(null);
            if (!ToolFaceRegistry.ACTION_CREDENTIAL_USE.equals(AtomNames.bare(actionClass))) {
                continue;
            }
            String ceiling = atom.hasNonNull("resource")
                    ? atom.get("resource").asText()
                    : null;
            if (ToolFaceRegistry.isConcreteCredentialResource(ceiling)
                    && ceiling.equals(resource)) {
                return true;
            }
        }
        return false;
    }
}
