package com.cc01cc.p.xihe.cp.scheduled;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

class CalendarReminderOwnershipTest {

    private static final String ROOT = "com.cc01cc.p.xihe.cp";

    @Test
    void reminderProjectionAndDueStayWithScheduled() {
        JavaClasses production = production();

        assertThat(production.get(ROOT + ".scheduled.CalendarReminderProjectionService")
                .getPackageName()).isEqualTo(ROOT + ".scheduled");
        assertThat(production.get(ROOT + ".scheduled.CalendarReminderDueService")
                .getPackageName()).isEqualTo(ROOT + ".scheduled");
        assertThat(production.get(ROOT + ".scheduled.CalendarReminderRepository")
                .getPackageName()).isEqualTo(ROOT + ".scheduled");
    }

    @Test
    void scheduledDoesNotDependBackOnCalendar() {
        JavaClasses production = production();

        noClasses().that().resideInAPackage(ROOT + ".scheduled..")
                .should().dependOnClassesThat()
                .resideInAPackage(ROOT + ".calendar..")
                .check(production);
    }

    private static JavaClasses production() {
        return new ClassFileImporter()
                .withImportOption(location -> !location.contains("test-classes"))
                .importPackages(ROOT);
    }
}
