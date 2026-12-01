package com.cc01cc.p.xihe.cp.webhook;

import com.cc01cc.p.xihe.cp.crypto.EnvelopeEncryptionService;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebhookCryptoTest {

    private static final byte[] KEY = new byte[32];

    static {
        for (int index = 0; index < KEY.length; index++) {
            KEY[index] = (byte) index;
        }
    }

    private final WebhookCrypto crypto = new WebhookCrypto(
            new EnvelopeEncryptionService(Map.of("v1", KEY), "v1"));
    private final WebhookHmacVerifier verifier = new WebhookHmacVerifier();

    @Test
    void signatureCoversTimestampNonceAndRawBytes() throws Exception {
        String secret = crypto.newSecret();
        String timestamp = "1764547200";
        String nonce = "nonce-1";
        byte[] body = "{\"hello\":\"世界\"}".getBytes(StandardCharsets.UTF_8);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = bytesToHex(mac.doFinal(
                WebhookCrypto.signatureMaterial(timestamp, nonce, body)));

        assertTrue(verifier.matches(secret, timestamp, nonce, body, signature));
        assertFalse(verifier.matches(secret, timestamp, nonce, body, "sha256=" + signature + "00"));
        assertFalse(verifier.matches("wrong", timestamp, nonce, body, signature));
        assertFalse(verifier.matches(secret, timestamp, "nonce-2", body, signature));
        assertFalse(verifier.matches(secret, "1764547201", nonce, body, signature));
    }

    @Test
    void envelopeRoundTripsAndIsBoundToTheEndpoint() {
        String secret = crypto.newSecret();
        UUID endpoint = UUID.randomUUID();
        String encrypted = crypto.encrypt(endpoint.toString(), secret);

        assertEquals(secret, crypto.decrypt(endpoint.toString(), encrypted));
        assertNotEquals(secret, encrypted);
        assertTrue(encrypted.startsWith(crypto.keyVersion() + ":"));
        assertEquals(43, secret.length(), "32 random bytes in unpadded base64url");

        String otherEndpoint = UUID.randomUUID().toString();
        assertFalse(otherEndpoint.equals(endpoint.toString()));
        try {
            crypto.decrypt(otherEndpoint, encrypted);
            throw new AssertionError("associated data must bind the ciphertext to the endpoint");
        } catch (IllegalArgumentException expected) {
            // expected: different AAD cannot decrypt
        }
    }

    @Test
    void sha256IsLowercaseHexOfExactBytes() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                WebhookCrypto.sha256Hex("abc".getBytes(StandardCharsets.UTF_8)));
        assertEquals(64, WebhookCrypto.sha256Hex(new byte[0]).length());
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder hex = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            hex.append(String.format("%02x", value & 0xff));
        }
        return hex.toString();
    }
}
