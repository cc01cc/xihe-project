package com.cc01cc.p.xihe.cp.architecture;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

/** task-1743: producers register automation through the event contract, not trigger internals. */
class Task1743TriggerProducerContractTest {

    private static final String ROOT = "com.cc01cc.p.xihe.cp";

    @Test
    void webhookAndScheduledDoNotDependOnTriggerImplementation() {
        JavaClasses production = production();

        noClasses().that().resideInAPackage(ROOT + ".webhook..")
                .should().dependOnClassesThat().resideInAPackage(ROOT + ".trigger..")
                .check(production);
        noClasses().that().resideInAPackage(ROOT + ".scheduled..")
                .should().dependOnClassesThat().resideInAPackage(ROOT + ".trigger..")
                .check(production);
    }

    @Test
    void triggerDoesNotDependOnConsumerDomains() {
        JavaClasses production = production();

        noClasses().that().resideInAPackage(ROOT + ".trigger..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        ROOT + ".chat..",
                        ROOT + ".operation..",
                        ROOT + ".workspace..",
                        ROOT + ".policy..",
                        ROOT + ".scheduled..",
                        ROOT + ".webhook..")
                .check(production);
    }

    @Test
    void automationContractLivesInEventPackage() {
        JavaClasses production = production();

        assertThat(production.get(ROOT + ".event.TriggerAutomationPort").getPackageName())
                .isEqualTo(ROOT + ".event");
    }

    private static JavaClasses production() {
        return new ClassFileImporter()
                .withImportOption(location -> !location.contains("test-classes"))
                .importPackages(ROOT);
    }
}
