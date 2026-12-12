package com.cc01cc.p.xihe.cp.support;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkspaceLessSessionScopeScanTest {
    private static final Path MAIN_SOURCES = Path.of("src/main/java/com/cc01cc/p/xihe/cp");
    private static final List<Path> SCAN_ROOTS = serviceScanRoots();
    private static final Map<String, String> ALLOWLIST = new LinkedHashMap<>();
    static {
        ALLOWLIST.put("principal/service/AgentPrincipalService.java",
                "instance-scope agent-principal admin: grants/role materialization for admin faces");
        ALLOWLIST.put("principal/service/AgentPrincipalSkillBindingService.java",
                "instance-scope skill binding administration (admin face, not chat path)");
        ALLOWLIST.put("principal/service/AgentPrincipalPresetBindingService.java",
                "instance-scope role binding administration (admin face, not chat path)");
        ALLOWLIST.put("policy/AccessScopeResolver.java",
                "resolves the scope of an authenticated request; instance is the explicit fallback axis");
        ALLOWLIST.put("policy/BindingAdminService.java",
                "instance binding administration: manages instance-scope grants");
        ALLOWLIST.put("policy/GrantPresetAdminService.java",
                "instance role administration: manages instance-scope roles");
        ALLOWLIST.put("policy/PresetGrantMaterializer.java",
                "materializes instance-scope grants for the role/binding admin faces");
        ALLOWLIST.put("workspace/service/AnnouncementService.java",
                "instance-announcement publish gate: admin face, not the pure-chat path");
        ALLOWLIST.put("principal/service/PrincipalBindingSupport.java",
                "agent-binding admin: template grantability at the instance target axis, not the chat path");
    }
    private static final Map<String, Pattern> FORBIDDEN_FORMS = new LinkedHashMap<>();
    static {
        FORBIDDEN_FORMS.put("access-scope-instance", Pattern.compile("AccessScope\\.instance\\s*\\(\\s*\\)"));
        FORBIDDEN_FORMS.put("instance-scope-constant", Pattern.compile("\\bINSTANCE_SCOPE\\b"));
        FORBIDDEN_FORMS.put("instance-admin-branch", Pattern.compile("\\bisInstanceAdmin\\b"));
        FORBIDDEN_FORMS.put("role-admin-check",
                Pattern.compile("\\bROLE_ADMIN\\b|\\bhasRole\\s*\\(\\s*[\"']ADMIN"));
    }
    @Test
    void workspaceLessPathHasNoInstanceOrGrantPresetAdminFallback() throws IOException {
        List<String> hits = scan(SCAN_ROOTS);
        System.out.println("[plan-0704] enforced instance-fallback scan: hits=" + hits.size()
                + " allowlisted=" + ALLOWLIST.size());
        hits.forEach(hit -> System.out.println("  " + hit));
        List<String> violations = hits.stream()
                .filter(hit -> ALLOWLIST.keySet().stream().noneMatch(hit::startsWith))
                .toList();
        assertEquals(List.of(), violations,
                "pure-chat path must not use instance-scope/role-admin fallbacks: " + violations);
        assertTrue(hits.stream().noneMatch(hit -> hit.startsWith("chat/")),
                "chat/ must have zero forbidden forms: " + hits);
        assertEquals(9, ALLOWLIST.size(),
                "allowlist is the audited D-711 files plus the announcement and agent-binding admin faces");
        assertTrue(ALLOWLIST.values().stream().noneMatch(String::isBlank),
                "every allowlist entry needs a line-level reason");
    }
    @Test
    void detectorCatchesSyntheticForbiddenForms() {
        List<String> hits = scanSource("synthetic/Probe.java", String.join("\n",
                "AccessScope.instance();",
                "return AccessScope.INSTANCE_SCOPE;",
                "if (auth.isInstanceAdmin(user)) { return true; }",
                "if (hasRole(\"ADMIN\")) { return true; }",
                "if (\"ROLE_ADMIN\".equals(role)) { return true; }"));
        for (String form : FORBIDDEN_FORMS.keySet()) {
            String expected = "[" + form + "]";
            assertTrue(hits.stream().anyMatch(hit -> hit.contains(expected)),
                    "detector missed " + form + ": " + hits);
        }
        assertFalse(hits.isEmpty(), "synthetic probe must produce hits");
    }
    private static List<String> scan(List<Path> roots) throws IOException {
        List<String> hits = new ArrayList<>();
        for (Path root : roots) {
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                    String relative = MAIN_SOURCES.relativize(file).toString().replace('\\', '/');
                    hits.addAll(scanSource(relative, Files.readString(file, StandardCharsets.UTF_8)));
                }
            }
        }
        return hits;
    }
    private static List<Path> serviceScanRoots() {
        List<Path> roots = new ArrayList<>();
        roots.add(MAIN_SOURCES.resolve("chat"));
        try (Stream<Path> slices = Files.list(MAIN_SOURCES)) {
            slices.filter(Files::isDirectory)
                    .map(slice -> slice.resolve("service"))
                    .filter(Files::isDirectory)
                    .sorted()
                    .forEach(roots::add);
        } catch (IOException failure) {
            throw new IllegalStateException("cannot enumerate CP service roots under "
                    + MAIN_SOURCES.toAbsolutePath(), failure);
        }
        return List.copyOf(roots);
    }
    private static List<String> scanSource(String relative, String source) {
        List<String> hits = new ArrayList<>();
        String[] lines = source.split("\\n", -1);
        for (String form : FORBIDDEN_FORMS.keySet()) {
            Pattern pattern = FORBIDDEN_FORMS.get(form);
            for (int index = 0; index < lines.length; index++) {
                String line = stripComment(lines[index]);
                if (!line.isBlank() && pattern.matcher(line).find()) {
                    hits.add(relative + ":" + (index + 1) + " [" + form + "] " + line.trim());
                }
            }
        }
        return hits;
    }
    private static String stripComment(String line) {
        int lineComment = line.indexOf("//");
        if (lineComment >= 0) {
            return line.substring(0, lineComment);
        }
        String trimmed = line.trim();
        if (trimmed.startsWith("/*") || trimmed.startsWith("*")) {
            return "";
        }
        return line;
    }
}
