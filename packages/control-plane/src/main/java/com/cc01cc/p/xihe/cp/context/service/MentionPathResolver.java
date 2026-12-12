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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

@Service
public class MentionPathResolver {
    private static final Logger logger = LoggerFactory.getLogger(MentionPathResolver.class);
    static final int MAX_DIRECTORY_ENTRIES = 20;
    static final int MAX_MENTIONS_PER_MESSAGE = 8;
    static final String DIAG_UNSAFE = "mention_path_unsafe";
    static final String DIAG_GRANT_DENIED = "mention_path_grant_denied";
    static final String DIAG_POLICY_ASK = "mention_path_policy_ask_skipped";
    static final String DIAG_POLICY_DENIED = "mention_path_policy_denied";
    static final String DIAG_RUNTIME_UNAVAILABLE = "mention_path_runtime_unavailable";
    static final String DIAG_RUNTIME_FAILED = "mention_path_runtime_failed";
    static final String DIAG_TOO_MANY = "mention_path_limit_reached";
    private final RuntimeContextSourceClient runtimeClient;
    private final PolicyEngine policyEngine;
    private final ObjectMapper objectMapper;
    private final WorkingRootContextResolver workingRoots;
    public MentionPathResolver(RuntimeContextSourceClient runtimeClient,
                               PolicyEngine policyEngine,
                               ObjectMapper objectMapper,
                               WorkingRootContextResolver workingRoots) {
        this.runtimeClient = runtimeClient;
        this.policyEngine = policyEngine;
        this.objectMapper = objectMapper;
        this.workingRoots = workingRoots;
    }
    public record Entry(String path, String kind, String content, boolean truncated) { }
    public record Resolution(List<Entry> entries, List<String> diagnostics) {
        public Resolution {
            entries = List.copyOf(entries == null ? List.of() : entries);
            diagnostics = List.copyOf(diagnostics == null ? List.of() : diagnostics);
        }
        public static Resolution empty() {
            return new Resolution(List.of(), List.of());
        }
    }
    public Resolution resolve(String sessionId, String userId, String workspaceId,
                              String content, Predicate<String> isParticipantToken) {
        WorkingRootContextResolver.Binding binding = workingRoots.currentRun(sessionId, workspaceId);
        return resolve(sessionId, userId, workspaceId, binding.rootId(), content, isParticipantToken);
    }
    public Resolution resolve(String sessionId, String userId, String workspaceId, String rootId,
                              String content, Predicate<String> isParticipantToken) {
        if (content == null || content.isBlank() || !content.contains("@")) {
            return Resolution.empty();
        }
        List<String> rawTokens = scanAtTokens(content);
        if (rawTokens.isEmpty()) {
            return Resolution.empty();
        }
        PolicyContext policy = null;
        List<Entry> entries = new ArrayList<>();
        List<String> diagnostics = new ArrayList<>();
        Map<String, Boolean> seen = new LinkedHashMap<>();
        for (String token : rawTokens) {
            if (entries.size() >= MAX_MENTIONS_PER_MESSAGE) {
                diagnostics.add(DIAG_TOO_MANY);
                break;
            }
            if ("all".equalsIgnoreCase(token) || isParticipantToken.test(token)) {
                continue;
            }
            if (!looksLikePath(token)) {
                continue;
            }
            String normalized = NestedAgentsMdResolver.normalizeTouchedPath(token);
            if (normalized == null || normalized.isEmpty()) {
                diagnostics.add(DIAG_UNSAFE);
                continue;
            }
            if (seen.putIfAbsent(normalized, Boolean.TRUE) != null) {
                continue;
            }
            if (policy == null) {
                policy = policyEngine.loadContext(userId, workspaceId, sessionId);
            }
            Entry entry = resolveOne(policy, sessionId, userId, workspaceId, rootId,
                    normalized, diagnostics);
            if (entry != null) {
                entries.add(entry);
            }
        }
        if (!entries.isEmpty() || !diagnostics.isEmpty()) {
            logger.debug("mention paths resolved sessionId={} entries={} diagnostics={}",
                    sessionId, entries.size(), diagnostics.size());
        }
        return new Resolution(entries, diagnostics);
    }
    static List<String> scanAtTokens(String content) {
        List<String> tokens = new ArrayList<>();
        int index = 0;
        while (index < content.length()) {
            int at = content.indexOf('@', index);
            if (at < 0) {
                break;
            }
            boolean wordStart = at == 0 || Character.isWhitespace(content.charAt(at - 1));
            if (!wordStart) {
                index = at + 1;
                continue;
            }
            int end = at + 1;
            while (end < content.length() && !Character.isWhitespace(content.charAt(end))) {
                end++;
            }
            if (end > at + 1) {
                tokens.add(content.substring(at + 1, end));
            }
            index = end;
        }
        return tokens;
    }
    static boolean looksLikePath(String token) {
        return token.indexOf('/') >= 0 || token.indexOf('.') >= 0;
    }
    private Entry resolveOne(PolicyContext policy, String sessionId, String userId,
                             String workspaceId, String rootId, String path,
                             List<String> diagnostics) {
        String readFileBody;
        try {
            readFileBody = policyBody(rootId, path);
        } catch (Exception serializationError) {
            logger.warn("mention path policy request serialization failed sessionId={} errorType={}",
                    sessionId, serializationError.getClass().getName());
            diagnostics.add(DIAG_RUNTIME_FAILED);
            return null;
        }
        if (!policyEngine.allowsByGrant(policy, "read_file", readFileBody, sessionId, userId,
                workspaceId, false)) {
            diagnostics.add(DIAG_GRANT_DENIED);
            return null;
        }
        PolicyEffect fileEffect = policyEngine.evaluateVerdict(policy, "read_file", readFileBody,
                sessionId, null, userId, workspaceId).effect();
        if (fileEffect == PolicyEffect.ASK) {
            diagnostics.add(DIAG_POLICY_ASK);
            return null;
        }
        if (fileEffect != PolicyEffect.ALLOW) {
            diagnostics.add(DIAG_POLICY_DENIED);
            return null;
        }
        RuntimeContextSourceClient.SourceRead read =
                runtimeClient.readFile(workspaceId, rootId, path);
        if (read.kind() == RuntimeContextSourceClient.SourceReadKind.ERROR) {
            diagnostics.add(diagFor(read.failureStatus()));
            return null;
        }
        if (read.kind() == RuntimeContextSourceClient.SourceReadKind.CONTENT) {
            String text = read.content() == null ? "" : read.content();
            boolean cut = text.getBytes(StandardCharsets.UTF_8).length
                    > NestedAgentsMdResolver.MAX_FILE_BYTES;
            if (cut) {
                text = NestedAgentsMdResolver.cutToBytes(text,
                        NestedAgentsMdResolver.MAX_FILE_BYTES);
            }
            return new Entry(path, "file", text, cut);
        }
        if (policyEngine.evaluateVerdict(policy, "list_directory", readFileBody, sessionId, null,
                userId, workspaceId).effect() != PolicyEffect.ALLOW) {
            diagnostics.add(DIAG_POLICY_DENIED);
            return null;
        }
        RuntimeContextSourceClient.DirectoryRead directory =
                runtimeClient.listDirectory(workspaceId, rootId, path);
        if (directory.entries().isEmpty()) {
            return null;
        }
        List<String> names = new ArrayList<>();
        for (RuntimeContextSourceClient.DirectoryEntry entry : directory.entries()) {
            if (names.size() >= MAX_DIRECTORY_ENTRIES) {
                break;
            }
            names.add(entry.directory() ? entry.name() + "/" : entry.name());
        }
        boolean truncated = directory.entries().size() > names.size();
        return new Entry(path, "directory", String.join("\n", names), truncated);
    }
    private static String diagFor(String failureStatus) {
        return "unavailable".equals(failureStatus) ? DIAG_RUNTIME_UNAVAILABLE : DIAG_RUNTIME_FAILED;
    }
    private String policyBody(String rootId, String path) throws Exception {
        return objectMapper.writeValueAsString(Map.of("params",
                Map.of("arguments", Map.of("path", path, "rootId", rootId))));
    }
}
