package com.cc01cc.p.xihe.cp.architecture;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

class Task1747OwnershipContractTest {

    private static final String ROOT = "com.cc01cc.p.xihe.cp";

    @Test
    void calendarFamilyLivesInTheCalendarSlice() {
        JavaClasses production = production();

        assertPackage(production, ROOT + ".calendar.CalendarEvent", "calendar");
        assertPackage(production, ROOT + ".calendar.CalendarEventRepository", "calendar");
        assertPackage(production, ROOT + ".calendar.CalendarService", "calendar");
        assertPackage(production, ROOT + ".calendar.CalendarController", "calendar");
    }

    @Test
    void collabReadModelLivesInItsOwnSliceAndDoesNotPublish() {
        JavaClasses production = production();

        assertThat(production.get(ROOT + ".collab.RefVisibility").getPackageName())
                .isEqualTo(ROOT + ".collab");
        assertThat(production.get(ROOT + ".collab.RefResolver").getPackageName())
                .isEqualTo(ROOT + ".collab");
        noClasses().that().resideInAPackage(ROOT + ".collab..")
                .should().dependOnClassesThat()
                .resideInAnyPackage(ROOT + ".event..", ROOT + ".trigger..", ROOT + ".scheduled..")
                .check(production);
        noClasses().that().resideInAPackage(ROOT + ".collab..")
                .should().dependOnClassesThat().resideInAPackage(ROOT + ".calendar..")
                .check(production);
        noClasses().that().haveFullyQualifiedName(ROOT + ".collab.RefVisibility")
                .should().dependOnClassesThat().haveFullyQualifiedName(
                        ROOT + ".service.WorkspaceService")
                .orShould().dependOnClassesThat().haveFullyQualifiedName(
                        ROOT + ".repository.WorkspaceTaskRepository")
                .orShould().dependOnClassesThat().haveFullyQualifiedName(
                        ROOT + ".service.AnnouncementService")
                .orShould().dependOnClassesThat().haveFullyQualifiedName(
                        ROOT + ".service.DecisionService")
                .check(production);
    }

    @Test
    void workspaceAndCalendarDoNotDependOnEachOtherThroughTheReadModel() {
        JavaClasses production = production();

        noClasses().that().resideInAPackage(ROOT + ".workspace..")
                .should().dependOnClassesThat().resideInAPackage(ROOT + ".calendar..")
                .check(production);
        noClasses().that().resideInAPackage(ROOT + ".workspace..")
                .should().dependOnClassesThat().resideInAPackage(ROOT + ".collab..")
                .check(production);
        noClasses().that().resideInAPackage(ROOT + ".calendar..")
                .should().dependOnClassesThat()
                .resideInAnyPackage(ROOT + ".workspace..", ROOT + ".chat..", ROOT + ".principal..")
                .check(production);
    }

    @Test
    void runRootGrantContractIsPolicyOwnedAndDoesNotReadChatEntities() {
        JavaClasses production = production();

        assertPackage(production, ROOT + ".run.RunRootGrantsService", "run");
        noClasses().that().haveFullyQualifiedName(ROOT + ".run.RunRootGrantsService")
                .should().dependOnClassesThat().resideInAPackage(ROOT + ".chat..")
                .check(production);
    }

    private static void assertPackage(JavaClasses production, String type, String slice) {
        assertThat(production.get(type).getPackageName())
                .as("%s must be owned by %s", type, slice)
                .isEqualTo(ROOT + "." + slice);
    }

    private static JavaClasses production() {
        return new ClassFileImporter()
                .withImportOption(location -> !location.contains("test-classes"))
                .importPackages(ROOT);
    }
}
