package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

/**
 * The post-commit hint seam. The durable row is already the notification; this port never carries
 * its title or body. It is deliberately separate from the event package so the trigger slice does
 * not create a second user-channel implementation.
 */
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

    /** Spring event name is intentionally stable for the user-channel bridge. */
    record UserNotificationHint(TriggerRecords.NotificationHint hint) {
        public static final String EVENT_NAME = "user_notification";
    }
}
