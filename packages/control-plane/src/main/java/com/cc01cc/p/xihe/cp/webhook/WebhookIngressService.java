package com.cc01cc.p.xihe.cp.webhook;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.trigger.TriggerEventPublisher;
import com.cc01cc.p.xihe.cp.trigger.TriggerRecords;
import com.cc01cc.p.xihe.cp.trigger.TriggerTypes;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.UUID;

/**
 * Public webhook ingress: authenticate, dedupe, and register one immutable fact.
 *
 * <p>This service deliberately has no domain-start dependency. It only looks up the endpoint,
 * verifies the signature, applies the request budget, and writes {@code webhook_receipts} +
 * {@code trigger_events} in one transaction. The automation delivery worker owns any fixed Action.
 */
@Service
public class WebhookIngressService {

    public static final int MAX_BODY_BYTES = 128 * 1024;
    private static final Logger LOG = LoggerFactory.getLogger(WebhookIngressService.class);
    private static final long MAX_TIMESTAMP_SKEW_SECONDS = 300L;
    static final int MAX_NONCE_LENGTH = 128;
    // event_key is webhook.received:<subscription UUID>:<externalEventId> in trigger_events
    // VARCHAR(200). The fixed parts are 17 + 36 + 1 = 54 characters, so the external id may be
    // at most 146. The database receipt column is wider (200) on purpose: validation belongs here,
    // where a bad header can still be refused before the insert.
    static final int MAX_EVENT_ID_LENGTH = 146;
    private static final int MAX_CONTENT_TYPE_LENGTH = 256;

    public record IngressResult(UUID eventId, UUID endpointId, boolean duplicate) {
    }

    private final WebhookEndpointRepository endpoints;
    private final WebhookReceiptRepository receipts;
    private final WebhookCrypto crypto;
    private final WebhookHmacVerifier verifier;
    private final WebhookRateLimiter rateLimiter;
    private final TriggerEventPublisher events;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    @Autowired
    public WebhookIngressService(WebhookEndpointRepository endpoints,
                                 WebhookReceiptRepository receipts,
                                 WebhookCrypto crypto,
                                 WebhookHmacVerifier verifier,
                                 WebhookRateLimiter rateLimiter,
                                 TriggerEventPublisher events,
                                 ObjectMapper objectMapper) {
        this(endpoints, receipts, crypto, verifier, rateLimiter, events, objectMapper,
                Clock.systemUTC());
    }

    public WebhookIngressService(WebhookEndpointRepository endpoints,
                                 WebhookReceiptRepository receipts,
                                 WebhookCrypto crypto,
                                 WebhookHmacVerifier verifier,
                                 WebhookRateLimiter rateLimiter,
                                 TriggerEventPublisher events,
                                 ObjectMapper objectMapper,
                                 Clock clock) {
        this.endpoints = endpoints;
        this.receipts = receipts;
        this.crypto = crypto;
        this.verifier = verifier;
        this.rateLimiter = rateLimiter;
        this.events = events;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    @Transactional
    public IngressResult accept(UUID endpointId, String timestampHeader, String nonce,
                                String eventId, String signature, String contentType,
                                byte[] rawBody) {
        if (rawBody != null && rawBody.length > MAX_BODY_BYTES) {
            throw problem(HttpStatus.PAYLOAD_TOO_LARGE, "WEBHOOK_BODY_TOO_LARGE",
                    "Webhook body exceeds 128 KiB");
        }
        WebhookRecords.Endpoint endpoint = endpoints.findEnabled(endpointId)
                .orElseThrow(() -> problem(HttpStatus.NOT_FOUND,
                        "WEBHOOK_ENDPOINT_NOT_FOUND", "Webhook endpoint not found"));
        if (!rateLimiter.tryAcquire(endpoint.workspaceId())) {
            throw problem(HttpStatus.TOO_MANY_REQUESTS, "WEBHOOK_RATE_LIMITED",
                    "Webhook rate limit exceeded for this workspace");
        }
        long requestTimestamp = requireTimestamp(timestampHeader);
        String safeNonce = requireHeader(nonce, "X-XH-Webhook-Nonce", MAX_NONCE_LENGTH);
        String safeEventId = requireHeader(eventId, "X-XH-Webhook-Event-Id",
                MAX_EVENT_ID_LENGTH);
        String safeContentType = contentType == null || contentType.isBlank()
                ? "application/octet-stream"
                : contentType.trim();
        if (safeContentType.length() > MAX_CONTENT_TYPE_LENGTH) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Content-Type is too long");
        }

        String secret = crypto.decrypt(endpointId.toString(), endpoint.secretCiphertext());
        if (!verifier.matches(secret, timestampHeader.trim(), safeNonce, rawBody, signature)) {
            throw problem(HttpStatus.UNAUTHORIZED, "WEBHOOK_SIGNATURE_INVALID",
                    "Webhook signature is invalid");
        }

        Instant receivedAt = clock.instant();
        String bodySha256 = WebhookCrypto.sha256Hex(rawBody);
        // Log only identity and size: the external body is opaque and must not reach logs.
        LOG.info("[TRIGGER] event=webhook_received endpoint={} eventId={} bytes={}",
                endpointId, safeEventId, rawBody.length);
        ObjectNode payload = objectMapper.createObjectNode()
                .put("externalEventId", safeEventId)
                .put("receivedAt", receivedAt.toString())
                .put("contentType", safeContentType)
                .put("bodySha256", bodySha256)
                .put("body", new String(rawBody, java.nio.charset.StandardCharsets.UTF_8));
        TriggerRecords.EventDraft draft = new TriggerRecords.EventDraft(
                "webhook.received:" + endpoint.subscriptionId() + ":" + safeEventId,
                TriggerTypes.EventType.WEBHOOK_RECEIVED,
                endpoint.workspaceId(),
                TriggerTypes.SourceKind.WEBHOOK,
                safeEventId,
                TriggerTypes.ActorKind.SYSTEM,
                "webhook:" + endpointId,
                "webhook_endpoint",
                endpointId.toString(),
                null,
                TriggerTypes.Visibility.WORKSPACE,
                receivedAt,
                payload,
                null,
                null,
                null,
                0);
        UUID existing = receipts.eventIdForExternal(endpointId, safeEventId);
        if (existing != null) {
            LOG.debug("[TRIGGER] event=webhook_duplicate eventId={}", safeEventId);
            return new IngressResult(existing, endpointId, true);
        }
        if (receipts.nonceExists(endpointId, safeNonce)) {
            throw problem(HttpStatus.CONFLICT, "WEBHOOK_REPLAYED",
                    "Webhook nonce has already been used");
        }
        UUID event = events.publish(draft);
        WebhookReceiptRepository.ReceiptResult receipt = receipts.insertOrGet(
                UUID.randomUUID(), endpointId, event, safeNonce, safeEventId,
                requestTimestamp, bodySha256, receivedAt);
        if (receipt.kind() == WebhookReceiptRepository.ReceiptKind.DUPLICATE_EVENT) {
            return new IngressResult(receipt.eventId(), endpointId, true);
        }
        if (receipt.kind() == WebhookReceiptRepository.ReceiptKind.REPLAYED_NONCE) {
            throw problem(HttpStatus.CONFLICT, "WEBHOOK_REPLAYED",
                    "Webhook nonce has already been used");
        }
        return new IngressResult(event, endpointId, false);
    }

    private long requireTimestamp(String header) {
        if (header == null || header.isBlank()) {
            throw problem(HttpStatus.UNAUTHORIZED, "WEBHOOK_TIMESTAMP_INVALID",
                    "X-XH-Webhook-Timestamp is required");
        }
        long value;
        try {
            value = Long.parseLong(header.trim());
        } catch (NumberFormatException invalid) {
            try {
                value = Instant.parse(header.trim()).getEpochSecond();
            } catch (DateTimeParseException alsoInvalid) {
                throw problem(HttpStatus.UNAUTHORIZED, "WEBHOOK_TIMESTAMP_INVALID",
                        "X-XH-Webhook-Timestamp must be epoch seconds or an ISO instant");
            }
        }
        long now = clock.instant().getEpochSecond();
        if (value < now - MAX_TIMESTAMP_SKEW_SECONDS
                || value > now + MAX_TIMESTAMP_SKEW_SECONDS) {
            throw problem(HttpStatus.UNAUTHORIZED, "WEBHOOK_TIMESTAMP_EXPIRED",
                    "Webhook timestamp is outside the 300 second window");
        }
        return value;
    }

    private static String requireHeader(String value, String name, int maxLength) {
        if (value == null || value.isBlank() || value.length() > maxLength) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    name + " is required and must be at most " + maxLength + " characters");
        }
        return value;
    }

    private static CpApiException problem(HttpStatus status, String code, String detail) {
        return new CpApiException(status, code, detail);
    }
}
