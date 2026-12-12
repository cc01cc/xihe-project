package com.cc01cc.p.xihe.cp.architecture;

import tools.jackson.databind.ObjectMapper;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.TreeMap;
import java.util.ArrayDeque;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CpArchitectureTest {
    private static JavaClasses production;
    @BeforeAll
    static void importProductionAndWriteBaseline() throws IOException {
        production = new ClassFileImporter()
                .withImportOption(location -> !location.contains("test-classes"))
                .importPackages("com.cc01cc.p.xihe.cp");
        assertTrue(production.contain("com.cc01cc.p.xihe.cp.context.ContextController"));
        assertTrue(production.contain("com.cc01cc.p.xihe.cp.chat.ChatRunTerminalService"));
        assertTrue(production.contain("com.cc01cc.p.xihe.cp.chat.repository.SessionRepository"));
        assertFalse(production.contain(CpArchitectureTest.class));
        List<Map<String, Object>> rules = new ArrayList<>();
        for (int index = 0; index < CpArchitectureRules.ALL.size(); index++) {
            ArchRule rule = CpArchitectureRules.ALL.get(index);
            var origin = CpArchitectureRules.CLASS_TARGETS.get(rule);
            var target = CpArchitectureRules.DEPENDENCY_TARGETS.get(rule);
            var result = CpArchitectureRules.forFullImport(rule).evaluate(production);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("rule", rule.getDescription());
            row.put("matched", production.stream().filter(origin).count());
            row.put("violationCount", result.getFailureReport().getDetails().size());
            row.put("violations", result.getFailureReport().getDetails().stream().sorted().toList());
            if (target != null) {
                row.put("classPairs", dependencyPairs(production, origin, target));
            } else if (rule == CpArchitectureRules.SPRING_BEAN_WITH_MULTIPLE_CONSTRUCTORS_NEEDS_EXPLICIT_AUTOWIRED) {
                row.put("constructorForms", constructorCensus(production, origin));
            } else {
                row.put("sliceEdges", sliceEdgeCensus(production));
                row.put("sliceCycleBaselineEdges", CpArchitectureRules.sliceCycleBaselineEdges().size());
                row.put("sliceCycleReviewBy", CpArchitectureRules.SLICE_CYCLE_REVIEW_BY);
            }
            rules.add(row);
        }
        Map<String, Object> baseline = new LinkedHashMap<>();
        baseline.put("importedProductionClasses", production.size());
        baseline.put("controllers", production.stream().filter(CpArchitectureRules.CONTROLLERS)
                .map(type -> type.getName()).sorted().toList());
        baseline.put("applications", production.stream().filter(CpArchitectureRules.APPLICATIONS)
                .map(type -> type.getName()).sorted().toList());
        baseline.put("repositories", production.stream().filter(CpArchitectureRules.REPOSITORIES)
                .map(type -> type.getName()).sorted().toList());
        baseline.put("rules", rules);
        var ownership = new CpModuleAssignment();
        baseline.put("ownership", production.stream().map(type -> Map.of("type", type.getName(), "owner", ownership.ownerOf(type)))
                .sorted(java.util.Comparator.comparing(row -> row.get("type"))).toList());
        Map<String, Set<String>> ownerGraph = new TreeMap<>();
        for (var type : production) {
            String from = ownership.ownerOf(type);
            ownerGraph.computeIfAbsent(from, key -> new TreeSet<>());
            for (var dependency : type.getDirectDependenciesFromSelf()) {
                String to = ownership.ownerOf(dependency.getTargetClass());
                if (to != null && !from.equals(to)) {
                    ownerGraph.get(from).add(to);
                    ownerGraph.computeIfAbsent(to, key -> new TreeSet<>());
                }
            }
        }
        baseline.put("typeOwnerGraph", ownerGraph);
        baseline.put("stronglyConnectedTypeOwnerComponents", stronglyConnectedOwners(ownerGraph));
        var cycles = slices().assignedFrom(ownership).should().beFreeOfCycles().evaluate(production);
        baseline.put("ownerTypeCycleDiagnostics", cycles.getFailureReport().getDetails());
        baseline.put("cycleDiagnosticsAreTypeDependenciesNotProvenStateWriterCycles", true);
        baseline.put("cycleDetectionLimit", com.tngtech.archunit.ArchConfiguration.get()
                .getPropertyOrDefault("cycles.maxNumberToDetect", "library default"));
        Path report = buildReportDirectory().resolve("cp-architecture").resolve("baseline.json");
        Files.createDirectories(report.getParent());
        new ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(report.toFile(), baseline);
        System.out.println("CP architecture baseline: " + production.size() + " production classes; wrote "
                + report.toAbsolutePath());
    }
    @Test
    void everyDeclaredRuleHoldsOnProduction() {
        for (ArchRule rule : CpArchitectureRules.ALL) {
            var origin = CpArchitectureRules.CLASS_TARGETS.get(rule);
            long matched = production.stream().filter(origin).count();
            var result = CpArchitectureRules.forFullImport(rule).evaluate(production);
            var details = result.getFailureReport().getDetails();
            assertThat(details).as("rule [%s] (matched=%d production classes, empty selection is itself a"
                    + " violation): %s", rule.getDescription(), matched, details.stream().limit(10).toList())
                    .isEmpty();
            assertThat(matched).as("rule [%s] selects 0 production classes", rule.getDescription())
                    .isPositive();
        }
    }
    private static Path buildReportDirectory() {
        try {
            var location = CpArchitectureTest.class.getProtectionDomain().getCodeSource().getLocation();
            Path buildDir = Path.of(location.toURI()).getParent();
            return buildDir != null ? buildDir : Path.of(".");
        } catch (java.net.URISyntaxException ex) {
            throw new IllegalStateException("cannot resolve this class's code source location", ex);
        }
    }
    private static List<Map<String, Object>> constructorCensus(JavaClasses production,
            DescribedPredicate<JavaClass> origin) {
        return production.stream().filter(origin).map(type -> {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("class", type.getName());
            entry.put("constructors", type.getConstructors().size());
            entry.put("autowired", type.getConstructors().stream()
                    .filter(CpArchitectureRules.AUTOWIRED_CONSTRUCTOR).count());
            entry.put("form", CpArchitectureRules.injectionFormOf(type).name());
            return entry;
        }).sorted(java.util.Comparator.comparing(entry -> (String) entry.get("class"))).toList();
    }
    private static List<Map<String, Object>> sliceEdgeCensus(JavaClasses production) {
        var ownership = new CpModuleAssignment();
        Map<String, Set<String>> graph = new TreeMap<>();
        for (var type : production) {
            String from = ownership.ownerOf(type);
            if (from == null) {
                continue;
            }
            graph.computeIfAbsent(from, key -> new TreeSet<>());
            for (var dependency : type.getDirectDependenciesFromSelf()) {
                String to = ownership.ownerOf(dependency.getTargetClass());
                if (to != null && !to.equals(from)) {
                    graph.get(from).add(to);
                }
            }
        }
        Set<String> baseline = CpArchitectureRules.sliceCycleBaselineEdges();
        List<Map<String, Object>> edges = new ArrayList<>();
        int cycleClosing = 0;
        int whitelisted = 0;
        for (String from : graph.keySet()) {
            for (String to : graph.get(from)) {
                boolean closes = reaches(graph, to, from);
                boolean admitted = baseline.contains(from + "->" + to);
                if (closes) {
                    cycleClosing++;
                }
                if (admitted) {
                    whitelisted++;
                }
                Map<String, Object> edge = new LinkedHashMap<>();
                edge.put("edge", from + "->" + to);
                edge.put("closesCycle", closes);
                edge.put("inBaseline", admitted);
                edge.put("blocksBuild", closes && !admitted);
                edges.add(edge);
            }
        }
        System.out.println("CP slice graph: slices=" + graph.size() + " edges=" + edges.size()
                + " cycleClosing=" + cycleClosing + " whitelisted=" + whitelisted
                + " blocking=" + edges.stream().filter(edge -> Boolean.TRUE.equals(edge.get("blocksBuild"))).count()
                + " (baseline review by " + CpArchitectureRules.SLICE_CYCLE_REVIEW_BY + ")");
        return edges;
    }
    private static List<String> dependencyPairs(JavaClasses production,
            DescribedPredicate<JavaClass> origin, DescribedPredicate<JavaClass> target) {
        return production.stream().filter(origin)
                .flatMap(type -> type.getDirectDependenciesFromSelf().stream())
                .filter(dependency -> target.test(dependency.getTargetClass()))
                .map(dependency -> dependency.getOriginClass().getName() + " -> "
                        + dependency.getTargetClass().getName())
                .distinct().sorted().toList();
    }
    static List<List<String>> stronglyConnectedOwners(Map<String, Set<String>> graph) {
        Set<String> remaining = new TreeSet<>(graph.keySet());
        List<List<String>> groups = new ArrayList<>();
        while (!remaining.isEmpty()) {
            String first = remaining.iterator().next();
            List<String> component = remaining.stream()
                    .filter(node -> reaches(graph, first, node) && reaches(graph, node, first)).toList();
            remaining.removeAll(component);
            if (component.size() > 1) {
                groups.add(component);
            }
        }
        return groups;
    }
    private static boolean reaches(Map<String, Set<String>> graph, String from, String target) {
        Set<String> seen = new TreeSet<>();
        var pending = new ArrayDeque<String>();
        pending.add(from);
        while (!pending.isEmpty()) {
            String node = pending.removeFirst();
            if (node.equals(target)) {
                return true;
            }
            if (seen.add(node)) {
                pending.addAll(graph.getOrDefault(node, Set.of()));
            }
        }
        return false;
    }
    @Test
    void controllersDoNotDependOnControllers() {
        CpArchitectureRules.forFullImport(CpArchitectureRules.CONTROLLER_TO_CONTROLLER).check(production);
    }
    @Test
    void applicationsDoNotDependOnControllers() {
        CpArchitectureRules.forFullImport(CpArchitectureRules.APPLICATION_TO_CONTROLLER).check(production);
    }
    @Test
    void controllersDoNotDependOnRepositories() {
        CpArchitectureRules.forFullImport(CpArchitectureRules.CONTROLLER_TO_REPOSITORY).check(production);
    }
    @Test
    void readServiceStaysNonTransactional() {
        CpArchitectureRules.forFullImport(CpArchitectureRules.READ_SERVICE_IS_NOT_TRANSACTIONAL).check(production);
        CpArchitectureRules.forFullImport(CpArchitectureRules.READ_SERVICE_METHODS_ARE_NOT_TRANSACTIONAL)
                .check(production);
    }
    @Test
    void controllerRepositoryExemptionsAreEmpty() {
        assertThat(CpArchitectureRules.CONTROLLER_REPOSITORY_EXEMPTIONS)
                .as("BL-370: no controller→repository exemptions remain after S1")
                .isEmpty();
    }
    @Test
    void persistenceDoesNotDependOnControllers() {
        CpArchitectureRules.forFullImport(CpArchitectureRules.PERSISTENCE_TO_CONTROLLER).check(production);
    }
}
