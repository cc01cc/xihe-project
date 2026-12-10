package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.context.service.ContextService;
import com.cc01cc.p.xihe.cp.event.TriggerAssembledFactPublisher;
import com.cc01cc.p.xihe.cp.event.TriggerAssembledPayload;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import com.cc01cc.p.xihe.cp.policy.ToolDescriptorModel;
import com.cc01cc.p.xihe.cp.policy.ToolDescriptorService;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.skill.SkillSnapshotView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * task-1912: turns the three assembled surfaces of one run into guard facts.
 *
 * <p>The chat pipeline publishes {@link SurfacesAssembled} at the one point where every layer
 * exists (after the outbound payload is complete, before the first provider POST). This listener
 * turns it into CP-observable facts only:</p>
 *
 * <ul>
 *   <li><b>context</b> — the configured window (operator {@code maxInputTokens}, else the CP's
 *       conservative default), the CP's own chars/4 estimate of the projected history, whether a
 *       compaction is already applied, and the resolved context source list.</li>
 *   <li><b>tool</b> — the run's {@code toolMode}, the CP-owned built-in tool face, the participant
 *       cap (the declared allow-list) and this run's tool-call history.</li>
 *   <li><b>skill</b> — the admission-frozen skills listing and the run's skill hit records.</li>
 * </ul>
 *
 * <p>Failures are logged and that fact is skipped; the run continues. Publishing is gated inside
 * the publisher on an enabled advice subscription, so an installation without guards writes
 * nothing.</p>
 */
@Component
public class GuardSurfaceFacts {

    private static final Logger logger = LoggerFactory.getLogger(GuardSurfaceFacts.class);

    /** The fallback window when the operator configured none (same value as ContextService). */
    static final long DEFAULT_WINDOW_TOKENS = 128_000L;
    private static final int MAX_SUMMARY = 800;
    private static final int MAX_LIST = 200;

    /**
     * The assembled surfaces of one run, as the chat pipeline resolves them. It carries no trigger
     * types, so a Spring application event keeps every controller/test fixture constructor
     * unchanged while still having exactly one producer.
     */
    public record SurfacesAssembled(
            String sessionId,
            String workspaceId,
            String userId,
            String runId,
            UUID agentPrincipalId,
            ChatRunReadService.ExecutionRun persistedRun,
            String content,
            String toolMode,
            java.util.Map<String, Object> componentSources) {
    }

    private final TriggerAssembledFactPublisher publisher;
    private final ContextService context;
    private final ToolDescriptorService tools;
    private final AgentPrincipalService principals;
    private final ConfigService config;
    private final ObjectMapper mapper;

    public GuardSurfaceFacts(TriggerAssembledFactPublisher publisher, ContextService context,
                             ToolDescriptorService tools,
                             AgentPrincipalService principals,
                             ConfigService config, ObjectMapper mapper) {
        this.publisher = publisher;
        this.context = context;
        this.tools = tools;
        this.principals = principals;
        this.config = config;
        this.mapper = mapper;
    }

    @EventListener
    public void on(SurfacesAssembled event) {
        if (event == null || event.workspaceId() == null || event.runId() == null
                || event.sessionId() == null) {
            return;
        }
        try {
            publish(contextFact(event));
        } catch (RuntimeException failure) {
            log("context", event, failure);
        }
        try {
            publish(toolFact(event));
        } catch (RuntimeException failure) {
            log("tool", event, failure);
        }
        try {
            publish(skillFact(event));
        } catch (RuntimeException failure) {
            log("skill", event, failure);
        }
    }

    TriggerAssembledPayload.Fact contextFact(SurfacesAssembled ctx) {
        long limit = windowTokens(ctx);
        long used = estimateInputTokens(ctx);
        boolean compressed = latestCompaction(ctx) != null;
        List<String> sources = new ArrayList<>();
        if (ctx.componentSources() != null) {
            ctx.componentSources().keySet().stream().sorted().limit(MAX_LIST)
                    .forEach(key -> sources.add("context-source:" + key));
        }
        List<String> refs = new ArrayList<>();
        refs.add("run:" + ctx.runId());
        if (ctx.persistedRun() != null && ctx.persistedRun().context() != null) {
            refs.add("template:" + ctx.persistedRun().context().runId());
        }
        return fact(ctx, TriggerTypes.EventType.RUN_CONTEXT_ASSEMBLED,
                (int) Math.max(0, Math.min(Integer.MAX_VALUE, used)),
                (int) Math.max(1, Math.min(Integer.MAX_VALUE, limit)),
                compressed, sources, "none", "", List.of(), List.of(), List.of(),
                List.of(), List.of(), refs);
    }

    TriggerAssembledPayload.Fact toolFact(SurfacesAssembled ctx) {
        String mode = ctx.toolMode() == null || ctx.toolMode().isBlank() ? "none" : ctx.toolMode();
        List<String> available = new ArrayList<>();
        try {
            List<ToolDescriptorModel.ResolvedTool> resolved =
                    tools.list(ctx.userId(), ctx.workspaceId(), ctx.sessionId());
            resolved.stream().filter(tool -> tool.descriptor().enabled())
                    .limit(MAX_LIST)
                    .forEach(tool -> available.add("tool:" + tool.descriptor().id()));
        } catch (RuntimeException unreadable) {
            logger.warn("[LIFECYCLE] service=cp event=guard_tool_descriptors_unreadable"
                    + " runId={} failureType={}", ctx.runId(),
                    unreadable.getClass().getSimpleName());
        }
        List<String> allowed = new ArrayList<>();
        JsonNode cap = capAtoms(ctx);
        if (cap != null && cap.isArray()) {
            for (JsonNode atom : cap) {
                String action = atom.path("actionClass").asText("");
                if (!action.isBlank() && allowed.size() < MAX_LIST) {
                    allowed.add(action);
                }
            }
        }
        return fact(ctx, TriggerTypes.EventType.TOOL_SURFACE_ASSEMBLED, 0, 0, false,
                List.of(), mode, summary(ctx.content()), available, allowed, List.of(),
                List.of(), List.of(), List.of("run:" + ctx.runId()));
    }

    TriggerAssembledPayload.Fact skillFact(SurfacesAssembled ctx) {
        JsonNode snapshot = ctx.persistedRun() == null || ctx.persistedRun().context() == null
                ? null : ctx.persistedRun().context().skillsSnapshot();
        List<String> bound = new ArrayList<>();
        SkillSnapshotView view = SkillSnapshotView.of(snapshot);
        if (view != null) {
            view.items().stream().limit(MAX_LIST)
                    .forEach(item -> bound.add("skill:" + item.skillId()));
        }
        return fact(ctx, TriggerTypes.EventType.SKILL_SURFACE_ASSEMBLED, 0, 0, false,
                List.of(), "none", summary(ctx.content()), List.of(), List.of(), List.of(),
                bound, List.of(), List.of("run:" + ctx.runId()));
    }

    /**
     * The participant cap resolved from the same Responder the lease used. A run without a
     * Responder, or an unreadable cap, answers {@code null} — which reads as "no declared
     * allow-list", i.e. the advisor must ask, never assume.
     */
    private JsonNode capAtoms(SurfacesAssembled ctx) {
        if (ctx.persistedRun() == null || ctx.workspaceId() == null
                || ctx.agentPrincipalId() == null) {
            return null;
        }
        try {
            return principals.resolveCapFor(ctx.agentPrincipalId(),
                    UUID.fromString(ctx.workspaceId()));
        } catch (RuntimeException unreadable) {
            logger.warn("[LIFECYCLE] service=cp event=guard_cap_unreadable runId={}"
                    + " failureType={}", ctx.runId(), unreadable.getClass().getSimpleName());
            return null;
        }
    }

    private long windowTokens(SurfacesAssembled ctx) {
        String model = ctx.persistedRun() == null ? null : ctx.persistedRun().model();
        try {
            if (model != null && !model.isBlank()) {
                JsonNode models = mapper.readTree(config.resolveConfigured("model-config",
                        "models", parseUuid(ctx.userId()), parseUuid(ctx.workspaceId())));
                JsonNode modelNode = models == null ? null : models.path(model);
                if (modelNode != null && modelNode.hasNonNull("maxInputTokens")) {
                    return modelNode.get("maxInputTokens").asLong();
                }
            }
            JsonNode defaults = mapper.readTree(config.resolveConfigured("model-config",
                    "defaults", parseUuid(ctx.userId()), parseUuid(ctx.workspaceId())));
            if (defaults != null && defaults.hasNonNull("maxInputTokens")) {
                return defaults.get("maxInputTokens").asLong();
            }
        } catch (Exception unreadable) {
            logger.warn("[LIFECYCLE] service=cp event=guard_context_window_unresolved"
                    + " runId={}", ctx.runId());
        }
        return DEFAULT_WINDOW_TOKENS;
    }

    /** The CP's own chars/4 estimate — the same estimator the compaction path uses. */
    private long estimateInputTokens(SurfacesAssembled ctx) {
        try {
            JsonNode snapshot = context.getSnapshot(ctx.sessionId(), ctx.workspaceId(),
                    ctx.userId(), 0L);
            if (snapshot != null) {
                return Math.max(1L, snapshot.toString().length() / 4L);
            }
        } catch (RuntimeException unreadable) {
            logger.warn("[LIFECYCLE] service=cp event=guard_context_estimate_unavailable"
                    + " runId={}", ctx.runId());
        }
        return 0L;
    }

    private JsonNode latestCompaction(SurfacesAssembled ctx) {
        if (ctx.persistedRun() == null || ctx.persistedRun().branchId() == null) {
            return null;
        }
        try {
            return context.latestCompaction(ctx.sessionId(), ctx.persistedRun().branchId());
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    private TriggerAssembledPayload.Fact fact(SurfacesAssembled ctx, TriggerTypes.EventType type,
                                              int used, int limit, boolean compressed,
                                              List<String> sources, String toolMode,
                                              String taskSummary, List<String> available,
                                              List<String> allowed, List<String> history,
                                              List<String> bound, List<String> hits,
                                              List<String> refs) {
        return new TriggerAssembledPayload.Fact(
                type,
                UUID.fromString(ctx.workspaceId()),
                ctx.runId(),
                ctx.sessionId(),
                ctx.agentPrincipalId(),
                UUID.fromString(ctx.userId()),
                used, limit, compressed, sources, toolMode, taskSummary, available, allowed,
                history, bound, hits, refs, Instant.now());
    }

    private void publish(TriggerAssembledPayload.Fact fact) {
        publisher.publish(fact);
    }

    private static String summary(String content) {
        if (content == null || content.isBlank()) {
            return "";
        }
        String value = content.strip();
        return value.length() <= MAX_SUMMARY ? value : value.substring(0, MAX_SUMMARY);
    }

    private static UUID parseUuid(String value) {
        try {
            return value == null || value.isBlank() ? null : UUID.fromString(value);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static void log(String surface, SurfacesAssembled ctx, RuntimeException failure) {
        logger.warn("[LIFECYCLE] service=cp event=guard_{}_fact_failed runId={} failureType={}",
                surface, ctx.runId(), failure.getClass().getSimpleName());
    }
}
