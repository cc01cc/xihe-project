package com.cc01cc.p.xihe.cp.event;

import java.util.UUID;

/**
 * PLAN-0660 T5.4/T5.5 — the narrow seam the notification domain uses to reach a **user's** channel.
 *
 * <p>Deliberately a port, following {@code CompactionNoticePort}: the wake/dispatch code may only say
 * "this participant was notified" / "this question changed state" and knows nothing about SSE
 * plumbing. Implementations are fire-and-forget — a delivery failure is logged there and never thrown
 * back into the dispatch path (a push is a hint, not a fact; the durable record is the fact).</p>
 *
 * <p>The payloads are frozen by {@code spec/session/user-channel.md} §4: hints carry **no counts, no
 * body text** — only identifiers the UI reloads from.</p>
 */
public interface UserChannelPort {

    /** Hint: {@code participant_notified} — {@code {sessionId, participantId}} only. */
    void participantNotified(String userId, String sessionId, String participantId);

    /** Hint: {@code user_question} — {@code {questionId, sessionId, state}} only. */
    void questionChanged(String userId, String questionId, String sessionId, String state);

    /**
     * Hint: {@code announcement_changed} — {@code {announcementId, channelId, state}} only.
     *
     * <p>Announcement bodies, mention lists and read state stay behind the announcement projection;
     * this method is only the invalidation signal for the message center.</p>
     */
    void announcementChanged(String userId, String announcementId, String channelId, String state);

    /**
     * Hint: {@code security_notice_created} — {@code {notificationId}} only.
     *
     * <p>The durable security notice (and the user inbox projection) stays the source of truth.
     * This carries no reason, resource text, secret or actor identity.</p>
     */
    default void securityNoticeCreated(String userId, UUID notificationId) {
    }
}
