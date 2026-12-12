package com.cc01cc.p.xihe.cp.workspace.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import jakarta.annotation.PostConstruct;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class WorkspaceBackendPolicy {
    private static final Logger logger = LoggerFactory.getLogger(WorkspaceBackendPolicy.class);
    public static final String KEY = "XIHE_WORKSPACE_DOCKER_BACKEND";
    public static final String CREATION_DETAIL =
            "The docker workspace backend is disabled (frozen) on this instance. "
                    + "Create a direct_attach workspace (hostPath + windows-host/windows-mxc) instead; "
                    + "see docs/i18n/zh-Hans/DEV-031-sandbox-backend-contract.md";
    public static final String OPERATION_DETAIL =
            "This workspace runs on the docker execution backend, which is disabled (frozen) on this instance. "
                    + "File/execution/environment operations are refused; migrate to a direct_attach workspace "
                    + "(docs/i18n/zh-Hans/DEV-031-sandbox-backend-contract.md)";
    public static final Set<String> MULTI_ROOT_EXECUTION_MODES = Set.of("windows-host", "windows-mxc");
    public static final String MXC_MANAGED_INSTALL_KEY = "XIHE_WORKSPACE_MXC_MANAGED_INSTALL";
    public static final String MXC_INSTALL_DIR_KEY = "XIHE_WORKSPACE_MXC_INSTALL_DIR";
    public static final String MXC_INSTALL_MANAGED = "managed";
    public static final String MXC_INSTALL_SYSTEM = "system";
    public static final String MXC_INSTALL_MISSING = "missing";
    public static final String MXC_NOT_INSTALLED = "MXC_NOT_INSTALLED";
    public static final String MXC_HOST_RESOURCE_EXHAUSTED = "MXC_HOST_RESOURCE_EXHAUSTED";
    public static final String HOST_ISOLATION_ACK_REQUIRED = "HOST_ISOLATION_ACK_REQUIRED";
    public static final String WINDOWS_HOST = "windows-host";
    public static final String MXC_HOST_RESOURCE_DETAIL =
            "Host resources are insufficient for MXC (Windows error 0x800700E8). "
                    + "Free memory/disk or close background workloads, then retry; "
                    + "the selector shows this before any execution, not as a raw runtime error.";
    private final String rawValue;
    public WorkspaceBackendPolicy(@Value("${" + KEY + ":}") String rawValue) {
        this.rawValue = rawValue;
    }
    @PostConstruct
    public void validate() {
        String normalized = normalize(rawValue);
        if (normalized == null) {
            logger.error("Refusing to start: {}='{}' is not one of enabled|disabled. "
                    + "Unset it for the default (disabled) or set it to enabled.", KEY, rawValue);
            throw new IllegalStateException(KEY + " must be 'enabled' or 'disabled' (got: " + rawValue + ")");
        }
        logger.info("Workspace docker backend: {}{}",
                normalized, "disabled".equals(normalized) ? " (frozen)" : "");
        String mxcInstallSwitch = normalizeSwitch(System.getenv(MXC_MANAGED_INSTALL_KEY));
        if (mxcInstallSwitch == null) {
            throw new IllegalStateException(
                    MXC_MANAGED_INSTALL_KEY + " must be 'enabled' or 'disabled'");
        }
        logger.info("MXC managed install: {}", mxcInstallSwitch);
    }
    public boolean dockerEnabled() {
        return "enabled".equals(normalize(rawValue));
    }
    public static boolean supportsMultipleRoots(String executionMode) {
        return executionMode != null
                && MULTI_ROOT_EXECUTION_MODES.contains(executionMode.trim().toLowerCase(java.util.Locale.ROOT));
    }
    public static void requireRootCountSupported(String executionMode, int rootCount) {
        if (rootCount <= 1 || supportsMultipleRoots(executionMode)) {
            return;
        }
        String mode = executionMode == null || executionMode.isBlank() ? "docker (default)" : executionMode;
        throw new CpApiException(
                HttpStatus.BAD_REQUEST,
                "INVALID_REQUEST",
                "executionMode " + mode + " supports only the primary root; declaring multiple roots "
                        + "requires one of " + MULTI_ROOT_EXECUTION_MODES);
    }
    public Map<String, Object> mxcInstallSnapshot() {
        return mxcInstallSnapshot(System.getenv());
    }
    static Map<String, Object> mxcInstallSnapshot(Map<String, String> env) {
        String installDir = mxcInstallDir(env);
        boolean managedEnabled = managedInstallEnabled(env);
        String state = detectMxcInstallState(env, installDir);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("state", state);
        body.put("installDir", installDir);
        body.put("installSupported", managedEnabled);
        body.put("systemInstallIsNotVersionControlled", MXC_INSTALL_SYSTEM.equals(state));
        if (MXC_INSTALL_MISSING.equals(state)) {
            body.put("reason", MXC_NOT_INSTALLED);
            body.put("detail", "MXC is not installed. Install it from the execution-mode selector; "
                    + "the managed installer writes only under the Xihe-owned directory (no manual download).");
        }
        body.put("hostResourceErrorCode", MXC_HOST_RESOURCE_EXHAUSTED);
        body.put("hostResourceDetail", MXC_HOST_RESOURCE_DETAIL);
        return body;
    }
    static boolean managedInstallEnabled(Map<String, String> env) {
        String raw = env == null ? null : env.get(MXC_MANAGED_INSTALL_KEY);
        return "enabled".equals(normalizeSwitch(raw));
    }
    static String mxcInstallDir(Map<String, String> env) {
        String raw = env == null ? null : env.get(MXC_INSTALL_DIR_KEY);
        if (raw != null && !raw.isBlank()) {
            return raw.trim();
        }
        String localAppData = env == null ? null : env.get("LOCALAPPDATA");
        String base = localAppData == null || localAppData.isBlank() ? "." : localAppData;
        return base + java.io.File.separator + "Xihe" + java.io.File.separator + "mxc";
    }
    static String detectMxcInstallState(Map<String, String> env, String installDir) {
        if (managedInstallHealthy(Path.of(installDir))) {
            return MXC_INSTALL_MANAGED;
        }
        String pathValue = env == null ? null : env.get("PATH");
        if (pathValue != null) {
            for (String entry : pathValue.split(java.io.File.pathSeparator)) {
                if (!entry.isBlank() && hasExecutable(Path.of(entry))) {
                    return MXC_INSTALL_SYSTEM;
                }
            }
        }
        return MXC_INSTALL_MISSING;
    }
    private static boolean hasExecutable(Path dir) {
        return Files.isRegularFile(dir.resolve("wxc-exec.exe"))
                || Files.isRegularFile(dir.resolve("wxc-exec"));
    }
    static boolean managedInstallHealthy(Path dir) {
        Path manifest = dir.resolve(MxcManagedInstallService.INSTALL_MANIFEST);
        if (!Files.isRegularFile(manifest)) {
            return false;
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> body = tools.jackson.databind.json.JsonMapper.builder().build()
                    .readValue(Files.readString(manifest), Map.class);
            String declared = String.valueOf(body.getOrDefault("sha256", "")).trim().toLowerCase();
            String relative = String.valueOf(body.getOrDefault("executable", "")).trim();
            if (declared.isEmpty() || relative.isEmpty()) {
                return false;
            }
            Path executable = Path.of(relative);
            Path resolved = executable.isAbsolute() ? executable : dir.resolve(executable);
            if (!Files.isRegularFile(resolved)) {
                return false;
            }
            return MxcManagedInstallService.sha256(resolved)
                    .equalsIgnoreCase(declared);
        } catch (java.io.IOException | RuntimeException error) {
            return false;
        }
    }
    private static String normalizeSwitch(String value) {
        if (value == null || value.isBlank()) {
            return "disabled";
        }
        String trimmed = value.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (trimmed) {
            case "enabled", "disabled" -> trimmed;
            default -> null;
        };
    }
    public void requireCreationAllowed() {
        if (!dockerEnabled()) {
            throw new CpApiException(HttpStatus.CONFLICT, "BACKEND_DISABLED", CREATION_DETAIL);
        }
    }
    public static void requireNoIsolationAck(String executionMode, boolean acknowledged) {
        if (!WINDOWS_HOST.equalsIgnoreCase(executionMode == null ? "" : executionMode.trim()) || acknowledged) {
            return;
        }
        throw new CpApiException(
                HttpStatus.BAD_REQUEST,
                HOST_ISOLATION_ACK_REQUIRED,
                "windows-host has no filesystem or network isolation: the request must set "
                        + "acknowledgeNoIsolation=true to state that the caller knows this");
    }
    public void requireOperationAllowed(Workspace workspace) {
        if (workspace == null || dockerEnabled()) {
            return;
        }
        String executionMode = workspace.getExecutionMode();
        boolean docker = executionMode == null || executionMode.isBlank()
                || "docker".equalsIgnoreCase(executionMode);
        if (docker) {
            throw new CpApiException(HttpStatus.SERVICE_UNAVAILABLE, "BACKEND_DISABLED", OPERATION_DETAIL);
        }
    }
    private static String normalize(String value) {
        if (value == null || value.isBlank()) {
            return "disabled";
        }
        String trimmed = value.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (trimmed) {
            case "enabled", "disabled" -> trimmed;
            default -> null;
        };
    }
}
