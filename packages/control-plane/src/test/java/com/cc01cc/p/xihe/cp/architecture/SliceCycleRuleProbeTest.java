package com.cc01cc.p.xihe.cp.architecture;

import com.cc01cc.p.xihe.architectureprobe.CpArchitectureProbeFixtures.ChainA;
import com.cc01cc.p.xihe.architectureprobe.CpArchitectureProbeFixtures.ChainB;
import com.cc01cc.p.xihe.architectureprobe.CpArchitectureProbeFixtures.CycleA;
import com.cc01cc.p.xihe.architectureprobe.CpArchitectureProbeFixtures.CycleB;
import com.cc01cc.p.xihe.cp.architecture.CpArchitectureRules.SliceCycleBaselineEntry;
import com.cc01cc.p.xihe.cp.context.service.ContextTemplateSourceService;
import com.cc01cc.p.xihe.cp.skill.SkillCatalogSourceService;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.EvaluationResult;
import com.tngtech.archunit.library.dependencies.SliceAssignment;
import com.tngtech.archunit.library.dependencies.SliceIdentifier;
import com.tngtech.archunit.library.dependencies.SliceRule;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

class SliceCycleRuleProbeTest {
    private static SliceAssignment twoSlices(Class<?> first, Class<?> second, String firstName, String secondName) {
        return new SliceAssignment() {
            @Override
            public SliceIdentifier getIdentifierOf(JavaClass type) {
                if (type.getName().equals(first.getName())) {
                    return SliceIdentifier.of(firstName);
                }
                if (type.getName().equals(second.getName())) {
                    return SliceIdentifier.of(secondName);
                }
                return SliceIdentifier.ignore();
            }
            @Override
            public String getDescription() { return "explicit slice-cycle probe assignment"; }
        };
    }
    @Test
    void cycleIsCaughtWhenTheBaselineIsEmpty() {
        JavaClasses types = new ClassFileImporter().importClasses(CycleA.class, CycleB.class);
        SliceRule rule = CpArchitectureRules.sliceCyclesFreeFrom(
                twoSlices(CycleA.class, CycleB.class, "probe-a", "probe-b"), List.of());
        EvaluationResult result = rule.evaluate(types);
        System.out.println("task-132 reverse probe - slice cycle, empty baseline (expected red) ->\n"
                + result.getFailureReport());
        assertEquals(1, result.getFailureReport().getDetails().size(), result.getFailureReport()::toString);
        assertThrows(AssertionError.class, () -> rule.check(types));
    }
    @Test
    void whitelistingTheExactEdgeIsWhatMakesItPass() {
        JavaClasses types = new ClassFileImporter().importClasses(CycleA.class, CycleB.class);
        SliceAssignment assignment = twoSlices(CycleA.class, CycleB.class, "probe-a", "probe-b");
        List<SliceCycleBaselineEntry> baseline = List.of(
                new SliceCycleBaselineEntry("probe-a", Set.of("probe-b"), "2026-12-31"),
                new SliceCycleBaselineEntry("probe-b", Set.of("probe-a"), "2026-12-31"));
        CpArchitectureRules.sliceCyclesFreeFrom(assignment, baseline).check(types);
        SliceRule irrelevantBaseline = CpArchitectureRules.sliceCyclesFreeFrom(assignment, List.of(
                new SliceCycleBaselineEntry("probe-a", Set.of("probe-unrelated"), "2026-12-31")));
        assertThrows(AssertionError.class, () -> irrelevantBaseline.check(types));
        CpArchitectureRules.sliceCyclesFreeFrom(assignment, List.of(
                new SliceCycleBaselineEntry("probe-a", Set.of("probe-b"), "2026-12-31"))).check(types);
    }
    @Test
    void acyclicChainStaysGreen() {
        JavaClasses types = new ClassFileImporter().importClasses(ChainA.class, ChainB.class);
        SliceAssignment assignment = twoSlices(ChainA.class, ChainB.class, "probe-a", "probe-b");
        CpArchitectureRules.sliceCyclesFreeFrom(assignment, List.of()).check(types);
        CpArchitectureRules.sliceCyclesFreeFrom(assignment, List.of(
                new SliceCycleBaselineEntry("probe-a", Set.of("probe-b"), "2026-12-31"))).check(types);
    }
    @Test
    void theProductionBaselineIsWhatKeepsTheSliceRuleGreen() {
        JavaClasses production = new ClassFileImporter()
                .withImportOption(location -> !location.contains("test-classes"))
                .importPackages("com.cc01cc.p.xihe.cp");
        SliceAssignment assignment = new CpModuleAssignment();
        SliceRule withoutBaseline = CpArchitectureRules.sliceCyclesFreeFrom(assignment, List.of());
        EvaluationResult unsuppressed = withoutBaseline.evaluate(production);
        int reported = unsuppressed.getFailureReport().getDetails().size();
        System.out.println("task-132 - production slice rule with an EMPTY baseline (expected red): reportedCycles="
                + reported + " (ArchUnit detection limit truncates this, so it is a floor)");
        assertTrue(reported > 0, "the whitelist exempts nothing ⇒ the shipped gate would be green by accident");
        assertThrows(AssertionError.class, () -> withoutBaseline.check(production));
        CpArchitectureRules.forFullImport(CpArchitectureRules.CP_SLICE_GRAPH_HAS_NO_CYCLES_OUTSIDE_BASELINE)
                .check(production);
    }
    @Test
    void sliceCycleBaselineOnlyEverShrinks() {
        Set<String> edges = CpArchitectureRules.sliceCycleBaselineEdges();
        assertEquals(CpArchitectureRules.SLICE_CYCLE_BASELINE_EDGE_COUNT, edges.size(),
                "the slice-cycle baseline grew; new exemptions require a Lead decision, and removed ones"
                        + " must update SLICE_CYCLE_BASELINE_EDGE_COUNT in the same commit");
        assertTrue(CpArchitectureRules.CP_SLICE_CYCLE_BASELINE.stream()
                        .allMatch(item -> item.reviewBy().equals(CpArchitectureRules.SLICE_CYCLE_REVIEW_BY)),
                "every entry must carry the shared review deadline");
        assertTrue(!edges.contains("skill->context"),
                "skill->context must never be whitelisted - it is the edge this card exists to keep banned");
    }
    @Test
    void everyBaselineEdgeStillExistsInTheProductionSliceGraph() {
        JavaClasses production = new ClassFileImporter()
                .withImportOption(location -> !location.contains("test-classes"))
                .importPackages("com.cc01cc.p.xihe.cp");
        Set<String> live = liveOwnerEdges(production);
        Set<String> baseline = CpArchitectureRules.sliceCycleBaselineEdges();
        Set<String> stale = new java.util.TreeSet<>(baseline);
        stale.removeAll(live);
        assertTrue(stale.isEmpty(), () -> "slice-cycle baseline entries that no longer exist in the graph,"
                + " i.e. exemptions for nothing - delete them and lower SLICE_CYCLE_BASELINE_EDGE_COUNT: " + stale);
        assertTrue(live.containsAll(baseline));
    }
    @Test
    void probeFixturesAreNotAttributedToAnySlice() {
        JavaClasses types = new ClassFileImporter().importClasses(CycleA.class, CycleB.class, ChainA.class,
                ChainB.class);
        assertEquals(0, types.stream().filter(CpArchitectureRules.CP_SLICE_OWNED_CLASSES).count(),
                "fixtures must stay outside the ownership matrix, exactly as the architectureprobe package"
                        + " contract requires");
    }
    private static Set<String> liveOwnerEdges(JavaClasses production) {
        var ownership = new CpModuleAssignment();
        Set<String> edges = new java.util.TreeSet<>();
        for (JavaClass type : production) {
            String from = ownership.ownerOf(type);
            if (from == null) {
                continue;
            }
            for (var dependency : type.getDirectDependenciesFromSelf()) {
                String to = ownership.ownerOf(dependency.getTargetClass());
                if (to != null && !to.equals(from)) {
                    edges.add(from + "->" + to);
                }
            }
        }
        return edges;
    }
    @Test
    void productionRuleIsTheFactoryAppliedToTheRealBaseline() {
        ArchRule shipped = CpArchitectureRules.CP_SLICE_GRAPH_HAS_NO_CYCLES_OUTSIDE_BASELINE;
        assertTrue(shipped.getDescription().contains("task-132"), shipped.getDescription());
        assertTrue(CpArchitectureRules.ALL.contains(shipped), "the slice rule must be in ALL");
        assertTrue(CpArchitectureRules.CLASS_TARGETS.containsKey(shipped),
                "the slice rule must have a recorded target predicate, else matched=<n> cannot be reported");
    }
    @Test
    void directionBanIsDirectionalAndFiresOnARealDependency() {
        JavaClasses chain = new ClassFileImporter().importClasses(ChainA.class, ChainB.class);
        SliceAssignment assignment = twoSlices(ChainA.class, ChainB.class, "chain-a", "chain-b");
        ArchRule bannedDirection = noClasses()
                .that(CpArchitectureRules.assignedToSlice(assignment, "chain-a"))
                .should().dependOnClassesThat(CpArchitectureRules.assignedToSlice(assignment, "chain-b"));
        EvaluationResult result = bannedDirection.evaluate(chain);
        System.out.println("task-132 reverse probe - slice direction ban (expected red) ->\n"
                + result.getFailureReport());
        assertEquals(1, result.getFailureReport().getDetails().size(), result.getFailureReport()::toString);
        assertThrows(AssertionError.class, () -> bannedDirection.check(chain));
        noClasses().that(CpArchitectureRules.assignedToSlice(assignment, "chain-b"))
                .should().dependOnClassesThat(CpArchitectureRules.assignedToSlice(assignment, "chain-a"))
                .check(chain);
    }
    @Test
    void productionSelectorsAreNonEmptyAndAttributeTheMixedPackages() {
        JavaClasses production = new ClassFileImporter()
                .withImportOption(location -> !location.contains("test-classes"))
                .importPackages("com.cc01cc.p.xihe.cp");
        long skill = production.stream().filter(CpArchitectureRules.ownedBySlice("skill")).count();
        long context = production.stream().filter(CpArchitectureRules.ownedBySlice("context")).count();
        System.out.println("task-132 direction-ban selectors: skill=" + skill + " context=" + context);
        assertTrue(skill > 0, "the origin selector matches nothing, so the ban is a green no-op");
        assertTrue(context > 0, "the target selector matches nothing, so the ban can never fire");
        assertTrue(CpArchitectureRules.ownedBySlice("context").test(
                        production.get(ContextTemplateSourceService.class)),
                "a cp.service class owned by the context slice must be selected by owner, not by package prefix");
        assertTrue(CpArchitectureRules.ownedBySlice("skill").test(
                production.get(SkillCatalogSourceService.class)));
    }
}
