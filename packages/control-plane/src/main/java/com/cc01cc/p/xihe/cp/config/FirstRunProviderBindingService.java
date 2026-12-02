package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.entity.User;
import com.cc01cc.p.xihe.cp.repository.UserRepository;
import com.cc01cc.p.xihe.cp.service.InstanceOwnershipService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * task-1727: binds the seeded Agent subjects to the provider the first-run wizard just verified.
 *
 * <p>The owner lookup stays here rather than in {@code FirstRunContentSeeder}: the seeder owns seed
 * rows, while this face owns the one authenticated first-run write. The act is deliberately narrow
 * (seeded subject names + catalog-declared model intent), so it cannot patch an unrelated Agent.</p>
 */
@Service
public class FirstRunProviderBindingService {

    private static final Logger logger = LoggerFactory.getLogger(FirstRunProviderBindingService.class);

    private final InstanceOwnershipService ownership;
    private final UserRepository users;
    private final FirstRunContentSeeder seeder;

    public FirstRunProviderBindingService(InstanceOwnershipService ownership,
                                          UserRepository users,
                                          FirstRunContentSeeder seeder) {
        this.ownership = ownership;
        this.users = users;
        this.seeder = seeder;
    }

    @Transactional
    public int bindSeededAgents(String actorUserId, String providerId) {
        if (providerId == null || providerId.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "providerId is required");
        }
        User owner = firstRunOwner(actorUserId);
        if (owner == null) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "NOT_INSTANCE_OWNER",
                    "Only the instance owner can complete the first-run Agent binding");
        }
        int updated = seeder.bindSeededAgentsToProvider(owner, providerId);
        logger.info("first-run: seeded agents bound to provider={} by={} updated={}",
                providerId, actorUserId, updated);
        return updated;
    }

    /**
     * The packaged lane has an instance-owner pointer before the wizard starts. The onboarding lane
     * may not have claimed ownership yet, so its first committed account is the same seed owner the
     * content trigger used; requiring both would leave the normal two-step install deadlocked.
     */
    private User firstRunOwner(String actorUserId) {
        var owner = ownership.current().ownerUserId();
        if (owner != null && actorUserId.equals(owner.toString())) {
            return users.findById(owner).orElse(null);
        }
        return users.findAll(PageRequest.of(0, 1, Sort.by(Sort.Direction.ASC, "createdAt")
                        .and(Sort.by("id"))))
                .stream().findFirst()
                .filter(user -> actorUserId.equals(user.getId().toString()))
                .orElse(null);
    }
}
