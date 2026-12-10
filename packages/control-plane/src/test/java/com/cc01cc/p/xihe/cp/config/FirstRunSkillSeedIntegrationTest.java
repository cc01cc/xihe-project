package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.skill.FirstRunSkillSeeder;
import com.cc01cc.p.xihe.cp.skill.Skill;
import com.cc01cc.p.xihe.cp.skill.SkillBinding;
import com.cc01cc.p.xihe.cp.skill.SkillBindingRepository;
import com.cc01cc.p.xihe.cp.skill.SkillRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TestPropertySource(properties = {"cp.bootstrap.seed-admin=true", "cp.bootstrap.seed-content=true"})
class FirstRunSkillSeedIntegrationTest extends AbstractIntegrationTest {

    /**
     * The first-run seed journal lives below the workspace root and is shared across contexts that
     * fall back to ~/.xihe. A dedicated root keeps this class's seed state independent from every
     * other integration class (and from a developer's real ~/.xihe journal).
     */
    private static final Path SEED_ROOT;

    static {
        try {
            SEED_ROOT = Files.createTempDirectory("xihe-skill-seed-");
        } catch (IOException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    @DynamicPropertySource
    static void isolatedSeedRoot(DynamicPropertyRegistry registry) {
        registry.add("XIHE_SEED_WORKSPACE_ROOT", SEED_ROOT::toString);
    }

    @Autowired
    private UserRepository users;
    @Autowired
    private AgentPrincipalRepository principals;
    @Autowired
    private SkillRepository skills;
    @Autowired
    private SkillBindingRepository bindings;
    @Autowired
    private FirstRunSkillSeeder seeder;

    @Test
    void starterSkillsAreSeededOnceAndBoundToLead() {
        User admin = users.findByEmail("admin@xihe.local")
                .orElseThrow(() -> new AssertionError("the seeded admin must exist"));
        AgentPrincipal lead = principals.findByCreatedByUserId(admin.getId().toString()).stream()
                .filter(principal -> "Lead".equals(principal.getName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("the seeded Lead must exist"));

        List<Skill> seeded = skills.findByDefinitionScope(Skill.DEFINITION_SCOPE_INSTANCE, null);
        Set<String> names = seeded.stream().map(Skill::getName).collect(Collectors.toSet());
        assertTrue(names.containsAll(FirstRunSkillSeeder.STARTER_SKILLS.stream()
                        .map(starter -> starter.name()).collect(Collectors.toSet())),
                "the starter set must be present, got: " + names);
        for (Skill skill : seeded) {
            assertTrue(skill.isTrusted(), skill.getName() + " must be trusted at the instance layer");
            assertTrue(skill.getVersion() >= 1, skill.getName() + " must carry a version");
            assertTrue(skill.getBodyTokensEst() <= 2_000,
                    skill.getName() + " must stay inside the starter budget");
            assertTrue(skill.getSourcePath().startsWith("classpath:skills/"),
                    skill.getName() + " must name its shipped source");
        }

        List<SkillBinding> leadBindings = bindings
                .findBySubjectTypeAndSubjectIdOrderByCreatedAtAsc(
                        SkillBinding.SUBJECT_AGENT_PRINCIPAL, lead.getId());
        assertEquals(FirstRunSkillSeeder.STARTER_SKILLS.size(), leadBindings.size(),
                "Lead gets one instance-scope binding per starter definition");

        FirstRunSkillSeeder.Result second = seeder.seed(admin);
        assertEquals(FirstRunSkillSeeder.STARTER_SKILLS.size(), second.bindingsExisting(),
                "a second run must find every binding instead of inserting another");
        assertEquals(0, second.bindingsCreated(), "a second run inserts no binding");
        assertEquals(seeded.size(),
                skills.findByDefinitionScope(Skill.DEFINITION_SCOPE_INSTANCE, null).size(),
                "a second run inserts no definition");

        // The DB truth the journal-divergence repair reads: one missing Lead binding is
        // enough to send only the skills group back to pending on the next seed.
        assertTrue(seeder.starterSetPresent(admin.getId().toString()),
                "the complete starter set must read back as present");
        bindings.delete(leadBindings.getFirst());
        assertFalse(seeder.starterSetPresent(admin.getId().toString()),
                "a missing Lead binding must read back as absent");
    }
}
