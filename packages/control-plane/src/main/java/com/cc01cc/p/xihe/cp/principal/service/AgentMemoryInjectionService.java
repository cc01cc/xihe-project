package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.principal.repository.MemoryRefRepository;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * PLAN-0629 M1-4 (D29-20): the per-run memory injection snapshot handed to the Agent's system slot.
 *
 * <p>This is the CP half of the read path; the Agent half ({@code context/builder.py}) only renders
 * what arrives here and charges it against the run's single injection budget pool. Splitting it this way
 * keeps the ordering/limit rule in one place (CP owns the data) and the budget in one place (Agent
 * owns {@code charge_assembly}).</p>
 *
 * <p>Frozen selection rule (D29-20 / task book): rows of exactly one {@code (owner_kind, principal)}
 * with {@code status='active' AND deleted_at IS NULL}, ordered
 * <b>pinned DESC, then updated_at DESC</b> (the {@code type='profile'} key is gone with V106), capped
 * by both {@code maxEntries} and {@code maxTokens}. Candidates (passive writes, D29-26/27) are never
 * injected in v1; a soft-deleted row is gone.</p>
 *
 * <p>Token estimate: {@code chars / 2}, deliberately the same conservative rule as the Agent's
 * {@code injection_budget.conservative_token_count} — the two sides must agree, or CP would hand over
 * more text than the budget pool can charge and the Agent would have to drop it after the fact.</p>
 *
 * <p>Output is plain {@code Map}/{@code List}/scalars on purpose: 0633 C1 forbids a Jackson-2
 * {@code JsonNode} leaving a response/SSE/snapshot (Boot 4 serialises it as bean metadata).</p>
 */
@Service
public class AgentMemoryInjectionService {

    /** CP-side entry cap when a component omits it; a UX bound, not a D27-22 number. */
    public static final int DEFAULT_MAX_ENTRIES = 24;
    /**
     * D27-22 fallback: the memory cap is {@code 4% * window} and this is the value used when the
     * window is unknown ({@code MEMORY_FALLBACK_CAP_TOKENS} in {@code context/injection_budget.py}).
     * The floor is {@code 2% * window} and is enforced by the Agent budget pool, not here.
     */
    public static final int DEFAULT_MAX_TOKENS = 4_000;
    public static final int MAX_ENTRIES_UPPER = 500;
    public static final int MAX_TOKENS_UPPER = 100_000;

    /**
     * task-1931: the most injected characters one memory row may contribute.
     *
     * <p>512 UTF-16 units is about 256 conservative tokens. It leaves room for the default 24
     * entries under a 128k window's 4% cap while forcing the budget to trim unusually large rows;
     * it is a display bound, not a second budget rule.</p>
     */
    public static final int MAX_INJECTED_CONTENT_CHARS = 512;
    private static final String SUMMARY_TRUNCATION_MARKER = "…";

    public static final String STATUS_READY = "ready";
    public static final String STATUS_EMPTY = "empty";
    public static final String STATUS_TRUNCATED = "truncated";
    public static final String STATUS_FAILED = "failed";

    /**
     * PLAN-0629 M1-5: the {@code source} discriminator of this component view, mirroring
     * {@code SkillCatalogSourceService.SOURCE} ({@code "skill_bindings"}). The Agent fills the
     * {@code ${xh.agent_memory}} slot by matching this tag, so a component source must be
     * self-describing instead of recognised by its shape (two views with the same keys would
     * otherwise be indistinguishable).
     */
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

    /**
     * @param maxEntries positive entry cap (already bounded by the caller)
     * @param maxTokens positive token cap (already bounded by the caller)
     * @return the component source document for this instance (plain JSON)
     */
    public Map<String, Object> snapshot(UUID principalId, UUID authzWorkspaceId, int maxEntries, int maxTokens) {
        return snapshot(principalId, authzWorkspaceId, null, null, null, maxEntries, maxTokens);
    }

    /** task-1931: the run-aware overload without an explicit audit actor. */
    public Map<String, Object> snapshot(UUID principalId, UUID authzWorkspaceId,
                                        String runId, UUID actingForUserId,
                                        int maxEntries, int maxTokens) {
        return snapshot(principalId, authzWorkspaceId, runId, null, actingForUserId,
                maxEntries, maxTokens);
    }

    /**
     * task-1931: the run-aware overload.
     *
     * @param runId the verified run this snapshot belongs to; null for legacy callers, which then
     *     cannot receive user-partition rows
     * @param actorUserId the run's data subject for durable audit only; it never selects rows
     * @param actingForUserId the verified acting user (task-1910) when the principal serves that
     *     user; null means "no user partition may enter this snapshot"
     */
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
            // PLAN-0678 T2.3: "nothing to inject" must be distinguishable from "injection skipped".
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

    /**
     * A source document that injects nothing but says why (the Agent renders the component as empty and
     * keeps the diagnostic). Used for a run without a resolvable principal/workspace and for an invalid
     * session↔workspace binding — never as a silent fallback to a wider scope.
     */
    public static Map<String, Object> unavailable(int maxEntries, int maxTokens, String diagnostic) {
        return view(STATUS_FAILED, List.of(), false, List.of(diagnostic), maxEntries, maxTokens, 0,
                0);
    }

    /**
     * Same rule as {@code injection_budget.conservative_token_count}: pessimistic (char/2) so the
     * Agent budget pool never has to drop text CP already promised.
     */
    public static int estimateTokens(String content) {
        if (content == null || content.isEmpty()) {
            return 0;
        }
        return Math.max(1, content.length() / 2);
    }

    /**
     * task-1931: bounded system-slot text for one memory row.
     *
     * <p>The cut is UTF-16 safe: a surrogate pair is never split, so the Agent receives valid
     * text even when the stored body is non-BMP. {@code originalLength} counts Unicode code points,
     * the same character vocabulary used elsewhere in CP. This helper only projects text; it never
     * mutates the JPA entity, which belongs to a read-only transaction.</p>
     */
    public static InjectedContent summarize(String content) {
        if (content == null) {
            return new InjectedContent("", 0, false);
        }
        int originalLength = content.codePointCount(0, content.length());
        if (content.length() <= MAX_INJECTED_CONTENT_CHARS) {
            return new InjectedContent(content, originalLength, false);
        }
        int cut = MAX_INJECTED_CONTENT_CHARS - SUMMARY_TRUNCATION_MARKER.length();
        // The marker replaces the cut tail. If the first dropped unit is a low surrogate, step
        // back once so the retained text ends on a whole pair rather than half of one.
        if (cut > 0 && Character.isLowSurrogate(content.charAt(cut))) {
            cut--;
        }
        return new InjectedContent(
                content.substring(0, cut) + SUMMARY_TRUNCATION_MARKER,
                originalLength,
                true);
    }

    /** The one text and its disclosure metadata that enter the system slot and the token cut. */
    public record InjectedContent(String content, int originalLength, boolean truncated) {}

    private static String auditActor(UUID actorUserId) {
        return actorUserId == null ? null : actorUserId.toString();
    }

    private Map<String, Object> entry(MemoryRetrievalService.Admission admission) {
        AgentMemory memory = admission.memory();
        InjectedContent injected = admission.injected();
        return entry(memory, injected, admission.tokens(), refMetadata(memory.getId()));
    }

    /**
     * The wire shape of one injected memory row. Kept package-private and free of Spring state so
     * a unit test can pin the field names the Agent reads ({@code agent_memory.py} consumes
     * {@code content}, and the budget-pool key is its hash).
     */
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

    /**
     * Metadata only: kind/id/coordinates, never a locator, excerpt or content. The default
     * injection carries refs so the Agent can decide what to expand under its own authorization.
     */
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
