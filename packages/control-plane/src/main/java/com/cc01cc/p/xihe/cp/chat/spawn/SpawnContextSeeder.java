package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.collab.RefResolver;
import com.cc01cc.p.xihe.cp.collab.RefVisibility;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.context.service.EventStoreService;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * task-1880: materialises the two non-history context modes once the spawn child Session exists.
 *
 * <p>{@code fork} delegates to the existing session-fork copy path so a spawn child receives the
 * same visible prefix and attachment copies as a normal fork. {@code refs} resolves only the
 * explicit, caller-visible collaboration refs and writes a system seed; it never scans or injects
 * arbitrary workspace content.</p>
 */
@Component
public class SpawnContextSeeder {

    private static final Set<String> REF_TYPES =
            Set.of("task", "calendar", "announcement", "decision");

    private final SessionForkService sessionForkService;
    private final RefResolver refResolver;
    private final EventStoreService eventStore;
    private final ObjectMapper objectMapper;

    public SpawnContextSeeder(SessionForkService sessionForkService,
                              RefResolver refResolver,
                              EventStoreService eventStore,
                              ObjectMapper objectMapper) {
        this.sessionForkService = sessionForkService;
        this.refResolver = refResolver;
        this.eventStore = eventStore;
        this.objectMapper = objectMapper;
    }

    /** Materialise {@code contextMode=fork}; the source is the parent unless an explicit target is used. */
    public int seedFork(Session source, Session child, String anchorMessageId,
                        String userId, String workspaceId) {
        return sessionForkService.seedSpawnFork(source, child, anchorMessageId, userId, workspaceId);
    }

    /** Resolve and seed the explicit {@code contextRefs} list; zero visible refs fail closed. */
    public int seedRefs(Session child, ChatRun parentRun, SpawnAgents.SpawnArguments arguments) {
        List<RefVisibility.RefKey> refs = parseRefs(arguments.contextRefs());
        List<RefResolver.ResolvedRef> resolved = parentRun.getAgentPrincipalId() == null
                ? refResolver.resolveForHuman(UUID.fromString(parentRun.getUserId()),
                        UUID.fromString(parentRun.getWorkspaceId()), refs, false)
                : refResolver.resolveForAgent(parentRun.getAgentPrincipalId(),
                        UUID.fromString(parentRun.getWorkspaceId()), refs, false);
        if (resolved.isEmpty()) {
            throw new CpApiException(HttpStatus.CONFLICT, "SPAWN_CONTEXT_REFS_UNRESOLVED",
                    "No explicit contextRefs target is visible to this spawn caller");
        }

        ObjectNode seed = objectMapper.createObjectNode();
        seed.put("contextEpoch", UUID.randomUUID().toString());
        ArrayNode messages = seed.putArray("messages");
        ObjectNode message = messages.addObject();
        message.put("role", "system");
        try {
            message.put("content", "Explicit context references:\n"
                    + objectMapper.writeValueAsString(resolved));
        } catch (JacksonException e) {
            throw new IllegalStateException("Failed to serialize spawn contextRefs", e);
        }

        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("source_session_id", parentRun.getSessionId());
        if (parentRun.getUserMessageId() != null) {
            payload.put("anchor_message_id", parentRun.getUserMessageId());
        }
        payload.set("summary_seed", seed);
        eventStore.append(child.getId().toString(), child.getWorkspaceId(), child.getUserId(),
                "session.forked", payload, null, null);
        return resolved.size();
    }

    /** Validate once before approval creation so a malformed ref cannot burn a grant. */
    public void validateRefs(SpawnAgents.SpawnArguments arguments) {
        if (SpawnAgents.CONTEXT_MODE_REFS.equals(arguments.contextMode())) {
            parseRefs(arguments.contextRefs());
        }
    }

    static List<RefVisibility.RefKey> parseRefs(List<String> rawRefs) {
        List<RefVisibility.RefKey> refs = new ArrayList<>(rawRefs.size());
        for (String raw : rawRefs) {
            int separator = raw.indexOf(':');
            if (separator <= 0 || separator == raw.length() - 1) {
                throw SpawnAgents.invalidSpawnArguments();
            }
            String type = raw.substring(0, separator);
            String id = raw.substring(separator + 1);
            if (!REF_TYPES.contains(type)) {
                throw SpawnAgents.invalidSpawnArguments();
            }
            try {
                UUID.fromString(id);
            } catch (IllegalArgumentException invalid) {
                throw SpawnAgents.invalidSpawnArguments();
            }
            refs.add(new RefVisibility.RefKey(type, id));
        }
        return List.copyOf(refs);
    }
}
