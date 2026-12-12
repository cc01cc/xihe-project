package com.cc01cc.p.xihe.cp.credentials;

import java.util.UUID;

public class CredentialConcurrentModificationException extends RuntimeException {
    private final UUID credentialId;
    public CredentialConcurrentModificationException(UUID credentialId) {
        super("Credential was modified concurrently: " + credentialId);
        this.credentialId = credentialId;
    }
    public UUID getCredentialId() {
        return credentialId;
    }
}
