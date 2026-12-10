package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.provider.ProviderCatalogService;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.auth.service.InstanceOwnershipService;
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
    private final ProviderCatalogService providerCatalog;
    private final FirstRunContentSeeder seeder;

    public FirstRunProviderBindingService(InstanceOwnershipService ownership,
                                          UserRepository users,
                                          ProviderCatalogService providerCatalog,
                                          FirstRunContentSeeder seeder) {
        this.ownership = ownership;
        this.users = users;
        this.providerCatalog = providerCatalog;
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
        String normalizedProviderId = providerId.trim();
        if (!providerCatalog.providerIds().contains(normalizedProviderId)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Unsupported provider: " + normalizedProviderId);
        }
        int updated = seeder.bindSeededAgentsToProvider(owner, normalizedProviderId);
        logger.info("first-run: seeded agents bound to provider={} by={} updated={}",
                normalizedProviderId, actorUserId, updated);
        return updated;
    }

    /**
     * The packaged lane has an instance-owner pointer before the wizard starts. The onboarding lane
     * may not have claimed ownership yet, so its first committed account is the same seed owner the
     * content trigger used; requiring both would leave the normal two-step install deadlocked.
     */
    private User firstRunOwner(String actorUserId) {
        var ownerId = ownership.current().ownerUserId();
        if (ownerId != null) {
            if (!actorUserId.equals(ownerId.toString())) {
                return null;
            }
            return users.findById(ownerId).orElse(null);
        }
        return users.findAll(PageRequest.of(0, 1, Sort.by(Sort.Direction.ASC, "createdAt")
                        .and(Sort.by("id"))))
                .stream().findFirst()
                .filter(user -> actorUserId.equals(user.getId().toString()))
                .orElse(null);
    }
}
