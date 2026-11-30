package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.entity.User;
import com.cc01cc.p.xihe.cp.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.repository.UserRepository;
import com.cc01cc.p.xihe.cp.skill.FirstRunSkillSeeder;
import com.cc01cc.p.xihe.cp.skill.Skill;
import com.cc01cc.p.xihe.cp.skill.SkillBinding;
import com.cc01cc.p.xihe.cp.skill.SkillBindingRepository;
import com.cc01cc.p.xihe.cp.skill.SkillRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TestPropertySource(properties = "cp.bootstrap.seed-content=true")
class FirstRunSkillSeedIntegrationTest extends AbstractIntegrationTest {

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
    }
}
