package com.cc01cc.p.xihe.cp.auth.service;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
public class InstanceIdentityInitializer implements ApplicationRunner {
    private static final String INSTANCE_ID_PROPERTY = "XIHE_INSTANCE_ID";
    private final InstanceIdentityService identity;
    private final Environment environment;
    public InstanceIdentityInitializer(InstanceIdentityService identity, Environment environment) {
        this.identity = identity;
        this.environment = environment;
    }
    @Override
    public void run(ApplicationArguments args) {
        String configured = environment.getProperty(INSTANCE_ID_PROPERTY);
        if (configured == null || configured.isBlank()) {
            throw new IllegalStateException(
                    INSTANCE_ID_PROPERTY + " is required; launcher must provide the instance UUID");
        }
        configured = configured.trim();
        try {
            identity.ensureSeeded(configured);
        } catch (org.springframework.dao.DataIntegrityViolationException race) {
            identity.ensureSeeded(configured);
        }
    }
}
