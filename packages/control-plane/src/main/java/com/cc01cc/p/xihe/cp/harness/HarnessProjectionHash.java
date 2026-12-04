package com.cc01cc.p.xihe.cp.harness;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;

/** Deterministic hash over the normalized DSH v4 projection. */
final class HarnessProjectionHash {

    private HarnessProjectionHash() {
    }

    static String dshV4(DshV4Domain domain) {
        StringBuilder canonical = new StringBuilder();
        DshV4Domain.Session session = domain.session();
        canonical.append("session|").append(domain.sourceSessionId()).append('|')
                .append(nullSafe(session.parentSessionId())).append('|')
                .append(nullSafe(session.origin())).append('|')
                .append(session.delegationDepth()).append('|')
                .append(nullSafe(session.title())).append('\n');
        domain.edges().stream()
                .sorted(Comparator.comparing(DshV4Domain.Edge::parentSessionId)
                        .thenComparing(DshV4Domain.Edge::childSessionId))
                .forEach(edge -> canonical.append("edge|")
                        .append(edge.parentSessionId()).append('|')
                        .append(edge.childSessionId()).append('|')
                        .append(edge.relationType()).append('|')
                        .append(edge.depth()).append('\n'));
        domain.events().stream()
                .sorted(Comparator.comparingLong(DshV4Domain.Event::sourceSeq))
                .forEach(event -> canonical.append("event|")
                        .append(event.sourceSeq()).append('|')
                        .append(event.frameNo()).append('|')
                        .append(event.lineNo()).append('|')
                        .append(event.eventType()).append('|')
                        .append(event.contentHash()).append('\n'));
        domain.tasks().stream()
                .sorted(Comparator.comparing(DshV4Domain.Task::teamId)
                        .thenComparing(DshV4Domain.Task::taskId))
                .forEach(task -> canonical.append("task|")
                        .append(task.teamId()).append('|')
                        .append(task.taskId()).append('|')
                        .append(task.revision()).append('|')
                        .append(task.status()).append('|')
                        .append(task.deleted()).append('|')
                        .append(task.sourceSeqFirst()).append('|')
                        .append(task.sourceSeqLast()).append('\n'));
        domain.todos().stream()
                .sorted(Comparator.comparingInt(DshV4Domain.Todo::position))
                .forEach(todo -> canonical.append("todo|")
                        .append(todo.snapshotSeq()).append('|')
                        .append(todo.position()).append('|')
                        .append(todo.content()).append('|')
                        .append(todo.status()).append('\n'));
        domain.subagents().stream()
                .sorted(Comparator.comparing(DshV4Domain.Subagent::childSessionId)
                        .thenComparing(DshV4Domain.Subagent::kind))
                .forEach(subagent -> canonical.append("subagent|")
                        .append(nullSafe(subagent.childSessionId())).append('|')
                        .append(subagent.kind()).append('|')
                        .append(subagent.sourceSeq()).append('\n'));
        return sha256(canonical.toString().getBytes(StandardCharsets.UTF_8));
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }

    private static String nullSafe(String value) {
        return value == null ? "" : value;
    }
}
