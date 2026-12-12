package com.cc01cc.p.xihe.cp.credentials;

import com.cc01cc.p.xihe.cp.credentials.entity.Credential;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;

public final class CredentialFingerprint {
    public static final String VERSION_HMAC_SHA256_V1 = Credential.FINGERPRINT_VERSION_HMAC_SHA256_V1;
    public static final String VERSION_SHA256_LEGACY = Credential.FINGERPRINT_VERSION_SHA256;
    private static final String ALGORITHM = "HmacSHA256";
    private static final int KEY_BYTES = 32;
    private final SecretKeySpec key;
    public CredentialFingerprint(byte[] fingerprintKey) {
        if (fingerprintKey == null || fingerprintKey.length != KEY_BYTES) {
            throw new IllegalArgumentException("credential fingerprint key must be exactly 32 bytes");
        }
        this.key = new SecretKeySpec(fingerprintKey.clone(), ALGORITHM);
    }
    public String fingerprint(String canonical) {
        if (canonical == null) {
            throw new IllegalArgumentException("canonical credential secret is required");
        }
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(key);
            return HexFormat.of().formatHex(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Unable to compute the credential fingerprint", e);
        }
    }
}
