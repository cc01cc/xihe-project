package com.cc01cc.p.xihe.cp.architecture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import com.cc01cc.p.xihe.architectureprobe.CpArchitectureProbeFixtures.BadController;
import com.cc01cc.p.xihe.architectureprobe.CpArchitectureProbeFixtures.GoodController;
import com.cc01cc.p.xihe.architectureprobe.CpArchitectureProbeFixtures.ProbeEntity;
import com.cc01cc.p.xihe.cp.chat.ChatRunReadService;
import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ArchitectureRuleMatchedCountTest {
    @Test
    void everyClassLevelRuleReportsHowManyProductionClassesItSelects() {
        JavaClasses production = production();
        assertThat(production).as("production import is not empty").isNotEmpty();
        Map<String, Long> matched = new LinkedHashMap<>();
        for (Map.Entry<ArchRule, DescribedPredicate<JavaClass>> entry
                : CpArchitectureRules.CLASS_TARGETS.entrySet()) {
            String description = entry.getKey().getDescription();
            long count = production.stream().filter(entry.getValue()).count();
            matched.put(description, count);
            System.out.println("archunit rule matched: " + description + " matched=" + count);
            assertThat(count).as("rule [%s] selects 0 production classes; a green gate would then mean"
                    + " \"nothing was checked\", not \"everything is compliant\". Fix the rule scope or"
                    + " state in the class comment why 0 is correct", description).isPositive();
        }
        for (ArchRule rule : CpArchitectureRules.ALL) {
            assertThat(matched.keySet()).as("class-level rule [%s] has a recorded target predicate",
                    rule.getDescription()).contains(rule.getDescription());
        }
    }
    @Test
    void theMethodLevelRuleAlsoReportsItsMatchedMethods() {
        JavaClasses production = production();
        long methods = production.get(ChatRunReadService.class).getMethods().size();
        System.out.println("archunit rule matched: "
                + CpArchitectureRules.READ_SERVICE_METHODS_ARE_NOT_TRANSACTIONAL.getDescription()
                + " matched=" + methods);
        assertThat(methods).as("the method-level @Transactional rule selects 0 methods, which would make"
                + " it a green no-op").isPositive();
    }
    @Test
    void fullImportPathIsRedAndNamesTheRuleWhenTheSelectionIsEmpty() {
        JavaClasses noControllers = new ClassFileImporter().importClasses(ProbeEntity.class);
        ArchRule strict = CpArchitectureRules.forFullImport(CpArchitectureRules.CONTROLLER_TO_CONTROLLER);
        AssertionError error = assertThrows(AssertionError.class, () -> strict.check(noControllers),
                "the strict form must not pass on an empty selection");
        assertThat(error.getMessage())
                .as("the failure must name the rule, not just say assertion failed")
                .contains(CpArchitectureRules.CONTROLLER_TO_CONTROLLER.getDescription());
    }
    @Test
    void probeSubsetPathToleratesAnEmptySelectionButStillCatchesViolations() {
        JavaClasses noControllers = new ClassFileImporter().importClasses(ProbeEntity.class);
        CpArchitectureRules.forProbeSubset(CpArchitectureRules.CONTROLLER_TO_CONTROLLER).check(noControllers);
        JavaClasses violating = new ClassFileImporter().importClasses(BadController.class, GoodController.class);
        ArchRule permissive = CpArchitectureRules.forProbeSubset(CpArchitectureRules.CONTROLLER_TO_CONTROLLER);
        AssertionError error = assertThrows(AssertionError.class, () -> permissive.check(violating),
                "the permissive form only relaxes emptiness, not the should-clause");
        assertThat(error.getMessage()).contains(CpArchitectureRules.CONTROLLER_TO_CONTROLLER.getDescription());
    }
    private static JavaClasses production() {
        return new ClassFileImporter()
                .withImportOption(location -> !location.contains("test-classes"))
                .importPackages("com.cc01cc.p.xihe.cp");
    }
}
