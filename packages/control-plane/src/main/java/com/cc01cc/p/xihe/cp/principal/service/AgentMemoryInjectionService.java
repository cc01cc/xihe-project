package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.principal.repository.MemoryRefRepository;
import org.springframework.stereotype.Service;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class AgentMemoryInjectionService {
    public static final int DEFAULT_MAX_ENTRIES = 24;
    public static final int DEFAULT_MAX_TOKENS = 4_000;
    public static final int MAX_ENTRIES_UPPER = 500;
    public static final int MAX_TOKENS_UPPER = 100_000;
    public static final int MAX_INJECTED_CONTENT_CHARS = 512;
    private static final String SUMMARY_TRUNCATION_MARKER = "…";
    public static final String STATUS_READY = "ready";
    public static final String STATUS_EMPTY = "empty";
    public static final String STATUS_TRUNCATED = "truncated";
    public static final String STATUS_FAILED = "failed";
    public static final String SOURCE = "agent_memory";
    public static final String DIAGNOSTIC_MISSING_PRINCIPAL = "missing_agent_principal";
    public static final String DIAGNOSTIC_NO_MEMORIES = "no_memories";
    public static final String DIAGNOSTIC_BUDGET_TRIMMED = "budget_trimmed";
    public static final String DIAGNOSTIC_ENTRY_CAP = "memory_entry_cap";
    public static final String DIAGNOSTIC_TOKEN_CAP = "memory_token_cap";
    public static final String DIAGNOSTIC_SENSITIVE_FILTERED = "sensitive_kind_filtered";
    public static final String DIAGNOSTIC_USER_PARTITION_FILTERED = "user_partition_filtered";
    private final MemoryReadService reads;
    private final MemoryRetrievalService retrieval;
    private final MemoryRefRepository refs;
    private final MemoryInjectionAudit audit;
    private final MemoryInjectionPrivacyService privacy;
    public AgentMemoryInjectionService(MemoryReadService reads, MemoryRetrievalService retrieval,
                                       MemoryRefRepository refs, MemoryInjectionAudit audit,
                                       MemoryInjectionPrivacyService privacy) {
        this.reads = reads;
        this.retrieval = retrieval;
        this.refs = refs;
        this.audit = audit;
        this.privacy = privacy;
    }
    public Map<String, Object> snapshot(UUID principalId, UUID authzWorkspaceId, int maxEntries, int maxTokens) {
        return snapshot(principalId, authzWorkspaceId, null, null, null, maxEntries, maxTokens);
    }
    public Map<String, Object> snapshot(UUID principalId, UUID authzWorkspaceId,
                                        String runId, UUID actingForUserId,
                                        int maxEntries, int maxTokens) {
        return snapshot(principalId, authzWorkspaceId, runId, null, actingForUserId,
                maxEntries, maxTokens);
    }
    public Map<String, Object> snapshot(UUID principalId, UUID authzWorkspaceId,
                                        String runId, UUID actorUserId, UUID actingForUserId,
                                        int maxEntries, int maxTokens) {
        Map<String, Object> view = new LinkedHashMap<>();
        List<String> diagnostics = new ArrayList<>();
        if (principalId == null || authzWorkspaceId == null) {
            diagnostics.add(DIAGNOSTIC_MISSING_PRINCIPAL);
            return view(STATUS_FAILED, List.of(), false, diagnostics, maxEntries, maxTokens, 0, 0);
        }
        List<AgentMemory> rows = reads.injectableAgentMemories(principalId);
        int filtered = 0;
        List<AgentMemory> safeRows = new ArrayList<>();
        for (AgentMemory row : rows) {
            if (privacy.mayInject(row)) {
                safeRows.add(row);
            } else {
                filtered++;
            }
        }
        if (filtered > 0) {
            diagnostics.add(DIAGNOSTIC_SENSITIVE_FILTERED);
        }
        boolean userPartitionOptedOut = actingForUserId != null
                && privacy.optedOut(actingForUserId);
        if (actingForUserId != null && !userPartitionOptedOut) {
            for (AgentMemory row : reads.injectableUserMemories(actingForUserId)) {
                if (privacy.mayInject(row)) {
                    safeRows.add(row);
                } else {
                    filtered++;
                }
            }
            for (AgentMemory row : reads.injectableAgentUserMemories(principalId, actingForUserId)) {
                if (privacy.mayInject(row)) {
                    safeRows.add(row);
                } else {
                    filtered++;
                }
            }
        } else if (actingForUserId != null) {
            diagnostics.add(DIAGNOSTIC_USER_PARTITION_FILTERED);
        }
        rows = safeRows;
        if (rows.isEmpty()) {
            diagnostics.add(DIAGNOSTIC_NO_MEMORIES);
            audit.record(auditActor(actorUserId), authzWorkspaceId, runId, principalId,
                    STATUS_EMPTY, List.of(),
                    maxEntries, maxTokens, 0, false, filtered, "no_injectable_rows");
            return view(STATUS_EMPTY, List.of(), false, diagnostics, maxEntries, maxTokens, 0,
                    filtered);
        }
        MemoryRetrievalService.Selection selection = retrieval.select(rows, maxEntries, maxTokens,
                java.time.Instant.now());
        List<Map<String, Object>> entries = new ArrayList<>();
        for (MemoryRetrievalService.Admission admission : selection.admitted()) {
            entries.add(entry(admission));
        }
        if (selection.truncated()) {
            diagnostics.add(DIAGNOSTIC_BUDGET_TRIMMED);
            if (entries.size() >= maxEntries) {
                diagnostics.add(DIAGNOSTIC_ENTRY_CAP);
            } else {
                diagnostics.add(DIAGNOSTIC_TOKEN_CAP);
            }
        }
        List<AgentMemory> admitted = selection.admitted().stream()
                .map(MemoryRetrievalService.Admission::memory).toList();
        audit.record(auditActor(actorUserId), authzWorkspaceId, runId, principalId,
                selection.truncated() ? STATUS_TRUNCATED : STATUS_READY, admitted,
                maxEntries, maxTokens, selection.usedTokens(), selection.truncated(), filtered,
                selection.truncated() ? "budget_trimmed" : "admitted");
        return view(selection.truncated() ? STATUS_TRUNCATED : STATUS_READY, entries,
                selection.truncated(), diagnostics, maxEntries, maxTokens, selection.usedTokens(),
                filtered);
    }
    public static Map<String, Object> unavailable(int maxEntries, int maxTokens, String diagnostic) {
        return view(STATUS_FAILED, List.of(), false, List.of(diagnostic), maxEntries, maxTokens, 0,
                0);
    }
    public static int estimateTokens(String content) {
        if (content == null || content.isEmpty()) {
            return 0;
        }
        return Math.max(1, content.length() / 2);
    }
    public static InjectedContent summarize(String content) {
        if (content == null) {
            return new InjectedContent("", 0, false);
        }
        int originalLength = content.codePointCount(0, content.length());
        if (content.length() <= MAX_INJECTED_CONTENT_CHARS) {
            return new InjectedContent(content, originalLength, false);
        }
        int cut = MAX_INJECTED_CONTENT_CHARS - SUMMARY_TRUNCATION_MARKER.length();
        if (cut > 0 && Character.isLowSurrogate(content.charAt(cut))) {
            cut--;
        }
        return new InjectedContent(
                content.substring(0, cut) + SUMMARY_TRUNCATION_MARKER,
                originalLength,
                true);
    }
    public record InjectedContent(String content, int originalLength, boolean truncated) {}
    private static String auditActor(UUID actorUserId) {
        return actorUserId == null ? null : actorUserId.toString();
    }
    private Map<String, Object> entry(MemoryRetrievalService.Admission admission) {
        AgentMemory memory = admission.memory();
        InjectedContent injected = admission.injected();
        return entry(memory, injected, admission.tokens(), refMetadata(memory.getId()));
    }
    static Map<String, Object> entry(AgentMemory memory, InjectedContent injected, int tokens,
                                     List<Map<String, Object>> refs) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("pinned", memory.isPinned());
        entry.put("updatedAt", memory.getUpdatedAt() == null ? null : memory.getUpdatedAt().toString());
        entry.put("memoryId", memory.getId() == null ? null : memory.getId().toString());
        entry.put("memoryKind", memory.getMemoryKind());
        entry.put("content", injected.content());
        entry.put("contentTruncated", injected.truncated());
        entry.put("contentLength", injected.originalLength());
        entry.put("refs", refs);
        entry.put("tokens", tokens);
        return entry;
    }
    private List<Map<String, Object>> refMetadata(UUID memoryId) {
        if (memoryId == null) {
            return List.of();
        }
        return refs.findByMemoryIdOrderByCreatedAtAsc(memoryId).stream()
                .map(ref -> {
                    Map<String, Object> view = new LinkedHashMap<>();
                    view.put("refKind", ref.getRefKind());
                    view.put("refId", ref.getRefId());
                    view.put("workspaceId", ref.getWorkspaceId() == null ? null
                            : ref.getWorkspaceId().toString());
                    view.put("sessionId", ref.getSessionId() == null ? null
                            : ref.getSessionId().toString());
                    view.put("runId", ref.getRunId() == null ? null : ref.getRunId().toString());
                    view.put("createdAt", ref.getCreatedAt() == null ? null
                            : ref.getCreatedAt().toString());
                    return view;
                })
                .toList();
    }
    private static Map<String, Object> view(String status, List<Map<String, Object>> entries,
                                            boolean truncated, List<String> diagnostics,
                                            int maxEntries, int maxTokens, int usedTokens,
                                            int filteredCount) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("source", SOURCE);
        view.put("status", status);
        view.put("entries", entries);
        view.put("truncated", truncated);
        view.put("diagnostics", List.copyOf(diagnostics));
        view.put("maxEntries", maxEntries);
        view.put("maxTokens", maxTokens);
        view.put("usedTokens", usedTokens);
        view.put("filteredCount", filteredCount);
        return view;
    }
}
