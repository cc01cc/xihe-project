package com.cc01cc.p.xihe.cp.workspace.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.TaskExecutionLink;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceTask;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import org.springframework.http.HttpStatus;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Pure validation, dependency, and projection rules for {@link WorkspaceTaskService}. */
final class WorkspaceTaskSupport {

    static final int SUBJECT_MAX = 200;
    static final int TEXT_MAX = 16384;
    static final int OWNER_NAME_MAX = 128;
    static final int REF_MAX = 32;
    static final int BLOCKED_BY_MAX = 50;

    private WorkspaceTaskSupport() {}

    static void applyInput(UUID workspaceId, WorkspaceTask row, WorkspaceTaskService.TaskInput input,
                           List<WorkspaceTask> all, UUID selfId) {
        if (input == null) {
            throw badRequest("request body is required");
        }
        String subject = requireText(input.subject(), SUBJECT_MAX, "subject");
        String description = optionalText(input.description(), TEXT_MAX, "description");
        String acceptance = optionalText(input.acceptanceCriteria(), TEXT_MAX, "acceptanceCriteria");
        String ownerName = optionalText(input.ownerName(), OWNER_NAME_MAX, "ownerName");
        String ownerKind = trimToNull(input.ownerKind());
        UUID ownerId = parseOptionalUuid(input.ownerPrincipalId(), "ownerPrincipalId");
        if (ownerKind != null && !WorkspaceTask.OWNER_KIND_HUMAN.equals(ownerKind)
                && !WorkspaceTask.OWNER_KIND_AGENT.equals(ownerKind)) {
            throw badRequest("ownerKind must be human or agent");
        }
        if ((ownerKind == null) != (ownerId == null)) {
            throw badRequest("ownerKind and ownerPrincipalId must be provided together");
        }
        List<String> blockedBy = normalizeBlockedBy(input.blockedBy(), selfId);
        validateDependencies(workspaceId, blockedBy, all, selfId);
        List<WorkspaceTaskService.TaskRef> refs = normalizeRefs(input.refs());
        row.setSubject(subject);
        row.setDescription(description);
        row.setAcceptanceCriteria(acceptance);
        row.setBlockedBy(jsonArray(blockedBy));
        row.setRefs(refsJson(refs));
        row.setOwnerKind(ownerKind);
        row.setOwnerPrincipalId(ownerId);
        row.setOwnerName(ownerName);
    }

    static List<WorkspaceTaskService.TaskView> views(List<WorkspaceTask> rows,
                                                      List<WorkspaceTask> all,
                                                      List<TaskExecutionLink> linkRows) {
        Map<UUID, List<TaskExecutionLink>> byTask = new HashMap<>();
        for (TaskExecutionLink link : linkRows) {
            byTask.computeIfAbsent(link.getTaskId(), ignored -> new ArrayList<>()).add(link);
        }
        return views(rows, all, byTask);
    }

    static List<WorkspaceTaskService.TaskView> views(
            List<WorkspaceTask> rows, List<WorkspaceTask> all,
            Map<UUID, List<TaskExecutionLink>> linksByTask) {
        return rows.stream()
                .map(row -> view(row, all, linksByTask.getOrDefault(row.getId(), List.of())))
                .toList();
    }

    static WorkspaceTaskService.TaskView view(WorkspaceTask row, List<WorkspaceTask> all,
                                               List<TaskExecutionLink> executionLinks) {
        return new WorkspaceTaskService.TaskView(
                row.getId().toString(),
                row.getWorkspaceId().toString(),
                row.getTaskNo(),
                row.getRevision(),
                row.getSubject(),
                row.getDescription(),
                row.getAcceptanceCriteria(),
                row.getStatus(),
                blocked(row, all),
                row.getOwnerKind(),
                row.getOwnerPrincipalId() == null ? null : row.getOwnerPrincipalId().toString(),
                row.getOwnerName(),
                blockedBy(row),
                refs(row),
                row.getCreatedByUserId() == null ? null : row.getCreatedByUserId().toString(),
                row.getCompletedByUserId() == null ? null : row.getCompletedByUserId().toString(),
                row.getCompletedAt(),
                row.getCreatedAt(),
                row.getUpdatedAt(),
                executionLinks.stream().map(WorkspaceTaskSupport::executionView).toList());
    }

    static WorkspaceTaskService.CompletionFact completionFact(WorkspaceTask row) {
        return new WorkspaceTaskService.CompletionFact(
                "workspace_task.completed",
                "workspace_task.completed:" + row.getId() + ":" + row.getRevision(),
                row.getId().toString(),
                row.getRevision(),
                row.getWorkspaceId().toString(),
                row.getCompletedByUserId().toString(),
                row.getCompletedAt().toString(),
                row.getOwnerPrincipalId() == null ? null : row.getOwnerPrincipalId().toString(),
                refs(row));
    }

    static void requireRevision(WorkspaceTask row, long expectedRevision) {
        if (row.getRevision() != expectedRevision) {
            throw conflict("expectedRevision does not match the current revision");
        }
    }

    static void requireStatus(WorkspaceTask row, String status, String action) {
        if (!status.equals(row.getStatus())) {
            throw conflict("only " + status + " tasks may " + action);
        }
    }

    static void requireMutable(WorkspaceTask row, String action) {
        if (!WorkspaceTask.STATUS_PENDING.equals(row.getStatus())
                && !WorkspaceTask.STATUS_IN_PROGRESS.equals(row.getStatus())) {
            throw conflict("completed or deleted tasks may not " + action);
        }
    }

    static UUID parseOptionalUuid(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException invalid) {
            throw badRequest(field + " must be a UUID");
        }
    }

    static String requireText(String raw, int max, String field) {
        String value = trimToNull(raw);
        if (value == null) {
            throw badRequest(field + " is required");
        }
        if (value.length() > max) {
            throw badRequest(field + " exceeds " + max + " chars");
        }
        return value;
    }

    static CpApiException badRequest(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail);
    }

    static CpApiException notFound(String detail) {
        return new CpApiException(HttpStatus.NOT_FOUND, "WORKSPACE_TASK_NOT_FOUND", detail);
    }

    static CpApiException conflict(String detail) {
        return new CpApiException(HttpStatus.CONFLICT, "WORKSPACE_TASK_CONFLICT", detail);
    }

    private static WorkspaceTaskService.ExecutionView executionView(TaskExecutionLink link) {
        return new WorkspaceTaskService.ExecutionView(
                link.getId().toString(),
                link.getSessionId() == null ? null : link.getSessionId().toString(),
                link.getRunId() == null ? null : link.getRunId().toString(),
                link.getAgentPrincipalId() == null ? null : link.getAgentPrincipalId().toString(),
                link.getRetiredAt() != null,
                link.getRetiredAt(),
                link.getCreatedAt());
    }

    static boolean blocked(WorkspaceTask row, List<WorkspaceTask> all) {
        if (!WorkspaceTask.STATUS_PENDING.equals(row.getStatus())) {
            return false;
        }
        Map<UUID, WorkspaceTask> byId = new HashMap<>();
        for (WorkspaceTask task : all) {
            byId.put(task.getId(), task);
        }
        for (String raw : blockedBy(row)) {
            UUID id;
            try {
                id = UUID.fromString(raw);
            } catch (IllegalArgumentException invalid) {
                return true;
            }
            WorkspaceTask dependency = byId.get(id);
            if (dependency == null
                    || !WorkspaceTask.STATUS_COMPLETED.equals(dependency.getStatus())) {
                return true;
            }
        }
        return false;
    }

    private static List<String> normalizeBlockedBy(List<String> raw, UUID selfId) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        if (raw.size() > BLOCKED_BY_MAX) {
            throw badRequest("blockedBy exceeds " + BLOCKED_BY_MAX + " entries");
        }
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (String value : raw) {
            UUID id = parseOptionalUuid(value, "blockedBy");
            if (id == null) {
                throw badRequest("blockedBy entries must be UUIDs");
            }
            if (selfId != null && selfId.equals(id)) {
                throw badRequest("a task cannot depend on itself");
            }
            unique.add(id.toString());
        }
        return List.copyOf(unique);
    }

    private static void validateDependencies(UUID workspaceId, List<String> blockedBy,
                                             List<WorkspaceTask> all, UUID selfId) {
        if (blockedBy.isEmpty()) {
            return;
        }
        Map<UUID, WorkspaceTask> byId = new HashMap<>();
        for (WorkspaceTask task : all) {
            byId.put(task.getId(), task);
        }
        Set<UUID> proposed = new HashSet<>();
        for (String dep : blockedBy) {
            UUID depId = UUID.fromString(dep);
            if (!byId.containsKey(depId)) {
                throw badRequest("blockedBy references a task outside workspace " + workspaceId);
            }
            proposed.add(depId);
        }
        if (selfId == null || !byId.containsKey(selfId)) {
            return;
        }
        Map<UUID, Set<UUID>> edges = new HashMap<>();
        for (WorkspaceTask task : all) {
            edges.put(task.getId(), task.getId().equals(selfId)
                    ? new HashSet<>(proposed)
                    : new HashSet<>(dependencyIds(task)));
        }
        ArrayDeque<UUID> pending = new ArrayDeque<>(proposed);
        Set<UUID> seen = new HashSet<>();
        while (!pending.isEmpty()) {
            UUID current = pending.removeFirst();
            if (current.equals(selfId)) {
                throw badRequest("blockedBy would create a dependency cycle");
            }
            if (!seen.add(current)) {
                continue;
            }
            pending.addAll(edges.getOrDefault(current, Set.of()));
        }
    }

    private static Set<UUID> dependencyIds(WorkspaceTask task) {
        Set<UUID> ids = new HashSet<>();
        for (String raw : blockedBy(task)) {
            try {
                ids.add(UUID.fromString(raw));
            } catch (IllegalArgumentException ignored) {
                // Malformed stored ids remain blockers in blocked(); cycle walking uses typed ids.
            }
        }
        return ids;
    }

    private static List<String> blockedBy(WorkspaceTask task) {
        List<String> values = new ArrayList<>();
        JsonNode node = task.getBlockedBy();
        if (node != null && node.isArray()) {
            for (JsonNode entry : node) {
                if (entry.isTextual() && !entry.asText().isBlank()) {
                    values.add(entry.asText());
                }
            }
        }
        return values;
    }

    private static List<WorkspaceTaskService.TaskRef> refs(WorkspaceTask task) {
        List<WorkspaceTaskService.TaskRef> values = new ArrayList<>();
        JsonNode node = task.getRefs();
        if (node != null && node.isArray()) {
            for (JsonNode entry : node) {
                if (entry.isObject() && entry.path("kind").isTextual()
                        && entry.path("id").isTextual()) {
                    values.add(new WorkspaceTaskService.TaskRef(
                            entry.path("kind").asText(), entry.path("id").asText()));
                }
            }
        }
        return values;
    }

    private static List<WorkspaceTaskService.TaskRef> normalizeRefs(
            List<WorkspaceTaskService.TaskRef> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        if (raw.size() > REF_MAX) {
            throw badRequest("refs exceeds " + REF_MAX + " entries");
        }
        List<WorkspaceTaskService.TaskRef> values = new ArrayList<>();
        for (WorkspaceTaskService.TaskRef ref : raw) {
            if (ref == null) {
                throw badRequest("refs contains a null entry");
            }
            values.add(new WorkspaceTaskService.TaskRef(
                    requireText(ref.kind(), 32, "refs.kind"),
                    requireText(ref.id(), 200, "refs.id")));
        }
        return List.copyOf(values);
    }

    private static JsonNode jsonArray(List<String> values) {
        ArrayNode array = JsonNodeFactory.instance.arrayNode();
        values.forEach(array::add);
        return array;
    }

    private static JsonNode refsJson(List<WorkspaceTaskService.TaskRef> refs) {
        ArrayNode array = JsonNodeFactory.instance.arrayNode();
        for (WorkspaceTaskService.TaskRef ref : refs) {
            var object = JsonNodeFactory.instance.objectNode();
            object.put("kind", ref.kind());
            object.put("id", ref.id());
            array.add(object);
        }
        return array;
    }

    private static String optionalText(String raw, int max, String field) {
        String value = trimToNull(raw);
        if (value != null && value.length() > max) {
            throw badRequest(field + " exceeds " + max + " chars");
        }
        return value;
    }

    private static String trimToNull(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        return value.isEmpty() ? null : value;
    }
}
