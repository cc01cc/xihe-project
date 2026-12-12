package com.cc01cc.p.xihe.cp.credentials;

import java.util.UUID;

public class CredentialNotFoundException extends RuntimeException {
    private final UUID credentialId;
    public CredentialNotFoundException(UUID credentialId) {
        super("Credential not found: " + credentialId);
        this.credentialId = credentialId;
    }
    public UUID getCredentialId() {
        return credentialId;
    }
}
