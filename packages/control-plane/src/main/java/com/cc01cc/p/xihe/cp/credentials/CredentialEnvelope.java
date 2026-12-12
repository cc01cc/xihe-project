package com.cc01cc.p.xihe.cp.credentials;

import com.cc01cc.p.xihe.cp.crypto.EnvelopeEncryptionService;
import com.cc01cc.p.xihe.cp.credentials.entity.Credential;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

@Component
public class CredentialEnvelope {
    private final EnvelopeEncryptionService encryption;
    public CredentialEnvelope(
            @Qualifier("credentialEncryption") EnvelopeEncryptionService encryption) {
        this.encryption = encryption;
    }
    public String encryptV2(Credential row, String plaintext) {
        row.setAadVersion(Credential.AAD_VERSION_V2);
        return encrypt(row, plaintext);
    }
    public String encryptV2(String credentialId, String ownerType, String ownerId, String kind,
            int revision, String keyVersion, String plaintext) {
        return encryption.encrypt(plaintext,
                CredentialAad.formatV2(credentialId, ownerType, ownerId, kind, revision, keyVersion));
    }
    public String encrypt(Credential row, String plaintext) {
        return encryption.encrypt(plaintext, aad(row));
    }
    public String decrypt(Credential row) {
        if (row == null) {
            throw new IllegalArgumentException("credential row is required");
        }
        return encryption.decrypt(row.getSecretCiphertext(), aad(row));
    }
    static String aad(Credential row) {
        if (row == null) {
            throw new IllegalArgumentException("credential row is required");
        }
        short version = row.getAadVersion();
        if (version == Credential.AAD_VERSION_V2) {
            return CredentialAad.formatV2(row.getId().toString(), row.getOwnerType(), row.getOwnerId(),
                    row.getKind(), row.getRevision(), row.getKeyVersion());
        }
        throw new IllegalArgumentException("Unsupported credential AAD version: " + version);
    }
}
