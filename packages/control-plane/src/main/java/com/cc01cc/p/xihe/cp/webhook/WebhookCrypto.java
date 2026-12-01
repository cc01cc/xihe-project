package com.cc01cc.p.xihe.cp.webhook;

import com.cc01cc.p.xihe.cp.crypto.EnvelopeEncryptionService;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Webhook signing/encryption adapter over the existing credential envelope primitive.
 *
 * <p>The webhook secret is a 32-byte random value. It is stored only as the same AES-GCM envelope
 * used by the credential domain; the association includes the endpoint id so one ciphertext cannot
 * be transplanted to another endpoint. No second cryptography implementation is introduced.</p>
 */
@Component
public class WebhookCrypto {

    private static final int SECRET_BYTES = 32;

    private final EnvelopeEncryptionService encryption;
    private final SecureRandom random = new SecureRandom();

    public WebhookCrypto(
            @Qualifier("credentialEncryption") EnvelopeEncryptionService encryption) {
        this.encryption = encryption;
    }

    public String newSecret() {
        byte[] secret = new byte[SECRET_BYTES];
        random.nextBytes(secret);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
    }

    public String encrypt(String endpointId, String secret) {
        return encryption.encrypt(secret, associatedData(endpointId));
    }

    public String decrypt(String endpointId, String ciphertext) {
        return encryption.decrypt(ciphertext, associatedData(endpointId));
    }

    public String keyVersion() {
        return encryption.currentVersion();
    }

    /** HMAC-SHA256 over {@code timestamp + "." + nonce + "." + rawBody}. */
    public static byte[] signatureMaterial(String timestamp, String nonce, byte[] rawBody) {
        String prefix = timestamp + "." + nonce + ".";
        return concat(prefix.getBytes(StandardCharsets.UTF_8), rawBody);
    }

    private static byte[] concat(byte[] left, byte[] right) {
        byte[] joined = new byte[left.length + right.length];
        System.arraycopy(left, 0, joined, 0, left.length);
        System.arraycopy(right, 0, joined, left.length, right.length);
        return joined;
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                hex.append(String.format("%02x", value & 0xff));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable", unavailable);
        }
    }

    private static String associatedData(String endpointId) {
        return "webhook:" + endpointId;
    }
}
