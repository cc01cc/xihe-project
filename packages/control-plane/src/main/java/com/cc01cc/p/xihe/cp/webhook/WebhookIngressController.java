package com.cc01cc.p.xihe.cp.webhook;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/**
 * Public machine ingress. Authentication is the endpoint's HMAC secret, never a user JWT.
 *
 * <p>The whole body is read as bytes so signature verification covers exactly what the sender
 * signed. A {@code Content-Length} larger than 128 KiB is refused before the converter runs;
 * chunked bodies are also checked after conversion, so both paths answer 413.</p>
 */
@RestController
@RequestMapping("/api/v1/webhooks")
public class WebhookIngressController {

    private final WebhookIngressService ingress;
    private final int maxBodyBytes;

    public WebhookIngressController(
            WebhookIngressService ingress,
            @Value("${cp.trigger.webhook-max-body-bytes:131072}") int maxBodyBytes) {
        this.ingress = ingress;
        this.maxBodyBytes = maxBodyBytes;
    }

    @PostMapping("/{endpointId}")
    public ResponseEntity<?> receive(
            @PathVariable String endpointId,
            @RequestHeader(name = "X-XH-Webhook-Timestamp", required = false) String timestamp,
            @RequestHeader(name = "X-XH-Webhook-Nonce", required = false) String nonce,
            @RequestHeader(name = "X-XH-Webhook-Event-Id", required = false) String eventId,
            @RequestHeader(name = "X-XH-Webhook-Signature", required = false) String signature,
            @RequestHeader(name = "Content-Type", required = false) String contentType,
            @RequestBody(required = false) byte[] rawBody,
            HttpServletRequest request) {
        long declaredLength = request.getContentLengthLong();
        if (declaredLength > maxBodyBytes) {
            return problem(new CpApiException(HttpStatus.PAYLOAD_TOO_LARGE,
                    "WEBHOOK_BODY_TOO_LARGE", "Webhook body exceeds 128 KiB"));
        }
        byte[] body = rawBody == null ? new byte[0] : rawBody;
        if (body.length > maxBodyBytes) {
            return problem(new CpApiException(HttpStatus.PAYLOAD_TOO_LARGE,
                    "WEBHOOK_BODY_TOO_LARGE", "Webhook body exceeds 128 KiB"));
        }
        try {
            WebhookIngressService.IngressResult result = ingress.accept(
                    uuid(endpointId), timestamp, nonce, eventId, signature,
                    canonicalContentType(request.getContentType(), contentType), body);
            return ResponseEntity.status(HttpStatus.ACCEPTED)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of(
                            "eventId", result.eventId().toString(),
                            "endpointId", result.endpointId().toString(),
                            "duplicate", result.duplicate()));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    private static UUID uuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (RuntimeException invalid) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "WEBHOOK_ENDPOINT_NOT_FOUND",
                    "Webhook endpoint not found");
        }
    }

    /**
     * The header annotation and {@code HttpServletRequest} disagree for a body sent without a
     * Content-Type ({@code null} vs {@code application/octet-stream}), so the raw request is
     * authoritative. The wire contract stores the exact declared type when one exists.
     */
    private static String canonicalContentType(String sent, String fallback) {
        if (sent != null && !sent.isBlank()) {
            return sent;
        }
        return fallback == null || fallback.isBlank()
                ? "application/octet-stream"
                : fallback;
    }

    private static ResponseEntity<Map<String, Object>> problem(CpApiException error) {
        return ProblemDetailsHandler.problemResponse(error.getStatus(), error.getCode(),
                error.getMessage());
    }
}
