package com.cc01cc.p.xihe.cp.architecture;

import com.cc01cc.p.xihe.cp.chat.ChatRunReadService;
import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaConstructor;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import com.tngtech.archunit.library.dependencies.SliceAssignment;
import com.tngtech.archunit.library.dependencies.SliceIdentifier;
import com.tngtech.archunit.library.dependencies.SliceRule;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.repository.Repository;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

final class CpArchitectureRules {
    static final DescribedPredicate<JavaClass> CONTROLLERS =
            DescribedPredicate.describe("HTTP controllers", type ->
                    !type.isAnnotation()
                            && (type.isAnnotatedWith("org.springframework.web.bind.annotation.RestController")
                            || type.isAnnotatedWith("org.springframework.stereotype.Controller")
                            || type.isMetaAnnotatedWith("org.springframework.stereotype.Controller")));
    static final DescribedPredicate<JavaClass> REPOSITORIES =
            DescribedPredicate.describe("Spring Data repositories", type ->
                    type.isInterface() && type.isAssignableTo(Repository.class));
    static final DescribedPredicate<JavaClass> APPLICATIONS =
            DescribedPredicate.describe("application services", type ->
                    !type.isAnnotation() && !CONTROLLERS.test(type) && !REPOSITORIES.test(type)
                            && (type.isAnnotatedWith("org.springframework.stereotype.Service")
                            || type.isAnnotatedWith("org.springframework.stereotype.Component")
                            || type.isMetaAnnotatedWith("org.springframework.stereotype.Component")
                            || type.getSimpleName().endsWith("Service")));
    static final DescribedPredicate<JavaClass> PERSISTENCE =
            DescribedPredicate.describe("JPA persistence types and repositories", type ->
                    !type.isAnnotation()
                            && (type.isAnnotatedWith("jakarta.persistence.Entity")
                            || type.isAnnotatedWith("jakarta.persistence.Embeddable")
                            || type.isAnnotatedWith("jakarta.persistence.MappedSuperclass")
                            || type.isAnnotatedWith("jakarta.persistence.Converter")
                            || REPOSITORIES.test(type)));
    static final ArchRule CONTROLLER_TO_CONTROLLER = noClasses().that(CONTROLLERS)
            .should().dependOnClassesThat(CONTROLLERS)
            .as("Controllers must not depend on other Controllers");
    static final ArchRule APPLICATION_TO_CONTROLLER = noClasses().that(APPLICATIONS)
            .should().dependOnClassesThat(CONTROLLERS)
            .as("Application services must not depend on Controllers");
    static final List<String> CONTROLLER_REPOSITORY_EXEMPTIONS = List.of();
    static final ArchRule CONTROLLER_TO_REPOSITORY = noClasses().that(CONTROLLERS)
            .should().dependOnClassesThat(REPOSITORIES)
            .as("Controllers must not depend on JPA repositories");
    static final ArchRule READ_SERVICE_IS_NOT_TRANSACTIONAL = noClasses()
            .that().areAssignableTo(ChatRunReadService.class)
            .should().beAnnotatedWith(org.springframework.transaction.annotation.Transactional.class)
            .as("BL-370: ChatRunReadService must not be @Transactional (owner/session check ordering)");
    static final ArchRule READ_SERVICE_METHODS_ARE_NOT_TRANSACTIONAL = noMethods()
            .that().areDeclaredIn(ChatRunReadService.class)
            .should().beAnnotatedWith(org.springframework.transaction.annotation.Transactional.class)
            .as("BL-370: ChatRunReadService methods must not be @Transactional (owner/session check ordering)");
    static final ArchRule PERSISTENCE_TO_CONTROLLER = noClasses().that(PERSISTENCE)
            .should().dependOnClassesThat(CONTROLLERS)
            .as("Persistence must not depend on HTTP Controllers");
    static final DescribedPredicate<JavaClass> CP_BUSINESS_PACKAGES =
            DescribedPredicate.describe("CP business packages (cp.* except cp.crypto.*)",
                    type -> type.getPackageName().startsWith("com.cc01cc.p.xihe.cp.")
                            && !type.getPackageName().startsWith("com.cc01cc.p.xihe.cp.crypto."));
    static final DescribedPredicate<JavaClass> CRYPTO_TECHNICAL_FACILITY =
            DescribedPredicate.describe("crypto technical facility", type -> {
                String packageName = type.getPackageName();
                return packageName.equals("com.cc01cc.p.xihe.cp.crypto")
                        || packageName.startsWith("com.cc01cc.p.xihe.cp.crypto.");
            });
    static final DescribedPredicate<JavaClass> READ_SERVICE_TYPES =
            DescribedPredicate.describe("read services (assignable to ChatRunReadService)",
                    type -> type.isAssignableTo(ChatRunReadService.class));
    static final DescribedPredicate<JavaClass> CP_SLICE_OWNED_CLASSES =
            DescribedPredicate.describe("classes owned by a CP capability slice",
                    type -> new CpModuleAssignment().ownerOf(type) != null);
    static DescribedPredicate<JavaClass> ownedBySlice(String owner) {
        return ownedBySlice(owner, new CpModuleAssignment());
    }
    static DescribedPredicate<JavaClass> ownedBySlice(String owner, CpModuleAssignment assignment) {
        return DescribedPredicate.describe("is owned by slice " + owner,
                type -> owner.equals(assignment.ownerOf(type)));
    }
    static ArchRule sliceMustNotDependOnSlice(String from, String to) {
        return noClasses().that(ownedBySlice(from))
                .should().dependOnClassesThat(ownedBySlice(to));
    }
    static final ArchRule SKILL_SLICE_MUST_NOT_DEPEND_ON_CONTEXT_SLICE =
            sliceMustNotDependOnSlice("skill", "context")
                    .as("Slice skill must not depend on slice context (SkillImportValidator keeps its path rules"
                            + " local; the reverse edge context -> skill already exists, so this direction is the"
                            + " one that can stay free)");
    static final DescribedPredicate<JavaClass> AUDIT_UPPER_FORBIDDEN =
            ownedBySlice("auth").or(ownedBySlice("chat"));
    static final ArchRule AUDIT_SLICE_MUST_NOT_DEPEND_ON_AUTH_OR_CHAT =
            noClasses().that(ownedBySlice("audit"))
                    .should().dependOnClassesThat(AUDIT_UPPER_FORBIDDEN)
                    .as("Foundation slice audit must not depend on auth or chat");
    static final DescribedPredicate<JavaClass> EVENT_OR_LLM =
            ownedBySlice("event").or(ownedBySlice("llm"));
    static final DescribedPredicate<JavaClass> CHAT_OR_WORKSPACE =
            ownedBySlice("chat").or(ownedBySlice("workspace"));
    static final ArchRule FOUNDATION_EVENT_AND_LLM_STAY_BELOW_ORCHESTRATION =
            noClasses().that(EVENT_OR_LLM)
                    .should().dependOnClassesThat(CHAT_OR_WORKSPACE)
                    .as("Lower-layer event and llm slices must not depend on chat or workspace");
    static final String SLICE_CYCLE_REVIEW_BY = "2026-12-31";
    record SliceCycleBaselineEntry(String from, Set<String> to, String reviewBy) { }
    static final List<SliceCycleBaselineEntry> CP_SLICE_CYCLE_BASELINE = List.of(
            entry("agent", "chat", "config", "policy", "principal"),
            entry("audit", "config"),
            entry("auth", "audit", "config", "policy", "workspace"),
            entry("chat", "audit", "auth", "checkpoint", "config", "context", "event", "files", "mcp",
                    "operation", "plugin", "policy", "principal", "provider", "runtime", "scheduled", "skill",
                    "status", "usage", "workspace"),
            entry("checkpoint", "audit", "chat", "config", "context", "runtime", "workspace"),
            entry("config", "audit", "auth", "chat", "context", "files", "mcp", "plugin", "policy",
                    "principal", "provider", "workspace"),
            entry("context", "chat", "config", "policy", "principal", "provider", "runtime", "skill", "usage"),
            entry("calendar", "config"),
            entry("credentials", "audit", "config", "policy"),
            entry("event", "config"),
            entry("files", "chat", "config", "policy", "provider", "runtime", "workspace"),
            entry("importjob", "config", "runtime", "workspace"),
            entry("instance", "auth", "config", "credentials", "policy"),
            entry("mcp", "audit", "chat", "config", "credentials", "operation", "plugin", "policy", "principal",
                    "runtime", "skill", "status", "workspace"),
            entry("operation", "config", "runtime", "workspace"),
            entry("plugin", "audit", "chat", "config", "event", "mcp", "policy"),
            entry("policy", "audit", "auth", "chat", "config", "credentials", "instance", "mcp", "principal", "provider",
                    "workspace"),
            entry("principal", "audit", "auth", "chat", "config", "credentials", "policy", "provider", "skill",
                    "workspace"),
            entry("provider", "auth", "chat", "config", "credentials", "policy", "workspace"),
            entry("runtime", "config", "event", "importjob", "workspace"),
            entry("scheduled", "audit", "auth", "chat", "config", "event", "policy", "principal",
                    "workspace"),
            entry("skill", "auth", "chat", "config", "policy", "principal", "workspace"),
            entry("status", "files"),
            entry("telemetry", "config"),
            entry("usage", "chat", "config", "context"),
            entry("workspace", "audit", "auth", "chat", "config", "event", "operation", "policy", "principal",
                    "runtime"));
    private static SliceCycleBaselineEntry entry(String from, String... to) {
        return new SliceCycleBaselineEntry(from, Set.of(to), SLICE_CYCLE_REVIEW_BY);
    }
    static Set<String> sliceCycleBaselineEdges() {
        Set<String> edges = new LinkedHashSet<>();
        for (SliceCycleBaselineEntry item : CP_SLICE_CYCLE_BASELINE) {
            for (String to : item.to().stream().sorted().toList()) {
                edges.add(item.from() + "->" + to);
            }
        }
        return Collections.unmodifiableSet(edges);
    }
    static final int SLICE_CYCLE_BASELINE_EDGE_COUNT = 149;
    static SliceRule sliceCyclesFreeFrom(SliceAssignment assignment, List<SliceCycleBaselineEntry> baseline) {
        SliceRule rule = slices().assignedFrom(assignment).should().beFreeOfCycles();
        for (SliceCycleBaselineEntry item : baseline) {
            for (String to : item.to()) {
                rule = rule.ignoreDependency(assignedToSlice(assignment, item.from()),
                        assignedToSlice(assignment, to));
            }
        }
        return rule;
    }
    static DescribedPredicate<JavaClass> assignedToSlice(SliceAssignment assignment, String slice) {
        return DescribedPredicate.describe("is assigned to slice " + slice,
                type -> SliceIdentifier.of(slice).equals(assignment.getIdentifierOf(type)));
    }
    static final ArchRule CP_SLICE_GRAPH_HAS_NO_CYCLES_OUTSIDE_BASELINE =
            sliceCyclesFreeFrom(new CpModuleAssignment(), CP_SLICE_CYCLE_BASELINE)
                    .as("CP capability slices must stay free of cycles outside the explicit task-132 baseline"
                            + " (a new cycle whose edges are all outside the baseline is a build failure;"
                            + " the skill -> context edge is banned by"
                            + " SKILL_SLICE_MUST_NOT_DEPEND_ON_CONTEXT_SLICE, not by this rule)");
    static final ArchRule TECHNICAL_FACILITY_STAYS_LOWER = noClasses().that(CRYPTO_TECHNICAL_FACILITY)
            .should().dependOnClassesThat(CP_BUSINESS_PACKAGES)
            .as("Technical facility packages (crypto) must not depend on CP business packages");
    static final ArchRule REPOSITORY_STAYS_BELOW_SERVICES = noClasses().that(REPOSITORIES)
            .should().dependOnClassesThat(APPLICATIONS)
            .as("JPA repositories must not depend on application services");
    static final DescribedPredicate<JavaClass> SPRING_BEAN_CANDIDATES =
            DescribedPredicate.describe("Spring bean candidates (@Component stereotype closure)", type ->
                    !type.isAnnotation() && !type.isInterface() && !type.isRecord()
                            && !type.getModifiers().contains(JavaModifier.ABSTRACT)
                            && (type.isAnnotatedWith("org.springframework.stereotype.Component")
                            || type.isMetaAnnotatedWith("org.springframework.stereotype.Component")));
    static final DescribedPredicate<JavaClass> AMBIGUOUS_CTOR_BEAN_CANDIDATES =
            DescribedPredicate.describe("Spring bean candidates with more than one instantiable constructor",
                    type -> SPRING_BEAN_CANDIDATES.test(type) && type.getConstructors().size() > 1);
    static final DescribedPredicate<JavaConstructor> AUTOWIRED_CONSTRUCTOR =
            DescribedPredicate.describe("is annotated with @Autowired",
                    constructor -> constructor.isAnnotatedWith(Autowired.class));
    enum ConstructorInjectionForm {
        SINGLE_CANDIDATE,
        EXPLICIT_AUTOWIRED,
        PUBLIC_NO_ARG_FALLBACK,
        AMBIGUOUS
    }
    static ConstructorInjectionForm injectionFormOf(JavaClass type) {
        if (type.getConstructors().size() <= 1) {
            return ConstructorInjectionForm.SINGLE_CANDIDATE;
        }
        long autowired = type.getConstructors().stream().filter(AUTOWIRED_CONSTRUCTOR).count();
        if (autowired == 1L) {
            return ConstructorInjectionForm.EXPLICIT_AUTOWIRED;
        }
        if (autowired > 1L) {
            return ConstructorInjectionForm.AMBIGUOUS;
        }
        boolean publicNoArg = type.getConstructors().stream()
                .anyMatch(constructor -> constructor.getRawParameterTypes().isEmpty()
                        && constructor.getModifiers().contains(JavaModifier.PUBLIC));
        return publicNoArg ? ConstructorInjectionForm.PUBLIC_NO_ARG_FALLBACK
                : ConstructorInjectionForm.AMBIGUOUS;
    }
    static final ArchCondition<JavaClass> HAVE_EXPLICIT_AUTOWIRED_OR_PUBLIC_NO_ARG_CONSTRUCTOR =
            new ArchCondition<JavaClass>("declare exactly one @Autowired constructor, or expose a public "
                    + "no-arg constructor for Spring's documented no-arg fallback") {
                @Override
                public void check(JavaClass type, ConditionEvents events) {
                    if (injectionFormOf(type) != ConstructorInjectionForm.AMBIGUOUS) {
                        return;
                    }
                    long autowired = type.getConstructors().stream().filter(AUTOWIRED_CONSTRUCTOR).count();
                    String reason = autowired == 0L
                            ? "no @Autowired constructor and no public no-arg fallback"
                            : autowired + " constructors annotated @Autowired (must be exactly one)";
                    String message = String.format("%s declares %d constructors with %s - Spring cannot choose"
                                    + " an injection constructor (add @Autowired to exactly one of them)",
                            type.getName(), type.getConstructors().size(), reason);
                    events.add(SimpleConditionEvent.violated(type, message));
                }
            };
    static final ArchRule SPRING_BEAN_WITH_MULTIPLE_CONSTRUCTORS_NEEDS_EXPLICIT_AUTOWIRED =
            classes().that(AMBIGUOUS_CTOR_BEAN_CANDIDATES)
                    .should(HAVE_EXPLICIT_AUTOWIRED_OR_PUBLIC_NO_ARG_CONSTRUCTOR)
                    .as("Spring bean candidates with multiple constructors must declare exactly one @Autowired"
                            + " constructor, or expose a public no-arg constructor (task-122 / D-1535)");
    static final Map<ArchRule, DescribedPredicate<JavaClass>> CLASS_TARGETS = classTargets();
    private static Map<ArchRule, DescribedPredicate<JavaClass>> classTargets() {
        Map<ArchRule, DescribedPredicate<JavaClass>> targets = new LinkedHashMap<>();
        targets.put(CONTROLLER_TO_CONTROLLER, CONTROLLERS);
        targets.put(APPLICATION_TO_CONTROLLER, APPLICATIONS);
        targets.put(CONTROLLER_TO_REPOSITORY, CONTROLLERS);
        targets.put(PERSISTENCE_TO_CONTROLLER, PERSISTENCE);
        targets.put(TECHNICAL_FACILITY_STAYS_LOWER, CRYPTO_TECHNICAL_FACILITY);
        targets.put(REPOSITORY_STAYS_BELOW_SERVICES, REPOSITORIES);
        targets.put(READ_SERVICE_IS_NOT_TRANSACTIONAL, READ_SERVICE_TYPES);
        targets.put(SPRING_BEAN_WITH_MULTIPLE_CONSTRUCTORS_NEEDS_EXPLICIT_AUTOWIRED,
                AMBIGUOUS_CTOR_BEAN_CANDIDATES);
        targets.put(CP_SLICE_GRAPH_HAS_NO_CYCLES_OUTSIDE_BASELINE, CP_SLICE_OWNED_CLASSES);
        targets.put(SKILL_SLICE_MUST_NOT_DEPEND_ON_CONTEXT_SLICE, ownedBySlice("skill"));
        targets.put(AUDIT_SLICE_MUST_NOT_DEPEND_ON_AUTH_OR_CHAT, ownedBySlice("audit"));
        targets.put(FOUNDATION_EVENT_AND_LLM_STAY_BELOW_ORCHESTRATION, EVENT_OR_LLM);
        return Collections.unmodifiableMap(targets);
    }
    static final Map<ArchRule, DescribedPredicate<JavaClass>> DEPENDENCY_TARGETS = dependencyTargets();
    private static Map<ArchRule, DescribedPredicate<JavaClass>> dependencyTargets() {
        Map<ArchRule, DescribedPredicate<JavaClass>> targets = new LinkedHashMap<>();
        targets.put(CONTROLLER_TO_CONTROLLER, CONTROLLERS);
        targets.put(APPLICATION_TO_CONTROLLER, CONTROLLERS);
        targets.put(CONTROLLER_TO_REPOSITORY, REPOSITORIES);
        targets.put(PERSISTENCE_TO_CONTROLLER, CONTROLLERS);
        targets.put(TECHNICAL_FACILITY_STAYS_LOWER, CP_BUSINESS_PACKAGES);
        targets.put(REPOSITORY_STAYS_BELOW_SERVICES, APPLICATIONS);
        targets.put(SKILL_SLICE_MUST_NOT_DEPEND_ON_CONTEXT_SLICE, ownedBySlice("context"));
        targets.put(AUDIT_SLICE_MUST_NOT_DEPEND_ON_AUTH_OR_CHAT, AUDIT_UPPER_FORBIDDEN);
        targets.put(FOUNDATION_EVENT_AND_LLM_STAY_BELOW_ORCHESTRATION, CHAT_OR_WORKSPACE);
        return Collections.unmodifiableMap(targets);
    }
    static ArchRule forFullImport(ArchRule rule) {
        return rule.allowEmptyShould(false);
    }
    static ArchRule forProbeSubset(ArchRule rule) {
        return rule.allowEmptyShould(true);
    }
    static final List<ArchRule> ALL = List.of(CONTROLLER_TO_CONTROLLER, APPLICATION_TO_CONTROLLER,
            CONTROLLER_TO_REPOSITORY, PERSISTENCE_TO_CONTROLLER,
            TECHNICAL_FACILITY_STAYS_LOWER, REPOSITORY_STAYS_BELOW_SERVICES,
            SPRING_BEAN_WITH_MULTIPLE_CONSTRUCTORS_NEEDS_EXPLICIT_AUTOWIRED,
            CP_SLICE_GRAPH_HAS_NO_CYCLES_OUTSIDE_BASELINE,
            SKILL_SLICE_MUST_NOT_DEPEND_ON_CONTEXT_SLICE,
            AUDIT_SLICE_MUST_NOT_DEPEND_ON_AUTH_OR_CHAT,
            FOUNDATION_EVENT_AND_LLM_STAY_BELOW_ORCHESTRATION);
    private CpArchitectureRules() { }
}
