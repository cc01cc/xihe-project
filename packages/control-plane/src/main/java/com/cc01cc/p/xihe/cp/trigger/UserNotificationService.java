package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

@Service
public class UserNotificationService {

    private final HumanNotificationStore store;

    public UserNotificationService(HumanNotificationStore store) {
        this.store = store;
    }

    @Transactional(readOnly = true)
    public Page list(UUID recipientUserId, int requestedLimit, boolean unreadOnly, String rawCursor) {
        int limit = requestedLimit;
        if (limit < 1 || limit > 100) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "limit must be between 1 and 100");
        }
        HumanNotificationStore.SecurityAccessCursor cursor =
                rawCursor == null || rawCursor.isBlank() ? null : decodeCursor(rawCursor);
        List<HumanNotificationStore.SecurityAccessRow> window =
                store.securityAccessPage(recipientUserId, unreadOnly, cursor, limit + 1);
        boolean hasMore = window.size() > limit;
        List<Item> items = window.stream().limit(limit)
                .map(UserNotificationService::toItem)
                .toList();
        String nextCursor = hasMore && !items.isEmpty()
                ? encodeCursor(items.getLast().accessedAt(), items.getLast().id())
                : null;
        return new Page(items, store.unreadSecurityAccessCount(recipientUserId), nextCursor);
    }

    private static Item toItem(HumanNotificationStore.SecurityAccessRow row) {
        return new Item(row.id(), row.notificationType(), row.actorUserId(), row.agentPrincipalId(),
                row.resourceType(), row.resourceId(), row.reason(), "allowed", row.accessedAt(),
                row.readAt());
    }

    @Transactional
    public void markRead(UUID notificationId, UUID recipientUserId) {
        if (!store.markSecurityAccessRead(notificationId, recipientUserId)) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "NOTIFICATION_NOT_FOUND",
                    "Notification not found");
        }
    }

    private static String encodeCursor(Instant accessedAt, UUID id) {
        String raw = accessedAt + "|" + id;
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static HumanNotificationStore.SecurityAccessCursor decodeCursor(String rawCursor) {
        try {
            String raw = new String(Base64.getUrlDecoder().decode(rawCursor), StandardCharsets.UTF_8);
            int separator = raw.lastIndexOf('|');
            if (separator <= 0 || separator == raw.length() - 1) {
                throw new IllegalArgumentException("Invalid cursor shape");
            }
            return new HumanNotificationStore.SecurityAccessCursor(
                    Instant.parse(raw.substring(0, separator)),
                    UUID.fromString(raw.substring(separator + 1)));
        } catch (RuntimeException invalid) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_CURSOR",
                    "cursor must be returned by this endpoint");
        }
    }

    public record Item(UUID id, String notificationType, UUID actorUserId, UUID agentPrincipalId,
                       String resourceType, String resourceId, String reason, String result,
                       Instant accessedAt, Instant readAt) {
    }

    public record Page(List<Item> items, int unreadCount, String nextCursor) {
    }
}
