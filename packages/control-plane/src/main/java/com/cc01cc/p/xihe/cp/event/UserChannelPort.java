package com.cc01cc.p.xihe.cp.event;

import java.util.UUID;

public interface UserChannelPort {
    void participantNotified(String userId, String sessionId, String participantId);
    void questionChanged(String userId, String questionId, String sessionId, String state);
    void announcementChanged(String userId, String announcementId, String channelId, String state);
    default void securityNoticeCreated(String userId, UUID notificationId) {
    }
}
