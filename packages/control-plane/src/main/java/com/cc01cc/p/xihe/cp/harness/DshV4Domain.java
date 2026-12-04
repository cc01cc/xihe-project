package com.cc01cc.p.xihe.cp.harness;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Normalized DSH {@code session.v4} domain. */
public record DshV4Domain(
        String sourceSessionId,
        Session session,
        List<Edge> edges,
        List<Event> events,
        List<Task> tasks,
        List<Todo> todos,
        List<Subagent> subagents,
        List<Attachment> attachments) implements HarnessDomainPayload {

    public record Session(
            String parentSessionId,
            String origin,
            int delegationDepth,
            int formatVersion,
            String adapterVersion,
            String normalizedSchemaVersion,
            String title,
            String cwdLabel,
            Instant startedAt,
            Instant endedAt,
            String agentPreset,
            String completeness,
            String sourceHash) {
    }

    public record Edge(
            String parentSessionId,
            String childSessionId,
            String relationType,
            int depth,
            long sourceSeq) {
    }

    public record Event(
            long sourceSeq,
            int frameNo,
            int lineNo,
            String eventType,
            String role,
            String toolName,
            Instant occurredAt,
            String contentText,
            String dataJson,
            String contentHash,
            boolean payloadTruncated) {
    }

    public record Task(
            String teamId,
            String taskId,
            long revision,
            String subject,
            String description,
            String status,
            String ownerId,
            String ownerName,
            String blockedByJson,
            String writeScopesJson,
            long sourceSeqFirst,
            long sourceSeqLast,
            boolean deleted) {
    }

    public record Todo(
            long snapshotSeq,
            int position,
            String content,
            String status) {
    }

    public record Subagent(
            String childSessionId,
            String kind,
            String label,
            String mode,
            long sourceSeq,
            String payloadJson) {
    }

    public record Attachment(
            long eventSeq,
            UUID fileId,
            String sourceKind,
            String sourceRef,
            String originalName,
            String mimeType,
            long sizeBytes,
            String status) {
    }
}
