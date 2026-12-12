package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

public interface TriggerNotificationHintPort {
    void publish(TriggerRecords.NotificationHint hint);
    @Component
    final class SpringEventPublisher implements TriggerNotificationHintPort {
        private final ApplicationEventPublisher events;
        public SpringEventPublisher(ApplicationEventPublisher events) {
            this.events = events;
        }
        @Override
        public void publish(TriggerRecords.NotificationHint hint) {
            events.publishEvent(new UserNotificationHint(hint));
        }
    }
    record UserNotificationHint(TriggerRecords.NotificationHint hint) {
        public static final String EVENT_NAME = "user_notification";
    }
}
