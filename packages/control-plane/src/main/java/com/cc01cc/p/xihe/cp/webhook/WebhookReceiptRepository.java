package com.cc01cc.p.xihe.cp.webhook;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Repository
public class WebhookReceiptRepository {
    public enum ReceiptKind {
        INSERTED,
        DUPLICATE_EVENT,
        REPLAYED_NONCE
    }
    public record ReceiptResult(ReceiptKind kind, UUID eventId) {
    }
    private final JdbcTemplate jdbc;
    public WebhookReceiptRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }
    public boolean nonceExists(UUID endpointId, String nonce) {
        return jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM webhook_receipts
                               WHERE endpoint_id = ? AND nonce = ?)
                """, Boolean.class, endpointId, nonce);
    }
    public UUID eventIdForExternal(UUID endpointId, String externalEventId) {
        List<UUID> rows = jdbc.query("""
                SELECT event_id FROM webhook_receipts
                WHERE endpoint_id = ? AND external_event_id = ?
                """, (rs, rowNum) -> rs.getObject("event_id", UUID.class),
                endpointId, externalEventId);
        return rows.stream().findFirst().orElse(null);
    }
    public void insert(UUID receiptId, UUID endpointId, UUID eventId, String nonce,
                       String externalEventId, long requestTimestamp, String bodySha256,
                       Instant receivedAt) {
        jdbc.update("""
                INSERT INTO webhook_receipts (
                    id, endpoint_id, event_id, nonce, external_event_id, request_timestamp,
                    body_sha256, received_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, receiptId, endpointId, eventId, nonce, externalEventId, requestTimestamp,
                bodySha256, Timestamp.from(receivedAt));
    }
    public ReceiptResult insertOrGet(UUID receiptId, UUID endpointId, UUID eventId, String nonce,
                                     String externalEventId, long requestTimestamp,
                                     String bodySha256, Instant receivedAt) {
        List<UUID> inserted = jdbc.query("""
                INSERT INTO webhook_receipts (
                    id, endpoint_id, event_id, nonce, external_event_id, request_timestamp,
                    body_sha256, received_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT DO NOTHING
                RETURNING id
                """, (rs, rowNum) -> rs.getObject("id", UUID.class),
                receiptId, endpointId, eventId, nonce, externalEventId, requestTimestamp,
                bodySha256, Timestamp.from(receivedAt));
        if (!inserted.isEmpty()) {
            return new ReceiptResult(ReceiptKind.INSERTED, eventId);
        }
        UUID winner = eventIdForExternal(endpointId, externalEventId);
        if (winner != null) {
            return new ReceiptResult(ReceiptKind.DUPLICATE_EVENT, winner);
        }
        if (nonceExists(endpointId, nonce)) {
            return new ReceiptResult(ReceiptKind.REPLAYED_NONCE, null);
        }
        throw new IllegalStateException("webhook receipt insert conflicted without a known identity");
    }
}
