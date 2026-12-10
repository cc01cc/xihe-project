package com.cc01cc.p.xihe.cp.auth.service;


import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.mock.env.MockEnvironment;

class InstanceIdentityInitializerTest {

    private static final UUID INSTANCE_ID =
            UUID.fromString("9f1c1d3e-2b7a-4c55-9d2e-3f4a5b6c7d80");

    private final InstanceIdentityService identity = mock(InstanceIdentityService.class);

    @Test
    void missingInstanceIdFailsFastBeforeSeeding() {
        InstanceIdentityInitializer initializer =
                new InstanceIdentityInitializer(identity, new MockEnvironment());

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> initializer.run(new DefaultApplicationArguments(new String[0])));

        assertEquals("XIHE_INSTANCE_ID is required; launcher must provide the instance UUID",
                error.getMessage());
        verifyNoInteractions(identity);
    }

    @Test
    void blankInstanceIdFailsFastBeforeSeeding() {
        MockEnvironment environment =
                new MockEnvironment().withProperty("XIHE_INSTANCE_ID", "   ");
        InstanceIdentityInitializer initializer =
                new InstanceIdentityInitializer(identity, environment);

        assertThrows(IllegalStateException.class,
                () -> initializer.run(new DefaultApplicationArguments(new String[0])));

        verifyNoInteractions(identity);
    }

    @Test
    void deploymentIdIsNotAcceptedAsASecondIdentityPath() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("XIHE_DEPLOYMENT_ID", UUID.randomUUID().toString());
        InstanceIdentityInitializer initializer =
                new InstanceIdentityInitializer(identity, environment);

        assertThrows(IllegalStateException.class,
                () -> initializer.run(new DefaultApplicationArguments(new String[0])));

        verifyNoInteractions(identity);
    }

    @Test
    void injectsTrimmedInstanceUuidIntoSeedDecision() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("XIHE_INSTANCE_ID", "  " + INSTANCE_ID + "  ");
        InstanceIdentityInitializer initializer =
                new InstanceIdentityInitializer(identity, environment);

        initializer.run(new DefaultApplicationArguments(new String[0]));

        verify(identity).ensureSeeded(INSTANCE_ID.toString());
    }
}
