package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.provider.ProviderCatalogService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Model intent repair and agent-to-provider binding for seeded subjects. */
final class FirstRunSeedModelBinder {
    private static final Logger logger = LoggerFactory.getLogger(FirstRunContentSeeder.class);
    private final FirstRunContentSeeder seeder;
    private final AgentPrincipalService agentPrincipalService;
    private final AgentPrincipalRepository agentPrincipals;
    private final ProviderCatalogService providerCatalog;
    private final ConfigService configService;

    FirstRunSeedModelBinder(FirstRunContentSeeder seeder, AgentPrincipalService agentPrincipalService,
                            AgentPrincipalRepository agentPrincipals, ProviderCatalogService providerCatalog,
                            ConfigService configService) {
        this.seeder = seeder;
        this.agentPrincipalService = agentPrincipalService;
        this.agentPrincipals = agentPrincipals;
        this.providerCatalog = providerCatalog;
        this.configService = configService;
    }
    public int applyModelIntentToSeededSubjects(User owner, String providerId) {
        SeededModelBindingPlan plan = planSeededModelIntent(owner, providerId);
        if (plan.intent().pendingBinding()) {
            return 0;
        }
        return applyModelRepairs(owner, plan);
    }
    public int bindSeededAgentsToProvider(User owner, String providerId) {
        SeededModelBindingPlan plan = planSeededModelIntent(owner, providerId);
        if (plan.intent().pendingBinding()) {
            logger.warn("seed-content: first-run provider has no resolvable model provider={}",
                    providerId);
            throw providerRequired();
        }
        if (!plan.seedSubjectSetComplete()) {
            logger.warn("seed-content: first-run model bind skipped provider={}"
                    + " reason=seed-subject-set-incomplete", providerId);
            throw new CpApiException(org.springframework.http.HttpStatus.CONFLICT,
                    FirstRunContentSeeder.FIRST_RUN_AGENT_BINDING_FAILED_CODE,
                    "The seeded agent subjects do not have a resolvable model intent");
        }
        int updated = applyModelRepairs(owner, plan);
        ensureDefaultAgentBinding(owner);
        return updated;
    }
    int applyModelRepairs(User owner, SeededModelBindingPlan plan) {
        int updated = 0;
        for (SeededModelBinding binding : plan.repairs()) {
            agentPrincipalService.applyPrincipalSettings(owner.getId().toString(),
                    binding.subject().getId(), binding.repair().toPatch());
            String effectiveProvider = binding.repair().providerPresent()
                    ? binding.repair().provider()
                    : FirstRunSeedJournal.trimToNull(binding.subject().getDefaultModelProvider());
            String effectiveModel = binding.repair().modelPresent()
                    ? binding.repair().model()
                    : FirstRunSeedJournal.trimToNull(binding.subject().getDefaultModelName());
            logger.info("seed-content: repaired seeded Agent model subject={} provider={} model={}",
                    binding.subject().getName(), effectiveProvider, effectiveModel);
            updated++;
        }
        if (updated > 0) {
            logger.info("seed-content: applied model repairs to seeded subjects updated={}", updated);
        }
        return updated;
    }
    SeededModelBindingPlan planSeededModelIntent(User owner, String providerId) {
        FirstRunSeedModelIntent.Intent intent = FirstRunSeedModelIntent.fromCatalog(
                providerCatalog, providerId);
        List<AgentPrincipal> subjects = agentPrincipals
                .findByCreatedByUserId(owner.getId().toString())
                .stream()
                .filter(subject -> FirstRunSeedContentWriter.seedSubjectNames().contains(subject.getName()))
                .toList();
        List<SeededModelBinding> repairs = new ArrayList<>();
        for (AgentPrincipal subject : subjects) {
            ModelRepair repair = planModelRepair(subject, intent);
            if (repair != null) {
                repairs.add(new SeededModelBinding(subject, repair));
            }
        }
        return new SeededModelBindingPlan(intent, repairs,
                subjects.size() == FirstRunSeedContentWriter.seedSubjectNames().size());
    }
    ModelRepair planModelRepair(AgentPrincipal subject,
                                        FirstRunSeedModelIntent.Intent selected) {
        String provider = FirstRunSeedJournal.trimToNull(subject.getDefaultModelProvider());
        String model = FirstRunSeedJournal.trimToNull(subject.getDefaultModelName());
        if (provider == null && model == null) {
            return selected.pendingBinding()
                    ? null
                    : new ModelRepair(selected.provider(), true, selected.model(), true);
        }
        if (provider != null && model == null) {
            Set<String> catalogIds = catalogModelIds(provider);
            String replacement = catalogIds.stream().findFirst().orElse(null);
            if (replacement == null) {
                logger.warn("seed-content: provider catalog has no model provider={} subject={}",
                        provider, subject.getName());
                throw providerRequired();
            }
            return new ModelRepair(null, false, replacement, true);
        }
        if (provider == null) {
            if (selected.pendingBinding()
                    || !FirstRunSeedModelIntent.modelIds(
                            providerCatalog.require(selected.provider())).contains(model)) {
                logger.warn("seed-content: existing model is not declared by selected provider={}"
                        + " subject={}", selected.provider(), subject.getName());
                throw providerRequired();
            }
            return new ModelRepair(selected.provider(), true, null, false);
        }
        if (!catalogModelIds(provider).contains(model)) {
            logger.warn("seed-content: provider catalog does not declare the existing model"
                    + " provider={} subject={}", provider, subject.getName());
            throw providerRequired();
        }
        return null;
    }
    Set<String> catalogModelIds(String providerId) {
        if (providerCatalog == null) {
            logger.warn("seed-content: provider catalog is unavailable provider={}", providerId);
            throw providerRequired();
        }
        try {
            return FirstRunSeedModelIntent.modelIds(providerCatalog.require(providerId));
        } catch (IllegalArgumentException unknownProvider) {
            logger.warn("seed-content: provider is not declared in the catalog provider={}",
                    providerId);
            throw providerRequired();
        }
    }
    static CpApiException providerRequired() {
        return new CpApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                "PROVIDER_REQUIRED", FirstRunContentSeeder.PROVIDER_REQUIRED_DETAIL);
    }
    record SeededModelBinding(AgentPrincipal subject, ModelRepair repair) {
    }
    record SeededModelBindingPlan(FirstRunSeedModelIntent.Intent intent,
                                          List<SeededModelBinding> repairs,
                                          boolean seedSubjectSetComplete) {
    }
    record ModelRepair(String provider, boolean providerPresent,
                               String model, boolean modelPresent) {
        AgentPrincipalService.PrincipalSettingsPatch toPatch() {
            return new AgentPrincipalService.PrincipalSettingsPatch(
                    null, false, null, false, null, false,
                    provider, providerPresent, model, modelPresent,
                    null, false, null, false, null);
        }
    }
    int ensureDefaultAgentBinding(User owner) {
        String key = "defaultAgentPrincipalId";
        if (configService.envOverridden("agent-config").containsKey(key)
                || configService.isAdminLocked("agent-config", key)) {
            return 0;
        }
        if (FirstRunSeedJournal.trimToNull(configService.instanceValue("agent-config", key)) != null) {
            return 0;
        }
        for (AgentPrincipal subject : agentPrincipals.findByCreatedByUserId(owner.getId().toString())) {
            if (!FirstRunContentSeeder.LEAD_NAME.equals(subject.getName()) || subject.getDisabledAt() != null) {
                continue;
            }
            configService.putLayer("instance", "agent-config",
                    Map.of(key, subject.getId().toString()), "first-run-seed", null, null);
            logger.info("seed-content: repaired defaultAgentPrincipalId principalId={}", subject.getId());
            return 1;
        }
        logger.warn("seed-content: defaultAgentPrincipalId still empty -- no usable Lead subject");
        return 0;
    }
}
