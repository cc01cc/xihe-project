package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.context.service.EventStoreService;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import com.cc01cc.p.xihe.cp.chat.service.WakeDispatchService;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * PLAN-0630 M3 (T3.1-T3.5): the wake chain walks the durable edges — the in-memory
 * {@code WakeChainRegistry} is gone.
 *
 * <p>Single choke point: {@code ChatSubmissionService.persistAssistantResponse} forwards every
 * assistant text here. Mentions found in an agent's output wake the next link — through the
 * SAME {@link WakeDispatchService#fire} as mentions and schedules (one entry, three triggers).
 * Every gate reads the chain fresh from the run rows ({@link DelegationChainWalker#walkFromRun},
 * &le; 10 hops, one primary-key read per hop), so a CP restart continues the same logical chain
 * instead of resetting it (design §4.2):</p>
 *
 * <ul>
 *   <li><b>depth (T3.4)</b>: two readings off one walk, each against its own ceiling, both
 *       fail-closed. The would-be child sits at {@code wakeDepth = hops} (user message = 0, the
 *       first woken agent = 1 — a root run is its own single-node path) and inherits
 *       {@code spawnDepth = spawnHops} (a wake hop never adds a spawn edge). The wake hop refuses
 *       with {@code depth_exceeded} when {@code wakeDepth > agent-config.wakeChainMaxDepth},
 *       and with {@code delegation_limit_exceeded} when
 *       {@code spawnDepth >} the root principal's delegation maxDepth — the SAME effective limit
 *       {@link DelegationBudgetService#maxSpawnDepth} computes for the spawn gate, so 委托深度 has
 *       one definition. The wake-depth gate runs first: it is the chain's own ceiling.</li>
 *   <li><b>cycle (T3.3)</b>: the key is the principal, not the participant — the path already
 *       carries the principal of the agent that ran each hop ({@code principalPath}), so the same
 *       agent appearing in two sessions of the path (e.g. a spawn child that inherits the parent
 *       principal) is caught. In-session this is equivalent to the old participantId key
 *       (participant→principal is 1:1); the only behavior change is the cross-session case, which
 *       is the fix (design §3.2).</li>
 *   <li><b>broken chain</b>: a missing parent run or a missing ancestor row refuses with
 *       {@code ancestor_missing}/{@code tree_broken} — an orphan is never read as a depth-0 root
 *       (D30-08, shared with the spawn gate).</li>
 *   <li><b>refusals never create a run</b> — they are {@code wake_dispatch} events
 *       ({@code outcome=chain_refused}) plus one {@code wake_chain_refused} line, the M4 audit
 *       surface. Zero new event names (T3.5, design §7.1): every refusal cause rides the single
 *       frozen event name in its {@code reason} field —
 *       {@code cycle|depth_exceeded|ancestor_missing|tree_broken|delegation_limit_exceeded|
 *       root_principal_missing|policy_unreadable} — and the payload gains
 *       {@code parentRunId}/{@code rootRunId}/{@code wakeDepth}/{@code spawnDepth} fields only.</li>
 * </ul>
 */
@Service
public class WakeChainService {

    private static final Logger logger = LoggerFactory.getLogger(WakeChainService.class);
    static final String EVENT_WAKE_DISPATCH = "wake_dispatch";
    static final int DEFAULT_MAX_DEPTH = 3;

    private final SessionRepository sessionRepository;
    private final SessionParticipantService participantService;
    private final WakeDispatchService wakeDispatchService;
    private final EventStoreService eventStoreService;
    private final ConfigService configService;
    private final ObjectMapper objectMapper;
    private final ChatRunRepository chatRunRepository;
    private final DelegationBudgetService delegationBudgetService;
    private final DelegationChainWalker chainWalker;

    public WakeChainService(SessionRepository sessionRepository,
                            SessionParticipantService participantService,
                            WakeDispatchService wakeDispatchService,
                            EventStoreService eventStoreService,
                            ConfigService configService,
                            ObjectMapper objectMapper,
                            ChatRunRepository chatRunRepository,
                            DelegationBudgetService delegationBudgetService,
                            SessionParticipantRepository participantRepository) {
        this.sessionRepository = sessionRepository;
        this.participantService = participantService;
        this.wakeDispatchService = wakeDispatchService;
        this.eventStoreService = eventStoreService;
        this.configService = configService;
        this.objectMapper = objectMapper;
        this.chatRunRepository = chatRunRepository;
        this.delegationBudgetService = delegationBudgetService;
        // Stateless walk component; constructed in place so the constructor contract (and the unit
        // test wiring) only gains the two repositories the walk itself needs.
        this.chainWalker = new DelegationChainWalker(sessionRepository, chatRunRepository,
                participantRepository);
    }

    /**
     * M3 entry: an agent run's assistant text just settled.
     *
     * <p>task-66①: the return value is the tokens the roster could NOT resolve (never null;
     * empty for the clean case). It exists so the caller that just wrote the assistant Message can
     * put the fact on that Message's own {@code delivery} projection — the durable event stays the
     * audit reading ({@link #auditUnresolvedMention}), the message field is the <b>visible</b> one,
     * and the parse stays single-source here instead of being repeated at the write point.</p>
     */
    public List<String> onAssistantContent(String sessionId, String runId, String content) {
        List<SessionParticipantService.ParticipantView> views;
        try {
            views = participantService.list(sessionOwner(sessionId), workspaceOf(sessionId),
                    sessionId).participants();
        } catch (RuntimeException noRoster) {
            // The run must still settle (a wake failure may never fail the run), but the old silent
            // return made "empty roster" and "roster read failed" indistinguishable — PLAN-0630 M1
            // fixed the empty-roster half at the source (spawn children now get their default TO).
            logger.warn("[LIFECYCLE] service=cp event=wake_roster_unreadable sessionId={} runId={} failureType={}",
                    sessionId, runId, noRoster.getClass().getSimpleName());
            return List.of();
        }
        Map<UUID, UUID> principalByParticipant = new HashMap<>();
        for (SessionParticipantService.ParticipantView view : views) {
            principalByParticipant.put(view.participantId(), view.principalId());
        }
        List<MentionParser.RosterEntry> roster = views.stream()
                .map(view -> new MentionParser.RosterEntry(view.participantId(),
                        view.principalKind(), view.displayName(), view.role(),
                        view.respondPolicy(), view.disabledAt()))
                .toList();
        MentionParser.ParseResult parsed = MentionParser.parse(content, roster);
        // task-63: an unresolved @token used to stop existing right here. MentionParser already
        // reports them (MentionParser:91-95 collects the token, :156-160 returns the list), and this
        // chain path dropped that list on the floor — so "I named someone and nothing happened" was
        // indistinguishable from "nobody was named" in the session, in the logs and in the DB.
        // Every token the roster could not resolve now leaves one durable reading; see
        // auditUnresolvedMention for why the shape is exactly this and nothing more.
        List<String> unresolvedTokens = parsed.unresolvedTokens();
        if (!unresolvedTokens.isEmpty()) {
            Session auditSession = sessionRepository.findById(UUID.fromString(sessionId)).orElse(null);
            for (int index = 0; index < unresolvedTokens.size(); index++) {
                auditUnresolvedMention(sessionId, runId, auditSession);
            }
        }
        List<MentionParser.Mention> links = parsed.all()
                ? roster.stream().filter(MentionParser.RosterEntry::enabled)
                        .map(entry -> new MentionParser.Mention(entry.participantId(),
                                entry.displayName())).toList()
                : parsed.mentions();
        for (MentionParser.Mention link : links) {
            fireNextLink(sessionId, runId, link, principalByParticipant);
        }
        return unresolvedTokens;
    }

    private void fireNextLink(String sessionId, String parentRunId, MentionParser.Mention link,
                              Map<UUID, UUID> principalByParticipant) {
        UUID parentRunUuid;
        try {
            parentRunUuid = UUID.fromString(parentRunId);
        } catch (IllegalArgumentException notUuid) {
            auditRefused(sessionId, link, parentRunId, null, -1, -1, "ancestor_missing",
                    "failureType=" + notUuid.getClass().getSimpleName());
            return;
        }
        ChatRun parentRun = chatRunRepository.findById(parentRunUuid).orElse(null);
        if (parentRun == null) {
            auditRefused(sessionId, link, parentRunId, null, -1, -1, "ancestor_missing", null);
            return;
        }
        DelegationChainWalker.ChainWalk walk;
        try {
            walk = chainWalker.walkFromRun(parentRun);
        } catch (DelegationChainWalker.AncestorMissingException broken) {
            // No separate event name: the walker's reason (ancestor_missing|tree_broken) is the one
            // frozen wake_chain_refused reason field (design §7.1).
            auditRefused(sessionId, link, parentRunId, null, -1, -1, broken.reason(),
                    broken.getMessage());
            return;
        }
        // The would-be child: a root run is a single-node path, so hops == the child's wake depth
        // (user message = 0 semantics preserved); the wake hop adds no spawn edge, so the child
        // inherits the walked spawn-edge count.
        int wakeDepth = walk.hops().size();
        int spawnDepth = walk.spawnHops();
        String rootRunId = walk.hops().getLast().nodeId().toString();

        // T3.3: refuse when the target's principal already owns a run on this path.
        UUID linkPrincipalId = principalByParticipant.get(link.participantId());
        String cycleKey = linkPrincipalId == null ? null : linkPrincipalId.toString();
        if (cycleKey != null && walk.principalPath().contains(cycleKey)) {
            auditRefused(sessionId, link, parentRunId, rootRunId, wakeDepth, spawnDepth, "cycle",
                    null);
            return;
        }
        // T3.4: two readings, two ceilings, both fail-closed; the chain's own depth gate first.
        if (wakeDepth > maxDepth()) {
            auditRefused(sessionId, link, parentRunId, rootRunId, wakeDepth, spawnDepth,
                    "depth_exceeded", null);
            return;
        }
        SpawnLimit limit = resolveMaxSpawnDepth(walk, rootRunId);
        if (limit.maxSpawnDepth() == null) {
            auditRefused(sessionId, link, parentRunId, rootRunId, wakeDepth, spawnDepth,
                    limit.refusalReason(), limit.detail());
            return;
        }
        if (spawnDepth > limit.maxSpawnDepth()) {
            auditRefused(sessionId, link, parentRunId, rootRunId, wakeDepth, spawnDepth,
                    "delegation_limit_exceeded", null);
            return;
        }

        String childRoundId = "wake:chain:" + parentRunId + ":" + link.participantId();
        // The durable chain parent rides along — dispatch re-walks inside the parent run row lock
        // and serializes duplicate hops before any wake run exists (M2 T2.8/T2.9).
        WakeDispatchService.WakeFireResult result = wakeDispatchService.fire(
                link.participantId(), "chain", childRoundId, UUID.fromString(sessionId), parentRunId);
        if (result.dispatched()) {
            logger.info("[LIFECYCLE] service=cp event=wake_chain_link parentRunId={} childRunId={} "
                    + "rootRunId={} wakeDepth={} spawnDepth={} participantId={}",
                    parentRunId, result.runId(), rootRunId, wakeDepth, spawnDepth,
                    link.participantId());
        }
    }

    /**
     * T3.4: the spawn-depth ceiling comes from the SAME resolver the spawn gate uses
     * ({@link DelegationBudgetService#maxSpawnDepth}), rooted at the walked chain root. An
     * unresolvable limit (root without a principal, unreadable/invalid stored policy) comes back as
     * a refusal carrying its own reason token — the caller refuses the link fail-closed, mirroring
     * the spawn gate. Both causes ride the one {@code wake_chain_refused} event name; the reason
     * vocabulary ({@code root_principal_missing} / {@code policy_unreadable}) matches the spawn
     * gate's audit detail rather than inventing a second event.
     */
    private SpawnLimit resolveMaxSpawnDepth(DelegationChainWalker.ChainWalk walk, String rootRunId) {
        String rootPrincipalId = walk.principalPath().getLast();
        if (rootPrincipalId == null) {
            return new SpawnLimit(null, "root_principal_missing", "rootRunId=" + rootRunId);
        }
        try {
            return new SpawnLimit(delegationBudgetService.maxSpawnDepth(rootPrincipalId,
                    walk.hops().getLast().sessionId().toString(), rootRunId), null, null);
        } catch (CpApiException policyBroken) {
            return new SpawnLimit(null, "policy_unreadable", "code=" + policyBroken.getCode());
        }
    }

    /** A resolved ceiling, or the refusal token + diagnostic detail when it cannot be resolved. */
    private record SpawnLimit(Integer maxSpawnDepth, String refusalReason, String detail) {}

    private void auditRefused(String sessionId, MentionParser.Mention link, String parentRunId,
                              String rootRunId, int wakeDepth, int spawnDepth, String reason,
                              String detail) {
        Session session = sessionRepository.findById(UUID.fromString(sessionId)).orElse(null);
        ObjectNode payload = objectMapper.createObjectNode();
        // The root round string the M2 registry used to carry: "wake:chain:" + the ROOT run id,
        // falling back to the refused parent when the walk could not resolve a root.
        payload.put("wakeRoundId", "wake:chain:" + (rootRunId == null ? parentRunId : rootRunId));
        payload.put("participantId", link.participantId().toString());
        payload.put("triggerSource", "chain");
        payload.put("outcome", "chain_refused");
        payload.put("parentRunId", parentRunId);
        // The refusal token itself — the verify contract reads `reason`, the same key the spawn gate's
        // audit detail and the docs use (a prose "error" string was the M3 drift).
        payload.put("reason", reason);
        if (rootRunId != null) {
            // T3.5 observability fields — same wake_dispatch event, more context, no new name.
            payload.put("rootRunId", rootRunId);
            payload.put("wakeDepth", wakeDepth);
            payload.put("spawnDepth", spawnDepth);
        }
        eventStoreService.append(sessionId, session == null ? null : session.getWorkspaceId(),
                session == null || session.getUserId() == null ? "" : session.getUserId(),
                EVENT_WAKE_DISPATCH, payload);
        logger.warn("[LIFECYCLE] service=cp event=wake_chain_refused sessionId={} participantId={} "
                        + "reason={} parentRunId={} rootRunId={} wakeDepth={} spawnDepth={} detail={}",
                sessionId, link.participantId(), reason, parentRunId, rootRunId,
                wakeDepth, spawnDepth, detail);
    }

    /**
     * task-63: the durable reading for a mention the roster could not resolve — one
     * {@code wake_dispatch} row per unresolved token, carrying the existing coarse
     * {@code outcome=refused} (nothing was dispatched) and the cause in the machine
     * {@code reason} token {@code mention_unresolved}.
     *
     * <p>Zero new contract surface, on purpose. {@code spec/session/chat-session.md} §7「不扩契约」
     * forbids a new event name, a new counting dimension or a new route for wake semantics, so this
     * rides the frozen {@code wake_dispatch} envelope and the pre-existing {@code reason} vocabulary
     * (the same key {@link #auditRefused} and the spawn gate write). No counter field is added
     * either: how many mentions failed is how many rows exist.</p>
     *
     * <p>Two field choices are load-bearing and must not be "improved" later:</p>
     * <ul>
     *   <li>{@code participantId} is the empty string, because an unresolved token names nobody.
     *       {@code WakeDispatchService}'s own audit writer writes "" for the same case, and
     *       {@code context_events} has no participant column at all — the value lives only in the
     *       payload, so there is nothing to migrate.</li>
     *   <li>The raw token text is never written here. It is model output (untrusted content per the
     *       telemetry rule) and it would land in the event stream that is fed back into context;
     *       the assistant message that produced it is already durable, and {@code parentRunId} on
     *       this row points at it — that pairing is the diagnosis, no copy needed.</li>
     * </ul>
     *
     * <p>Boundary kept deliberately (Lead ruling, 2026-11-19): the whitespace-only token boundary
     * in {@code MentionParser} is HUMAN-side semantics and is NOT widened here. A handoff sentence
     * like「交给@ewLead接手」therefore still fails to resolve — it now fails audibly, which is the
     * precondition for deciding later, from real-stack readings, whether the boundary itself
     * deserves a separate contract card. Counter-example anchor for acceptance: a run whose
     * assistant content contains a malformed mention MUST produce a readable
     * {@code wake_dispatch{outcome=refused, reason=mention_unresolved}} row; without that reading
     * this card is not done.</p>
     */
    private void auditUnresolvedMention(String sessionId, String runId, Session session) {
        String wakeRoundId = "wake:mention:" + runId;
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("wakeRoundId", wakeRoundId);
        payload.put("participantId", "");
        payload.put("triggerSource", "chain");
        payload.put("outcome", "refused");
        payload.put("reason", "mention_unresolved");
        payload.put("parentRunId", runId);
        eventStoreService.append(sessionId, session == null ? null : session.getWorkspaceId(),
                session == null || session.getUserId() == null ? "" : session.getUserId(),
                EVENT_WAKE_DISPATCH, payload);
        logger.warn("[LIFECYCLE] service=cp event=wake_dispatch sessionId={} runId={} outcome=refused "
                + "reason=mention_unresolved round={}", sessionId, runId, wakeRoundId);
    }

    /**
     * PLAN-0630 M1: the depth is instance-level config ({@code agent-config.wakeChainMaxDepth},
     * instance only) resolved without user/workspace context — the same layer the config schema and
     * {@code ConfigService.INSTANCE_ONLY_KEYS} declare. Invalid or unreadable values fall back to the
     * strictest default (3) and are logged: a silent fallback hides a misconfiguration, and a silent
     * catch violates the exception-audit rule.
     */
    private int maxDepth() {
        try {
            String configured = configService == null ? null
                    : configService.resolve("agent-config", "wakeChainMaxDepth", null, null);
            if (configured == null) {
                return DEFAULT_MAX_DEPTH;
            }
            int parsed = Integer.parseInt(configured.trim());
            if (parsed < 1) {
                // 0 (or a negative) is not "unlimited" here: the schema forbids it, and clamping it to
                // 1 would silently allow exactly one wake hop. Fall back to the default instead.
                logger.warn("[LIFECYCLE] service=cp event=wake_chain_depth_invalid configured={} fallback={}",
                        configured, DEFAULT_MAX_DEPTH);
                return DEFAULT_MAX_DEPTH;
            }
            return parsed;
        } catch (RuntimeException unreadable) {
            logger.warn("[LIFECYCLE] service=cp event=wake_chain_depth_unreadable failureType={} fallback={}",
                    unreadable.getClass().getSimpleName(), DEFAULT_MAX_DEPTH);
            return DEFAULT_MAX_DEPTH;
        }
    }

    private String sessionOwner(String sessionId) {
        Session session = sessionRepository.findById(UUID.fromString(sessionId)).orElseThrow();
        return session.getUserId();
    }

    private String workspaceOf(String sessionId) {
        Session session = sessionRepository.findById(UUID.fromString(sessionId)).orElseThrow();
        return session.getWorkspaceId();
    }
}
