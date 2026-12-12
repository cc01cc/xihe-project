package com.cc01cc.p.xihe.cp.architecture;

import com.cc01cc.p.xihe.architectureprobe.CpArchitectureProbeFixtures.BadAmbiguousConstructorService;
import com.cc01cc.p.xihe.architectureprobe.CpArchitectureProbeFixtures.FqnAutowiredConstructorService;
import com.cc01cc.p.xihe.architectureprobe.CpArchitectureProbeFixtures.NoArgFallbackConstructorService;
import com.cc01cc.p.xihe.cp.audit.CheckpointRevertAudit;
import com.cc01cc.p.xihe.cp.chat.UserQuestionService;
import com.cc01cc.p.xihe.cp.config.EnvOverlayRegistry;
import com.cc01cc.p.xihe.cp.config.FirstRunAccountService;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AutowiredConstructorRuleProbeTest {
    private static final ArchRule RULE = CpArchitectureRules
            .forProbeSubset(CpArchitectureRules.SPRING_BEAN_WITH_MULTIPLE_CONSTRUCTORS_NEEDS_EXPLICIT_AUTOWIRED);
    @Test
    void ambiguousConstructorSetIsRejectedAndNamed() {
        JavaClasses types = new ClassFileImporter()
                .importClasses(BadAmbiguousConstructorService.class, FqnAutowiredConstructorService.class);
        assertEquals(CpArchitectureRules.ConstructorInjectionForm.AMBIGUOUS,
                form(types, BadAmbiguousConstructorService.class.getName()));
        var evaluated = RULE.evaluate(types);
        var details = evaluated.getFailureReport().getDetails();
        System.out.println("task-123 reverse probe (expected red) ->\n" + evaluated.getFailureReport());
        assertEquals(1, details.size(), () -> RULE.getDescription() + "\n" + evaluated.getFailureReport());
        assertTrue(details.get(0).contains(BadAmbiguousConstructorService.class.getName()), details::toString);
        assertThrows(AssertionError.class, () -> RULE.check(types));
    }
    @Test
    void fixtureSafeFormsPass() {
        JavaClasses types = new ClassFileImporter().importClasses(
                FqnAutowiredConstructorService.class, NoArgFallbackConstructorService.class);
        assertEquals(CpArchitectureRules.ConstructorInjectionForm.EXPLICIT_AUTOWIRED,
                form(types, FqnAutowiredConstructorService.class.getName()));
        assertEquals(CpArchitectureRules.ConstructorInjectionForm.PUBLIC_NO_ARG_FALLBACK,
                form(types, NoArgFallbackConstructorService.class.getName()));
        RULE.check(types);
    }
    @Test
    void productionSafeFormsClassifyAsDocumented() {
        JavaClasses types = new ClassFileImporter().importClasses(
                UserQuestionService.class, CheckpointRevertAudit.class, SessionParticipantService.class,
                EnvOverlayRegistry.class, FirstRunAccountService.class);
        assertEquals(CpArchitectureRules.ConstructorInjectionForm.EXPLICIT_AUTOWIRED,
                form(types, UserQuestionService.class));
        assertEquals(CpArchitectureRules.ConstructorInjectionForm.EXPLICIT_AUTOWIRED,
                form(types, CheckpointRevertAudit.class));
        assertEquals(CpArchitectureRules.ConstructorInjectionForm.EXPLICIT_AUTOWIRED,
                form(types, SessionParticipantService.class));
        assertEquals(CpArchitectureRules.ConstructorInjectionForm.PUBLIC_NO_ARG_FALLBACK,
                form(types, EnvOverlayRegistry.class));
        assertEquals(CpArchitectureRules.ConstructorInjectionForm.EXPLICIT_AUTOWIRED,
                form(types, FirstRunAccountService.class));
        RULE.check(types);
    }
    private static CpArchitectureRules.ConstructorInjectionForm form(JavaClasses types, Class<?> type) {
        return form(types, type.getName());
    }
    private static CpArchitectureRules.ConstructorInjectionForm form(JavaClasses types, String name) {
        JavaClass imported = types.get(name);
        assertTrue(CpArchitectureRules.AMBIGUOUS_CTOR_BEAN_CANDIDATES.test(imported),
                () -> name + " is not selected by the rule scope - its constructor count or stereotype "
                        + "annotation changed, so this probe no longer tests what it claims to test");
        return CpArchitectureRules.injectionFormOf(imported);
    }
}
