package com.cc01cc.p.xihe.cp.audit;

import static org.assertj.core.api.Assertions.assertThat;
import com.tngtech.archunit.core.domain.JavaCall;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

class AuditEntryPointInventoryTest {
    private static final String[] WRITE_ENTRY_POINTS = {
            "record",
            "recordConfigExport",
            "recordCredentialEvent",
            "recordCredentialRotation",
            "recordAuthEvent",
            "recordDurableChange",
            "recordInstanceDurableChange"
    };
    private static Path outputDirectory() throws java.net.URISyntaxException {
        String override = System.getProperty("xihe.audit.inventory.dir");
        if (override != null && !override.isBlank()) {
            return Path.of(override);
        }
        var location = AuditEntryPointInventoryTest.class.getProtectionDomain().getCodeSource().getLocation();
        Path buildDir = Path.of(location.toURI()).getParent();
        return buildDir != null ? buildDir : Path.of(".");
    }
    private static final String[] NON_WRITE_PUBLIC_METHODS = {
            "getRecentRecords", // read face: query the audit table
            "escapeField"       // task-598: static value escaper (task-575), neither writes nor reads a row
    };
    @Test
    void auditWriteEntryPointsAreEnumeratedFromTheClassNotFromAGrepList()
            throws IOException, java.net.URISyntaxException {
        JavaClasses classes = new ClassFileImporter()
                .withImportOption(new ImportOption.DoNotIncludeTests())
                .importPackages("com.cc01cc.p.xihe.cp");
        JavaClass auditLogger = classes.get(AuditLogger.class);
        Map<String, Integer> callSites = new TreeMap<>();
        Map<String, String> callers = new TreeMap<>();
        for (String entry : WRITE_ENTRY_POINTS) {
            callSites.put(entry, 0);
            callers.put(entry, "");
        }
        java.util.Set<String> declaredPublicMethods = new java.util.HashSet<>();
        for (JavaMethod method : auditLogger.getMethods()) {
            if (method.getModifiers().contains(com.tngtech.archunit.core.domain.JavaModifier.PUBLIC)) {
                declaredPublicMethods.add(method.getName());
            }
        }
        int foreign = 0;
        java.util.Set<String> foreignNames = new java.util.TreeSet<>();
        for (JavaClass javaClass : classes) {
            if (javaClass.getName().equals(AuditLogger.class.getName())) {
                continue;
            }
            for (JavaCall<?> call : javaClass.getMethodCallsFromSelf()) {
                String owner = call.getTarget().getOwner().getName();
                if (!owner.equals(AuditLogger.class.getName())) {
                    continue;
                }
                String name = call.getTarget().getName();
                if (!callSites.containsKey(name)) {
                    if (java.util.Arrays.asList(NON_WRITE_PUBLIC_METHODS).contains(name)) {
                        continue; // declared non-write face, not a write entry point
                    }
                    if (!declaredPublicMethods.contains(name)) {
                        continue; // task-598: a non-public method cannot be an entry point
                    }
                    foreign++;
                    foreignNames.add(name + " <- " + javaClass.getSimpleName() + ":"
                            + call.getSourceCodeLocation().getLineNumber());
                    continue;
                }
                callSites.merge(name, 1, Integer::sum);
                callers.merge(name, javaClass.getSimpleName() + ":" + call.getSourceCodeLocation().getLineNumber() + ";", String::concat);
            }
        }
        java.util.Set<String> registered = new java.util.HashSet<>(java.util.Arrays.asList(WRITE_ENTRY_POINTS));
        registered.addAll(java.util.Arrays.asList(NON_WRITE_PUBLIC_METHODS));
        assertThat(declaredPublicMethods).as(
                "every public method of AuditLogger must be registered as a write entry point or as a"
                        + " declared non-write face (task-598: escapeField turned this red for exactly"
                        + " that reason). THIS RED IS CORRECT: it means a new public method escaped the"
                        + " inventory, not that the gate is broken -- register it above")
                .isSubsetOf(registered);
        assertThat(registered).as("registered methods actually exist on AuditLogger")
                .isSubsetOf(declaredPublicMethods);
        StringBuilder json = new StringBuilder("{\n");
        int total = 0;
        for (Map.Entry<String, Integer> e : callSites.entrySet()) {
            total += e.getValue();
            json.append("  \"").append(e.getKey()).append("\": ").append(e.getValue())
                    .append(",\n");
        }
        json.append("  \"_total\": ").append(total).append(",\n");
        json.append("  \"_foreignEntryPoints\": ").append(foreign).append("\n}\n");
        Path outputDir = outputDirectory();
        Files.createDirectories(outputDir);
        Path out = outputDir.resolve("audit-entry-points.json");
        Files.writeString(out, json.toString(), StandardCharsets.UTF_8);
        System.out.println("wrote " + out.toAbsolutePath());
        Path detail = outputDir.resolve("audit-entry-points-callers.txt");
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : callers.entrySet()) {
            sb.append(e.getKey()).append(" => ").append(e.getValue()).append('\n');
        }
        Files.writeString(detail, sb.toString(), StandardCharsets.UTF_8);
        System.out.println("wrote " + detail.toAbsolutePath());
        assertThat(total).as("total audit call sites resolved by receiver type").isPositive();
        assertThat(foreign).as("calls to AuditLogger methods outside the write entry-point list: %s",
                foreignNames).isZero();
    }
}
