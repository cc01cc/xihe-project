package com.cc01cc.p.xihe.cp.config;

import jakarta.persistence.EntityManager;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class DbLockTimeout {
    private final EntityManager entityManager;
    private final boolean postgres;
    private final long timeoutMs;
    public DbLockTimeout(EntityManager entityManager,
                         @Value("${spring.datasource.url:}") String datasourceUrl,
                         @Value("${cp.lock-timeout-ms:5000}") long timeoutMs) {
        this.entityManager = entityManager;
        this.postgres = datasourceUrl != null && datasourceUrl.startsWith("jdbc:postgresql");
        this.timeoutMs = timeoutMs;
    }
    public void apply() {
        if (!postgres || timeoutMs <= 0) {
            return;
        }
        entityManager.createNativeQuery("SET LOCAL lock_timeout = " + timeoutMs).executeUpdate();
    }
    public void applyBounded(long queryTimeoutMs) {
        if (!postgres || queryTimeoutMs <= 0) {
            return;
        }
        entityManager.createNativeQuery("SET LOCAL lock_timeout = " + queryTimeoutMs).executeUpdate();
        entityManager.createNativeQuery("SET LOCAL statement_timeout = " + queryTimeoutMs).executeUpdate();
    }
}
