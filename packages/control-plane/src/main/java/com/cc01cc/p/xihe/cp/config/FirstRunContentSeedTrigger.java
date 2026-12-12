package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.auth.repository.InstanceOwnerRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
public class FirstRunContentSeedTrigger {
    private static final Logger logger = LoggerFactory.getLogger(FirstRunContentSeedTrigger.class);
    private final UserRepository users;
    private final InstanceOwnerRepository instanceOwner;
    private final FirstRunContentSeeder seeder;
    private final DbLockTimeout dbLockTimeout;
    private final TransactionTemplate transaction;
    private final boolean disabled;
    private final AtomicBoolean pendingRetry = new AtomicBoolean();
    public FirstRunContentSeedTrigger(UserRepository users,
                                      InstanceOwnerRepository instanceOwner,
                                      FirstRunContentSeeder seeder,
                                      DbLockTimeout dbLockTimeout,
                                      PlatformTransactionManager transactionManager,
                                      @Value("${cp.bootstrap.seed-content:auto}") String seedContent) {
        this.users = users;
        this.instanceOwner = instanceOwner;
        this.seeder = seeder;
        this.dbLockTimeout = dbLockTimeout;
        this.transaction = new TransactionTemplate(transactionManager);
        this.disabled = seedContent != null
                && FirstRunContentSeeder.MODE_FALSE.equals(seedContent.trim().toLowerCase(Locale.ROOT));
    }
    public void afterFirstAccountCreated() {
        attempt("register");
    }
    public void retryIfPending() {
        if (pendingRetry.get() || seeder.needsRepair()) {
            attempt("retry");
        }
    }
    public boolean retryPending() {
        return pendingRetry.get();
    }
    private void attempt(String reason) {
        if (disabled) {
            return;
        }
        try {
            Boolean seeded = transaction.execute(status -> {
                dbLockTimeout.apply();
                instanceOwner.lockSingleton();
                User first = firstAccount();
                if (first == null) {
                    return Boolean.FALSE;
                }
                seeder.seed(first);
                return Boolean.TRUE;
            });
            pendingRetry.set(seeder.needsRepair());
            if (Boolean.TRUE.equals(seeded)) {
                logger.info("[LIFECYCLE] service=cp event=first_run_content_seeded reason={} pendingModelIntent={}",
                        reason, seeder.lastModelIntentPending());
            }
        } catch (Exception failure) {
            pendingRetry.set(true);
            logger.warn("seed-content: onboarding trigger failed reason={} ({}) -- the registration is"
                            + " unaffected; retry on the next first-run request or set"
                            + " cp.bootstrap.seed-content=true",
                    reason, failure.getClass().getSimpleName());
        }
    }
    private User firstAccount() {
        return users.findAll(PageRequest.of(0, 1, Sort.by(Sort.Direction.ASC, "createdAt").and(Sort.by("id"))))
                .stream()
                .findFirst()
                .orElse(null);
    }
    @RestController
    @RequestMapping("/api/v1/auth")
    public static class SeedStatusController {
        private final FirstRunContentSeeder seeder;
        public SeedStatusController(FirstRunContentSeeder seeder) {
            this.seeder = seeder;
        }
        @GetMapping("/seed-status")
        Map<String, Object> status() {
            return seeder.statusSnapshot();
        }
    }
}
