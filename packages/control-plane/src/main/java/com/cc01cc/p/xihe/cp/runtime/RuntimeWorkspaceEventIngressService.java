package com.cc01cc.p.xihe.cp.runtime;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.event.TriggerEventPublisher;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Arrays;
import java.util.Set;
import java.util.UUID;

/**
 * Registers one Runtime source event as the durable trigger fact before any Workspace SSE hint
 * is published.
 */
@Service
public class RuntimeWorkspaceEventIngressService {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> CHANGE_TYPES =
            Set.of("created", "modified", "deleted");

    private final TriggerEventPublisher triggerEvents;

    public RuntimeWorkspaceEventIngressService(TriggerEventPublisher triggerEvents) {
        this.triggerEvents = triggerEvents;
    }

    /**
     * The transaction boundary that must also own the Runtime ingress fact. The caller publishes
     * the UI SSE hint only after this method returns and the transaction has committed.
     */
    @Transactional
    public UUID registerFileChanged(String workspaceId, FileEvent event) {
        UUID workspaceUuid = requireUuid(workspaceId, "workspaceId");
        UUID sourceEventId = requireUuid(event.sourceEventId(), "sourceEventId");
        String path = requireRelativePath(event.path());
        String rootId = requireRootId(event.rootId());
        String changeType = requireChangeType(event.changeType());

        ObjectNode payload = JSON.createObjectNode();
        payload.put("sourceEventId", sourceEventId.toString());
        payload.put("rootId", rootId);
        payload.put("path", path);
        payload.put("changeType", changeType);

        return triggerEvents.publish(new TriggerRecords.EventDraft(
                TriggerTypes.EventType.WORKSPACE_FILE_CHANGED.wireName()
                        + ":" + sourceEventId,
                TriggerTypes.EventType.WORKSPACE_FILE_CHANGED,
                workspaceUuid,
                TriggerTypes.SourceKind.FILE,
                sourceEventId.toString(),
                TriggerTypes.ActorKind.SYSTEM,
                "runtime-file-watcher",
                "workspace_file",
                sourceEventId.toString(),
                null,
                TriggerTypes.Visibility.WORKSPACE,
                Instant.now(),
                payload,
                null,
                null,
                null,
                0));
    }

    private static UUID requireUuid(String value, String field) {
        if (value == null || value.isBlank()) {
            throw invalid(field + " is required");
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException error) {
            throw invalid(field + " must be a UUID");
        }
    }

    private static String requireRelativePath(String value) {
        if (value == null || value.isBlank()
                || value.startsWith("/")
                || value.contains("\\")
                || value.matches("^[A-Za-z]:.*")
                || Arrays.stream(value.split("/", -1)).anyMatch(".."::equals)) {
            throw new CpApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_WORKSPACE_PATH",
                    "path must be a Workspace-relative POSIX path");
        }
        return value;
    }

    private static String requireRootId(String value) {
        if (value == null || value.isBlank()) {
            throw new CpApiException(
                    HttpStatus.BAD_REQUEST,
                    "ROOT_ID_REQUIRED",
                    "rootId is required for a workspace file event");
        }
        if (value.length() > 64
                || value.contains("/")
                || value.contains("\\")
                || value.contains("..")) {
            throw invalid("rootId must be an opaque root identifier");
        }
        return value;
    }

    private static String requireChangeType(String value) {
        if (value == null || !CHANGE_TYPES.contains(value)) {
            throw invalid("changeType must be created, modified or deleted");
        }
        return value;
    }

    private static CpApiException invalid(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail);
    }

    public record FileEvent(
            String sourceEventId,
            String rootId,
            String path,
            String changeType) {
    }
}
