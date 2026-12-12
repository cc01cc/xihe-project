package com.cc01cc.p.xihe.cp.event;

import com.cc01cc.p.xihe.cp.AbstractH2Test;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class UserChannelPortWiringTest extends AbstractH2Test {
    @Autowired(required = false)
    private UserChannelPort userChannelPort;
    @Autowired
    private ApplicationContext context;
    @Test
    void theUserChannelPortIsAWiredBeanAndTheOnlyImplementationIsTheSseManager() {
        assertNotNull(userChannelPort,
                "task-65: a HUMAN TO target needs this port; without it every notify is undeliverable");
        assertThat(context.getBeanNamesForType(UserChannelPort.class))
                .as("exactly one delivery channel — a second one would make the hint ambiguous")
                .hasSize(1);
        assertThat(userChannelPort).isInstanceOf(UserChannelSseManager.class);
    }
}
