package com.cc01cc.p.xihe.cp.policy;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

public class HardGuard {
    public enum Kind {
        PATH_ESCAPE(true),
        SANDBOX_ESCAPE(false),
        CREDENTIAL_EXFILTRATION(true),
        OBJECT_MISMATCH(true),
        CRITICAL_PATH_DELETION(true);
        private final boolean enforceableHere;
        Kind(boolean enforceableHere) {
            this.enforceableHere = enforceableHere;
        }
        public boolean enforceableHere() {
            return enforceableHere;
        }
    }
    public record HardDeny(Kind kind, String reason) {}
    private static final Set<String> CRITICAL_SEGMENTS = Set.of(".git", ".xihe-shadow", ".xihe-data");
    private static final List<Pattern> CREDENTIAL_PATTERNS = List.of(
            Pattern.compile("-----BEGIN"),
            Pattern.compile("AKIA[0-9A-Z]{16}"),
            Pattern.compile("ghp_[A-Za-z0-9]{36}"),
            Pattern.compile("sk-[A-Za-z0-9_-]{20,}"));
    private static final Set<String> WORKSPACE_FILE_TOOLS = Set.of(
            "read_file", "read_file_range", "list_directory", "glob", "grep", "get_file_info",
            "watch_directory", "extract_pdf_text", "write_file", "edit_file", "delete_file",
            "delete_directory", "move_file", "copy_file", "mkdir", "apply_patch");
    static Set<String> workspaceFileTools() {
        return WORKSPACE_FILE_TOOLS;
    }
    public Optional<HardDeny> checkWorkspaceResources(String toolName, List<String> resources) {
        if (PolicyResourceExtractor.hasInvalidResource(resources)) {
            return Optional.of(new HardDeny(Kind.PATH_ESCAPE, "resource scope could not be safely extracted"));
        }
        if (!WORKSPACE_FILE_TOOLS.contains(toolName) || resources == null) {
            return Optional.empty();
        }
        for (String resource : resources) {
            if (resource == null || resource.isBlank() || "*".equals(resource)) {
                if ("apply_patch".equals(toolName)) {
                    return Optional.of(new HardDeny(Kind.PATH_ESCAPE, "patch paths are required for workspace scope"));
                }
                continue;
            }
            if (!ResourceNamespaces.isPathResource(resource)) {
                continue;
            }
            String normalized = resource.replace('\\', '/');
            if (normalized.startsWith("/") || normalized.matches("^[A-Za-z]:.*")) {
                return Optional.of(new HardDeny(Kind.PATH_ESCAPE, "file resource must be workspace-relative"));
            }
            for (String segment : normalized.split("/", -1)) {
                if ("..".equals(segment)) {
                    return Optional.of(new HardDeny(Kind.PATH_ESCAPE, "file resource escapes workspace"));
                }
            }
        }
        return Optional.empty();
    }
    public Optional<HardDeny> check(PolicyRequest request) {
        if (request == null) {
            return Optional.of(new HardDeny(Kind.OBJECT_MISMATCH, "empty request"));
        }
        boolean deletion = request.actionClasses().contains(ToolFaceRegistry.ACTION_DELETE);
        for (String resource : request.resources()) {
            if (resource == null || resource.isBlank()) {
                continue;
            }
            String normalized = resource.replace('\\', '/').toLowerCase();
            boolean pathShaped = ResourceNamespaces.isPathResource(resource);
            if (pathShaped && normalized.contains("..") && normalized.contains("/")) {
                return Optional.of(new HardDeny(Kind.PATH_ESCAPE, "resource escapes workspace: " + resource));
            }
            if (deletion && pathShaped) {
                for (String segment : normalized.split("/", -1)) {
                    if (CRITICAL_SEGMENTS.contains(segment)) {
                        return Optional.of(new HardDeny(Kind.CRITICAL_PATH_DELETION,
                                "critical path is protected from irreversible deletion: " + resource));
                    }
                }
            }
            for (Pattern pattern : CREDENTIAL_PATTERNS) {
                if (pattern.matcher(resource).find()) {
                    return Optional.of(new HardDeny(Kind.CREDENTIAL_EXFILTRATION,
                            "credential-like material detected in arguments"));
                }
            }
        }
        return Optional.empty();
    }
}
