package com.cc01cc.p.xihe.cp.webhook;

import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;

/** Constant-time HMAC check over the exact raw bytes; no body re-serialization is involved. */
@Component
public class WebhookHmacVerifier {

    private static final String ALGORITHM = "HmacSHA256";

    public boolean matches(String secret, String timestamp, String nonce, byte[] rawBody,
                           String signatureHex) {
        if (secret == null || secret.isBlank() || signatureHex == null
                || signatureHex.isBlank()) {
            return false;
        }
        String normalized = signatureHex.trim();
        if (normalized.startsWith("sha256=")) {
            normalized = normalized.substring("sha256=".length());
        }
        if (normalized.length() != 64) {
            return false;
        }
        byte[] provided;
        try {
            provided = new byte[normalized.length() / 2];
            for (int index = 0; index < provided.length; index++) {
                provided[index] = (byte) Integer.parseInt(
                        normalized.substring(index * 2, index * 2 + 2), 16);
            }
        } catch (NumberFormatException invalidHex) {
            return false;
        }
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), ALGORITHM));
            byte[] expected = mac.doFinal(
                    WebhookCrypto.signatureMaterial(timestamp, nonce, rawBody));
            return MessageDigest.isEqual(expected, provided);
        } catch (GeneralSecurityException unavailable) {
            throw new IllegalStateException("HMAC-SHA256 is unavailable", unavailable);
        }
    }
}
