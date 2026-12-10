package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.principal.entity.MemoryRef;
import com.cc01cc.p.xihe.cp.principal.repository.MemoryRefRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * task-2006: the structured provenance refs of one memory write.
 *
 * <p>Ref validation is server-side: the caller cannot supply an unbounded locator, an arbitrary
 * {@code ref_kind}, or an excerpt hash without its locator. Writing is idempotent on the same
 * coordinates, so a retried explicit write or a durable dedupe hit cannot grow duplicate refs.</p>
 */
@Service
public class MemoryRefWriter {

    private final MemoryRefRepository refs;

    public MemoryRefWriter(MemoryRefRepository refs) {
        this.refs = refs;
    }

    public long count(AgentMemory memory) {
        return refs.countByMemoryId(memory.getId());
    }

    /**
     * Validates the bounded ref vocabulary. A {@code null} list means "no refs"; each ref is
     * re-checked against the same constants the database uses.
     */
    public List<MemoryWriteService.Ref> validate(List<MemoryWriteService.Ref> requested) {
        if (requested == null) {
            return List.of();
        }
        List<MemoryWriteService.Ref> validated = new ArrayList<>(requested.size());
        for (MemoryWriteService.Ref ref : requested) {
            if (ref == null) {
                throw invalid("memory ref must not be null");
            }
            String kind = ref.refKind();
            if (kind == null || !MemoryRef.REF_KINDS.contains(kind)) {
                throw invalid("memory ref kind must be one of " + MemoryRef.REF_KINDS);
            }
            String refId = requireBounded("memory ref id", ref.refId(), MemoryRef.MAX_REF_ID_LENGTH);
            String locator = optionalBounded("memory ref locator", ref.locator(),
                    MemoryRef.MAX_LOCATOR_LENGTH);
            String excerptHash = requireExcerptHash(ref.excerptHash());
            if (excerptHash != null && locator == null) {
                throw invalid("memory ref with an excerpt hash must carry its locator");
            }
            validated.add(new MemoryWriteService.Ref(kind, refId, ref.workspaceId(), ref.sessionId(),
                    ref.runId(), locator, excerptHash));
        }
        return List.copyOf(validated);
    }

    /**
     * Writes the refs that this memory does not carry yet. The same coordinates are a no-op, so a
     * repeated explicit write stays idempotent.
     */
    public void writeIfAbsent(AgentMemory memory, List<MemoryWriteService.Ref> requested) {
        if (requested.isEmpty()) {
            return;
        }
        List<MemoryRef> existing = new ArrayList<>(
                refs.findByMemoryIdOrderByCreatedAtAsc(memory.getId()));
        for (MemoryWriteService.Ref ref : requested) {
            if (existing.stream().anyMatch(row -> sameRef(row, ref))) {
                continue;
            }
            MemoryRef row = new MemoryRef();
            row.setMemoryId(memory.getId());
            row.setRefKind(ref.refKind());
            row.setRefId(ref.refId());
            row.setWorkspaceId(ref.workspaceId());
            row.setSessionId(ref.sessionId());
            row.setRunId(ref.runId());
            row.setLocator(ref.locator());
            row.setExcerptHash(ref.excerptHash());
            existing.add(refs.saveAndFlush(row));
        }
    }

    private static boolean sameRef(MemoryRef row, MemoryWriteService.Ref ref) {
        return Objects.equals(row.getRefKind(), ref.refKind())
                && Objects.equals(row.getRefId(), ref.refId())
                && Objects.equals(row.getWorkspaceId(), ref.workspaceId())
                && Objects.equals(row.getSessionId(), ref.sessionId())
                && Objects.equals(row.getRunId(), ref.runId())
                && Objects.equals(row.getLocator(), ref.locator())
                && Objects.equals(row.getExcerptHash(), ref.excerptHash());
    }

    private static String requireExcerptHash(String value) {
        if (value == null) {
            return null;
        }
        if (value.length() != MemoryRef.EXCERPT_HASH_LENGTH
                || !value.matches("^[0-9a-f]{64}$")) {
            throw invalid("memory ref excerpt hash must be 64 lowercase hex characters");
        }
        return value;
    }

    private static String requireBounded(String label, String value, int maxLength) {
        if (value == null || value.isBlank() || value.length() > maxLength) {
            throw invalid(label + " must be 1.." + maxLength + " characters");
        }
        return value;
    }

    private static String optionalBounded(String label, String value, int maxLength) {
        if (value == null) {
            return null;
        }
        if (value.isBlank() || value.length() > maxLength) {
            throw invalid(label + " must be 1.." + maxLength + " characters");
        }
        return value;
    }

    private static CpApiException invalid(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail);
    }
}
