package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.entity.Workspace;
import com.cc01cc.p.xihe.cp.entity.WorkspaceRoot;
import com.cc01cc.p.xihe.cp.policy.PathKey;
import com.cc01cc.p.xihe.cp.service.workspace.WorkspaceEnvDeclaration;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.Optional;

/**
 * WorkspaceCreationSupport — split out of {@link WorkspaceService} (task-1266 第 1 波 1b).
 *
 * <p>Behavior-neutral move: repositories, transaction boundaries and error codes stay owned by
 * the core service; this class reaches them through {@code s}.</p>
 */
class WorkspaceCreationSupport {
    private final WorkspaceService s;

    WorkspaceCreationSupport(WorkspaceService s) {
        this.s = s;
    }

    public Workspace createWorkspace(String name, String description, String ownerId,
            String profile, String image, String storageMode, String hostPath,
            String executionMode, String idempotencyKey) {
        return createWorkspace(name, description, ownerId, profile, image,
                storageMode, hostPath, null, executionMode, idempotencyKey, null);
    }

    public Workspace createWorkspace(String name, String description, String ownerId,
            String profile, String image, String storageMode, String hostPath,
            List<Map<String, String>> roots, String executionMode, String idempotencyKey) {
        return createWorkspace(name, description, ownerId, profile, image, storageMode, hostPath,
                roots, executionMode, idempotencyKey, null);
    }

    public Workspace createWorkspace(String name, String description, String ownerId,
            String profile, String image, String storageMode, String hostPath,
            String executionMode, String idempotencyKey, WorkspaceEnvDeclaration runtimeEnv) {
        return createWorkspace(name, description, ownerId, profile, image, storageMode, hostPath,
                null, null, executionMode, idempotencyKey, runtimeEnv);
    }

    public Workspace createWorkspace(String name, String description, String ownerId,
            String profile, String image, String storageMode, String hostPath,
            List<Map<String, String>> roots, String executionMode, String idempotencyKey,
            WorkspaceEnvDeclaration runtimeEnv) {
        return createWorkspace(name, description, ownerId, profile, image, storageMode, hostPath,
                roots, null, executionMode, idempotencyKey, runtimeEnv);
    }

    /**
     * task-2088: the explicit default-root surface. A multi-root workspace must name the default by
     * path; the array position is never treated as the default.
     */
    public Workspace createWorkspace(String name, String description, String ownerId,
            String profile, String image, String storageMode, String hostPath,
            List<Map<String, String>> roots, String defaultRootPath, String executionMode,
            String idempotencyKey, WorkspaceEnvDeclaration runtimeEnv) {
        s.lifecycle.requireNonBlank(ownerId, "ownerId");
        String normalizedStorageMode = normalizeStorageMode(storageMode);
        String normalizedExecutionMode = normalizeExecutionMode(executionMode, normalizedStorageMode);
        WorkspaceEnvDeclaration normalizedEnv = runtimeEnv == null
                ? null : s.envPolicy.normalizeDeclaration(runtimeEnv);

        // PLAN-0639 M1: roots[] and hostPath are mutually exclusive.
        boolean hasRoots = roots != null && !roots.isEmpty();
        boolean hasHostPath = hostPath != null && !hostPath.isBlank();
        if (hasRoots && hasHostPath) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST",
                    "roots[] and hostPath are mutually exclusive");
        }

        List<WorkspaceRoot> validatedRoots;
        String normalizedHostPath;
        if (hasRoots) {
            // task-958 (R50/R54/R55): only windows-host can address every declared root.
            WorkspaceBackendPolicy.requireRootCountSupported(normalizedExecutionMode, roots.size());
            validatedRoots = normalizeRoots(roots, normalizedStorageMode);
            normalizedHostPath = null;
        } else {
            normalizedHostPath = normalizeHostPath(hostPath, normalizedStorageMode);
            validatedRoots = legacyRoot(normalizedHostPath, normalizedStorageMode);
        }
        String selectedDefaultRootPath = selectDefaultRootPath(validatedRoots, defaultRootPath);
        String projectedHostPath = selectedDefaultRootPath == null
                ? normalizedHostPath : selectedDefaultRootPath;

        String normalizedProfile = s.probe.normalizeProfileForExecution(profile, normalizedExecutionMode);
        String normalizedImage = s.probe.normalizeImageForExecution(image, normalizedExecutionMode);
        String normalizedIdempotencyKey = normalizeIdempotencyKey(idempotencyKey);
        String requestHash = requestHash(name, description, normalizedProfile, normalizedImage,
                normalizedStorageMode, projectedHostPath, normalizedExecutionMode, normalizedEnv,
                rootsFingerprint(validatedRoots), selectedDefaultRootPath);

        if (normalizedIdempotencyKey != null) {
            Optional<Workspace> existing = s.workspaceRepository
                    .findByCreateIdempotencyKeyAndDeletedAtIsNull(normalizedIdempotencyKey)
                    .filter(workspace -> s.memberships.isOwner(workspace.getId(),
                            UUID.fromString(ownerId)));
            if (existing.isPresent()) {
                if (!requestHash.equals(existing.get().getCreateRequestHash())) {
                    throw new CpApiException(
                            org.springframework.http.HttpStatus.CONFLICT,
                            "IDEMPOTENCY_KEY_REUSE",
                            "Idempotency-Key was already used with a different workspace request");
                }
                return existing.get();
            }
        }

        if ("direct_attach".equals(normalizedStorageMode)) {
            s.probe.probeDirectAttach(normalizedStorageMode, projectedHostPath, normalizedExecutionMode);
        }

        // MULTIUSER-001: idempotent replays above returned before this gate, so only a
        // genuinely new workspace counts. The gate locks the owner row before counting.
        s.multiuserUsage.requireWorkspaceCreateAllowed(UUID.fromString(ownerId));
        return s.createWorkspaceLocked(name, description, ownerId, normalizedProfile, normalizedImage,
                normalizedStorageMode, projectedHostPath, validatedRoots, selectedDefaultRootPath,
                normalizedExecutionMode, normalizedIdempotencyKey, requestHash, normalizedEnv);
    }

    private static List<WorkspaceRoot> legacyRoot(String hostPath, String storageMode) {
        if (!"direct_attach".equals(storageMode) || hostPath == null || hostPath.isBlank()) {
            return List.of();
        }
        WorkspaceRoot root = new WorkspaceRoot();
        root.setPosition(0);
        root.setHostPath(hostPath);
        root.setAccess(WorkspaceRoot.ACCESS_WRITE);
        return List.of(root);
    }

    /**
     * Select the default root by explicit path. A single root is unambiguous; a multi-root create
     * without a selection fails instead of falling back to position 0.
     */
    String selectDefaultRootPath(List<WorkspaceRoot> roots, String requestedDefaultRootPath) {
        if (roots == null || roots.isEmpty()) {
            if (requestedDefaultRootPath != null && !requestedDefaultRootPath.isBlank()) {
                throw new CpApiException(
                        org.springframework.http.HttpStatus.BAD_REQUEST,
                        "DEFAULT_WORKING_ROOT_INVALID",
                        "defaultRootPath was provided without any declared roots");
            }
            return null;
        }
        if (requestedDefaultRootPath == null || requestedDefaultRootPath.isBlank()) {
            if (roots.size() == 1) {
                return roots.get(0).getHostPath();
            }
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "DEFAULT_WORKING_ROOT_REQUIRED",
                    "A multi-root workspace must name defaultRootPath explicitly");
        }
        for (WorkspaceRoot root : roots) {
            if (PathKey.sameLexical(root.getHostPath(), requestedDefaultRootPath)) {
                return root.getHostPath();
            }
        }
        throw new CpApiException(
                org.springframework.http.HttpStatus.BAD_REQUEST,
                "DEFAULT_WORKING_ROOT_INVALID",
                "defaultRootPath does not match a declared root");
    }

    private static String rootsFingerprint(List<WorkspaceRoot> roots) {
        if (roots == null || roots.isEmpty()) {
            return "";
        }
        List<String> entries = new ArrayList<>();
        for (WorkspaceRoot root : roots) {
            entries.add(root.getPosition() + ":" + root.getHostPath() + ":"
                    + root.getAccess());
        }
        return String.join("\n", entries);
    }

    String normalizeStorageMode(String storageMode) {
        if (storageMode == null || storageMode.isBlank()) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST",
                    "storageMode is required: the docker workspace backend is frozen, so a workspace must be"
                            + " created explicitly as direct_attach with hostPath + executionMode"
                            + " (windows-mxc|windows-host)");
        }
        String normalized = storageMode.trim().toLowerCase(java.util.Locale.ROOT);
        if (!Set.of("managed_import", "direct_attach").contains(normalized)) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_STORAGE_MODE",
                    "storageMode must be managed_import or direct_attach");
        }
        return normalized;
    }

    String normalizeExecutionMode(String executionMode, String storageMode) {
        String normalized = executionMode == null || executionMode.isBlank()
                ? ("direct_attach".equals(storageMode) ? "windows-mxc" : WorkspaceService.DEFAULT_EXECUTION_MODE)
                : executionMode.trim().toLowerCase(java.util.Locale.ROOT);
        boolean valid = Set.of("docker", "windows-mxc", "windows-host").contains(normalized);
        if (!valid || ("managed_import".equals(storageMode) && !"docker".equals(normalized))
                || ("direct_attach".equals(storageMode) && "docker".equals(normalized))) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_EXECUTION_MODE",
                    "executionMode is incompatible with storageMode");
        }
        return normalized;
    }

    String normalizeHostPath(String hostPath, String storageMode) {
        if ("direct_attach".equals(storageMode)) {
            s.lifecycle.requireNonBlank(hostPath, "hostPath");
            // task-517: store the LEXICAL canonical form on the way in (\ -> /, no trailing slash,
            // lowercase); . / .. / UNC / \\?\ are rejected fail-closed, not normalised.
            String lexical = PathKey.lexical(hostPath);
            if (lexical == null || lexical.isEmpty()) {
                throw new CpApiException(
                        org.springframework.http.HttpStatus.BAD_REQUEST,
                        "INVALID_HOST_PATH",
                        "hostPath is ambiguous or not a plain absolute path: " + hostPath);
            }
            return lexical;
        }
        if (hostPath != null && !hostPath.isBlank()) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_HOST_PATH",
                    "hostPath is only allowed for direct_attach");
        }
        return null;
    }

    List<WorkspaceRoot> normalizeRoots(List<Map<String, String>> roots, String storageMode) {
        if (!"direct_attach".equals(storageMode)) {
            if (roots != null && !roots.isEmpty()) {
                throw new CpApiException(
                        org.springframework.http.HttpStatus.BAD_REQUEST,
                        "INVALID_REQUEST",
                        "roots[] is only allowed for direct_attach");
            }
            return List.of();
        }
        if (roots == null || roots.isEmpty()) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST",
                    "roots[] is required for direct_attach (or use legacy hostPath)");
        }

        List<WorkspaceRoot> result = new java.util.ArrayList<>();
        Set<String> seenPaths = new LinkedHashSet<>();

        for (int i = 0; i < roots.size(); i++) {
            Map<String, String> entry = roots.get(i);
            String path = entry.get("path");
            s.lifecycle.requireNonBlank(path, "roots[" + i + "].path");
            // task-517: store the LEXICAL canonical form; \ -> /, trailing slash, lowercase.
            String canonical = PathKey.lexical(path);
            if (canonical == null || canonical.isEmpty()) {
                throw new CpApiException(
                        org.springframework.http.HttpStatus.BAD_REQUEST,
                        "INVALID_REQUEST",
                        "roots[" + i + "].path is ambiguous or not a plain path: " + path);
            }
            String hostPath = PathKey.runtimeHostPath(canonical);
            Path candidate;
            try {
                candidate = Path.of(hostPath);
            } catch (RuntimeException invalidPath) {
                throw new CpApiException(
                        org.springframework.http.HttpStatus.BAD_REQUEST,
                        "INVALID_ROOT_PATH",
                        "roots[" + i + "].path is not a valid host path: " + path);
            }
            if (!candidate.isAbsolute()) {
                throw new CpApiException(
                        org.springframework.http.HttpStatus.BAD_REQUEST,
                        "INVALID_ROOT_PATH",
                        "roots[" + i + "].path must be an absolute host directory");
            }
            if (!Files.isDirectory(candidate)) {
                throw new CpApiException(
                        org.springframework.http.HttpStatus.BAD_REQUEST,
                        "WORKING_ROOT_UNAVAILABLE",
                        "roots[" + i + "].path is not an accessible directory: " + path);
            }
            if (!seenPaths.add(canonical)) {
                throw new CpApiException(
                        org.springframework.http.HttpStatus.BAD_REQUEST,
                        "INVALID_REQUEST",
                        "Duplicate root path after canonicalization: " + canonical);
            }
            WorkspaceRoot root = new WorkspaceRoot();
            root.setPosition(i);
            root.setHostPath(canonical);
            String alias = entry.get("alias");
            if (alias != null && !alias.isBlank()) {
                root.setAlias(alias.trim().length() > 128 ? alias.trim().substring(0, 128) : alias.trim());
            }
            result.add(root);
        }

        // Overlap detection: fully-nested allowed, partial overlap rejected.
        for (int i = 0; i < result.size(); i++) {
            for (int j = i + 1; j < result.size(); j++) {
                requireNoPartialOverlap(result.get(i).getHostPath(), result.get(j).getHostPath());
            }
        }

        return result;
    }

    static void requireNoPartialOverlap(String first, String second) {
        String a = comparablePath(first);
        String b = comparablePath(second);
        if (a.isEmpty() || b.isEmpty() || a.equals(b)) {
            return;
        }
        if (a.startsWith(b + "/") || b.startsWith(a + "/")) {
            return; // fully nested: one contains the other
        }
        if (a.startsWith(b) || b.startsWith(a)) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_ROOT_OVERLAP",
                    "Roots partially overlap: " + first + " vs " + second);
        }
    }

    static String comparablePath(String value) {
        // task-505: the single lexical normalisation (was a fourth hand-written variant).
        String normalized = PathKey.lexical(value);
        return normalized == null ? "" : normalized;
    }

    void writeCreatedAudit(String ownerId, Workspace workspace, String storageMode,
            String executionMode, int rootCount) {
        try {
            s.auditLogger.recordDurableChange(ownerId, workspace.getId().toString(),
                    WorkspaceService.AUDIT_WORKSPACE_CREATED, WorkspaceService.RESOURCE_TYPE_WORKSPACE, workspace.getId().toString(),
                    "storageMode=" + AuditLogger.escapeField(storageMode)
                            + "; executionMode=" + AuditLogger.escapeField(executionMode)
                            + "; rootCount=" + rootCount
                            + "; name=" + AuditLogger.escapeField(workspace.getName()));
        } catch (RuntimeException error) {
            s.createdAuditFailures.incrementAndGet();
            WorkspaceService.logger.warn("[LIFECYCLE] service=cp event=workspace_created_audit_failed workspaceId={} failureType={}",
                    workspace.getId(), error.getClass().getName());
        }
    }

    public long createdAuditFailureCount() {
        return s.createdAuditFailures.get();
    }

    String normalizeIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return null;
        }
        String normalized = idempotencyKey.trim();
        if (normalized.length() > 128) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_IDEMPOTENCY_KEY",
                    "Idempotency-Key must be at most 128 characters");
        }
        return normalized;
    }

    String requestHash(String name, String description, String profile, String image,
            String storageMode, String hostPath, String executionMode) {
        return requestHash(name, description, profile, image, storageMode, hostPath,
                executionMode, null);
    }

    String requestHash(String name, String description, String profile, String image,
            String storageMode, String hostPath, String executionMode,
            WorkspaceEnvDeclaration runtimeEnv) {
        return requestHash(name, description, profile, image, storageMode, hostPath,
                executionMode, runtimeEnv, "", null);
    }

    String requestHash(String name, String description, String profile, String image,
            String storageMode, String hostPath, String executionMode,
            WorkspaceEnvDeclaration runtimeEnv, String rootsFingerprint,
            String defaultRootPath) {
        java.util.ArrayList<String> parts = new java.util.ArrayList<>(java.util.Arrays.asList(
                name == null ? "" : name.trim(), description == null ? "" : description,
                profile == null ? "" : profile, image == null ? "" : image,
                storageMode, hostPath == null ? "" : hostPath, executionMode));
        parts.add(rootsFingerprint == null ? "" : rootsFingerprint);
        parts.add(defaultRootPath == null ? "" : defaultRootPath);
        if (runtimeEnv != null && !runtimeEnv.isEmpty()) {
            parts.add(runtimeEnv.canonicalFingerprint());
        }
        String canonical = String.join("\u0000", parts);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                hex.append(String.format("%02x", value));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
