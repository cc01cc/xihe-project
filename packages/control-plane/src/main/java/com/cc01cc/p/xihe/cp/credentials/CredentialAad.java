package com.cc01cc.p.xihe.cp.credentials;

import com.cc01cc.p.xihe.cp.credentials.entity.Credential;

public final class CredentialAad {
    public static final String V2_PREFIX = "v2";
    private CredentialAad() {}
    public static String formatV1(String credentialId, String ownerType, String ownerId) {
        return credentialId + "|" + ownerType + "|" + ownerId;
    }
    public static String formatV2(String credentialId, String ownerType, String ownerId,
            String kind, int revision, String keyVersion) {
        if (revision < 1) {
            throw new IllegalArgumentException("revision must be >= 1 for the v2 credential AAD");
        }
        return V2_PREFIX + "|" + requirePart(credentialId, "credentialId")
                + "|" + requirePart(ownerType, "ownerType")
                + "|" + ownerPart(ownerType, ownerId)
                + "|" + requirePart(kind, "kind")
                + "|" + revision
                + "|" + requirePart(keyVersion, "keyVersion");
    }
    private static String ownerPart(String ownerType, String ownerId) {
        if (Credential.OWNER_INSTANCE.equalsIgnoreCase(ownerType == null ? null : ownerType.trim())) {
            if (ownerId != null && !ownerId.isBlank()) {
                throw new IllegalArgumentException(
                        "ownerId must be empty for an INSTANCE credential AAD");
            }
            return "";
        }
        return requirePart(ownerId, "ownerId");
    }
    private static String requirePart(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required for the v2 credential AAD");
        }
        if (value.indexOf('|') >= 0) {
            throw new IllegalArgumentException(field + " must not contain the AAD separator '|'");
        }
        return value;
    }
}
