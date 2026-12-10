package com.cc01cc.p.xihe.cp.skill;

import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import tools.jackson.databind.node.JsonNodeFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * task-1674: the starter skill set is content, not Java string literals. Each body lives under
 * {@code src/main/resources/skills/}; the database row keeps its source path, trust, version and
 * conservative token estimate so the existing Agent injection budget remains the only truncation
 * authority.
 */
@Component
public class FirstRunSkillSeeder {

    private static final Logger logger = LoggerFactory.getLogger(FirstRunSkillSeeder.class);
    private static final int SEED_BODY_TOKEN_BUDGET = 2_000;

    public record StarterSkill(String name, String description, String resource) {}

    public static final List<StarterSkill> STARTER_SKILLS = List.of(
            new StarterSkill("create-skill",
                    "Turn a repeated workflow into a reusable, versioned Skill.",
                    "skills/create-skill.md"),
            new StarterSkill("document-organizer",
                    "Reorganize scattered notes into one maintainable document.",
                    "skills/document-organizer.md"),
            new StarterSkill("code-review",
                    "Review a change against its contract, root cause and same-source consumers.",
                    "skills/code-review.md"));

    private final SkillRepository skills;
    private final SkillBindingRepository bindings;
    private final AgentPrincipalRepository principals;

    public FirstRunSkillSeeder(SkillRepository skills, SkillBindingRepository bindings,
                               AgentPrincipalRepository principals) {
        this.skills = skills;
        this.bindings = bindings;
        this.principals = principals;
    }

    public Result seed(User admin) {
        Optional<AgentPrincipal> lead = findLead(admin.getId().toString());
        if (lead.isEmpty()) {
            return new Result(0, 0, 0, List.of(
                    "seed-skills: Lead principal is missing; starter definitions were not bound"));
        }
        int created = 0;
        int existing = 0;
        List<String> warnings = new ArrayList<>();
        for (StarterSkill starter : STARTER_SKILLS) {
            Skill skill;
            try {
                skill = seedDefinition(admin, starter, warnings);
            } catch (IOException failure) {
                warnings.add("seed-skills: could not read " + starter.resource()
                        + " (" + failure.getClass().getSimpleName() + ")");
                continue;
            }
            if (skill == null) {
                continue;
            }
            if (bindLead(admin, lead.get(), skill)) {
                created++;
            } else {
                existing++;
            }
        }
        logger.info("seed-skills: starter set ready definitions={} existingBindings={} warnings={}",
                STARTER_SKILLS.size(), existing, warnings.size());
        return new Result(STARTER_SKILLS.size(), created, existing, List.copyOf(warnings));
    }

    /**
     * DB truth for the starter set: every declared definition exists at instance scope and is
     * bound to the seeded Lead. The seed journal is not allowed to answer this question — a
     * database reset leaves the journal behind and used to make the whole seed a no-op.
     */
    public boolean starterSetPresent(String creatorUserId) {
        Optional<AgentPrincipal> lead = findLead(creatorUserId);
        if (lead.isEmpty()) {
            return false;
        }
        for (StarterSkill starter : STARTER_SKILLS) {
            Optional<Skill> skill = skills.findQualified(starter.name(),
                    Skill.DEFINITION_SCOPE_INSTANCE, null);
            if (skill.isEmpty()) {
                return false;
            }
            if (bindings.countExact(skill.get().getId(), SkillBinding.SUBJECT_AGENT_PRINCIPAL,
                    lead.get().getId(), SkillBinding.SCOPE_INSTANCE, null) == 0) {
                return false;
            }
        }
        return true;
    }

    private Optional<AgentPrincipal> findLead(String creatorUserId) {
        return principals.findByCreatedByUserId(creatorUserId).stream()
                .filter(principal -> "Lead".equals(principal.getName()))
                .findFirst();
    }

    private Skill seedDefinition(User admin, StarterSkill starter, List<String> warnings)
            throws IOException {
        Optional<Skill> existing = skills.findQualified(starter.name(),
                Skill.DEFINITION_SCOPE_INSTANCE, null);
        if (existing.isPresent()) {
            return existing.get();
        }
        String body = new ClassPathResource(starter.resource())
                .getContentAsString(StandardCharsets.UTF_8).trim();
        int tokens = SkillTokenEstimator.estimate(body);
        if (body.isBlank() || tokens > SEED_BODY_TOKEN_BUDGET || SkillTokenEstimator.isOversize(tokens)) {
            warnings.add("seed-skills: " + starter.name() + " exceeds the starter token budget ("
                    + tokens + " > " + SEED_BODY_TOKEN_BUDGET + ")");
            return null;
        }
        Skill skill = new Skill();
        skill.setId(UUID.randomUUID());
        skill.setName(starter.name());
        skill.setDefinitionScopeType(Skill.DEFINITION_SCOPE_INSTANCE);
        skill.setDefinitionScopeId(null);
        skill.setDefinitionScopeUserId(null);
        skill.setDescription(starter.description());
        skill.setBody(body);
        skill.setBodyTokensEst(tokens);
        skill.setOversize(false);
        skill.setAttachments(JsonNodeFactory.instance.arrayNode());
        skill.setTrusted(true);
        skill.setSourcePath("classpath:" + starter.resource());
        skill.setContentHash(sha256(starter.name() + "\0" + starter.description() + "\0" + body + "\0[]"));
        skill.setVersion(1);
        skill.setCreatedByUserId(admin.getId());
        logger.info("seed-skills: seeded definition name={} tokens={} source={}",
                starter.name(), tokens, starter.resource());
        return skills.saveAndFlush(skill);
    }

    private boolean bindLead(User admin, AgentPrincipal lead, Skill skill) {
        if (bindings.countExact(skill.getId(), SkillBinding.SUBJECT_AGENT_PRINCIPAL,
                lead.getId(), SkillBinding.SCOPE_INSTANCE, null) > 0) {
            return false;
        }
        SkillBinding binding = new SkillBinding();
        binding.setId(UUID.randomUUID());
        binding.setSkillId(skill.getId());
        binding.setSubjectType(SkillBinding.SUBJECT_AGENT_PRINCIPAL);
        binding.setSubjectId(lead.getId());
        binding.setScopeType(SkillBinding.SCOPE_INSTANCE);
        binding.setScopeId(null);
        binding.setCreatedByUserId(admin.getId());
        bindings.saveAndFlush(binding);
        logger.info("seed-skills: bound skill={} to Lead principalId={}", skill.getName(), lead.getId());
        return true;
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by the Skill storage contract", impossible);
        }
    }

    public record Result(int definitions, int bindingsCreated, int bindingsExisting,
                         List<String> warnings) {}
}
