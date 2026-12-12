package com.cc01cc.p.xihe.cp.context.service;

import com.cc01cc.p.xihe.cp.policy.PolicyContext;
import com.cc01cc.p.xihe.cp.policy.PolicyEffect;
import com.cc01cc.p.xihe.cp.policy.PolicyEngine;
import com.cc01cc.p.xihe.cp.runtime.RuntimeContextSourceClient;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Service
public class NestedAgentsMdResolver {
    private static final Logger logger = LoggerFactory.getLogger(NestedAgentsMdResolver.class);
    static final String AGENTS_FILE = "AGENTS.md";
    static final int MAX_ANCESTORS = 32;
    static final int MAX_FILE_BYTES = 64 * 1024;
    private static final String DIAG_GRANT_DENIED = "nested_agents_md_grant_denied";
    private static final String DIAG_POLICY_ASK = "nested_agents_md_policy_ask_skipped";
    private static final String DIAG_POLICY_DENIED = "nested_agents_md_policy_denied";
    private static final String DIAG_UNSAFE_PATH = "nested_agents_md_unsafe_path";
    private final RuntimeContextSourceClient runtimeClient;
    private final PolicyEngine policyEngine;
    private final ObjectMapper objectMapper;
    public NestedAgentsMdResolver(RuntimeContextSourceClient runtimeClient,
                                  PolicyEngine policyEngine,
                                  ObjectMapper objectMapper) {
        this.runtimeClient = runtimeClient;
        this.policyEngine = policyEngine;
        this.objectMapper = objectMapper;
    }
    public record Entry(String rootId, String path, String content, boolean truncated) { }
    public record Resolution(String status, List<Entry> entries, List<String> diagnostics) {
        public Resolution {
            entries = List.copyOf(entries == null ? List.of() : entries);
            diagnostics = List.copyOf(diagnostics == null ? List.of() : diagnostics);
        }
    }
    public Resolution resolve(String sessionId, String userId, String workspaceId, String rootId,
                              String tool, String touchedPath) {
        if (rootId == null || rootId.isBlank() || rootId.endsWith(":git")
                || rootId.contains("/") || rootId.contains("\\") || rootId.contains("..")) {
            return new Resolution("failed", List.of(), List.of("nested_agents_md_root_invalid"));
        }
        String normalized = normalizeTouchedPath(touchedPath);
        if (normalized == null) {
            logger.warn("nested AGENTS.md resolve rejected an unsafe path sessionId={} workspaceId={}",
                    sessionId, workspaceId);
            return new Resolution("failed", List.of(), List.of(DIAG_UNSAFE_PATH));
        }
        boolean directoryTouch = "list_directory".equals(tool);
        List<String> nearestFirst = ancestorDirectories(normalized, directoryTouch);
        if (nearestFirst.isEmpty()) {
            return new Resolution("ready", List.of(), List.of());
        }
        PolicyContext policy = policyEngine.loadContext(userId, workspaceId, sessionId);
        List<Entry> entries = new ArrayList<>();
        List<String> diagnostics = new ArrayList<>();
        boolean truncated = false;
        for (int index = nearestFirst.size() - 1; index >= 0; index--) {
            String directory = nearestFirst.get(index);
            String filePath = directory + "/" + AGENTS_FILE;
            String policyBody;
            try {
                policyBody = policyBody(rootId, filePath);
            } catch (Exception serializationError) {
                logger.warn("nested AGENTS.md policy request serialization failed sessionId={} errorType={}",
                        sessionId, serializationError.getClass().getName());
                return new Resolution("failed", List.of(), List.of("nested_agents_md_policy_request_invalid"));
            }
            if (!policyEngine.allowsByGrant(policy, "read_file", policyBody, sessionId,
                    userId, workspaceId, false)) {
                diagnostics.add(DIAG_GRANT_DENIED);
                continue;
            }
            var verdict = policyEngine.evaluateVerdict(policy, "read_file", policyBody,
                    sessionId, null, userId, workspaceId);
            if (verdict.effect() == PolicyEffect.ASK) {
                diagnostics.add(DIAG_POLICY_ASK);
                continue;
            }
            if (verdict.effect() != PolicyEffect.ALLOW) {
                diagnostics.add(DIAG_POLICY_DENIED);
                continue;
            }
            RuntimeContextSourceClient.SourceRead read =
                    runtimeClient.readFile(workspaceId, rootId, filePath);
            if (read.kind() == RuntimeContextSourceClient.SourceReadKind.ABSENT) {
                continue;
            }
            if (read.kind() == RuntimeContextSourceClient.SourceReadKind.ERROR) {
                String failureStatus = read.failureStatus();
                logger.warn("nested AGENTS.md read failed sessionId={} workspaceId={} path={} status={} httpStatus={}",
                        sessionId, workspaceId, filePath, failureStatus, read.httpStatus());
                return new Resolution(failureStatus, List.of(),
                        List.of("nested_agents_md_runtime_" + failureStatus));
            }
            String content = read.content() == null ? "" : read.content();
            if (content.isBlank()) {
                continue;
            }
            boolean cut = false;
            if (content.getBytes(StandardCharsets.UTF_8).length > MAX_FILE_BYTES) {
                content = cutToBytes(content, MAX_FILE_BYTES);
                cut = true;
                truncated = true;
            }
            entries.add(new Entry(rootId, filePath, content, cut));
        }
        String status = truncated ? "truncated" : "ready";
        logger.debug("nested AGENTS.md resolved sessionId={} tool={} entries={} diagnostics={}",
                sessionId, tool, entries.size(), diagnostics.size());
        return new Resolution(status, entries, diagnostics);
    }
    private String policyBody(String rootId, String filePath) throws Exception {
        return objectMapper.writeValueAsString(Map.of("params",
                Map.of("arguments", Map.of("path", filePath, "rootId", rootId))));
    }
    static String normalizeTouchedPath(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String path = raw.strip().replace('\\', '/');
        if (path.indexOf('\u0000') >= 0 || path.startsWith("/") || path.startsWith("//")) {
            return null;
        }
        if (path.matches("^[A-Za-z]:.*")) {
            return null;
        }
        List<String> parts = new ArrayList<>();
        for (String part : path.split("/+")) {
            if (part.isEmpty() || ".".equals(part)) {
                continue;
            }
            if ("..".equals(part)) {
                return null;
            }
            parts.add(part);
        }
        return String.join("/", parts);
    }
    static List<String> ancestorDirectories(String normalizedPath, boolean directoryTouch) {
        String directory;
        if (normalizedPath.isEmpty()) {
            return List.of();
        }
        if (directoryTouch) {
            directory = normalizedPath;
        } else {
            int slash = normalizedPath.lastIndexOf('/');
            directory = slash < 0 ? "" : normalizedPath.substring(0, slash);
        }
        List<String> nearestFirst = new ArrayList<>();
        while (!directory.isEmpty() && nearestFirst.size() < MAX_ANCESTORS) {
            nearestFirst.add(directory);
            int slash = directory.lastIndexOf('/');
            directory = slash < 0 ? "" : directory.substring(0, slash);
        }
        return nearestFirst;
    }
    static String cutToBytes(String text, int maxBytes) {
        byte[] raw = text.getBytes(StandardCharsets.UTF_8);
        if (raw.length <= maxBytes) {
            return text;
        }
        int limit = maxBytes;
        while (limit > 0 && (raw[limit] & 0xC0) == 0x80) {
            limit--;
        }
        return new String(raw, 0, limit, StandardCharsets.UTF_8);
    }
}
