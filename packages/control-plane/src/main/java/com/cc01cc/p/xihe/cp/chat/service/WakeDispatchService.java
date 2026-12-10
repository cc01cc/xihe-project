package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.chat.DelegationChainWalker;
import com.cc01cc.p.xihe.cp.chat.SessionWakeupService;
import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.context.service.EventStoreService;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.logging.LogRedactor;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.UUID;

/**
 * PLAN-0624 M4 (D24-03/10/15): the filled-in wake dispatch — one entry for every trigger.
 *
 * <p>Rules baked in:</p>
 * <ul>
 *   <li><b>D23-08 (Lead ruling on task-73): system-triggered ≠ authorization-exempt.</b>
 *       Every fire — schedule, mention, chain — passes
 *       {@code SessionParticipantService.authorizeAsParticipant} with the session owner as
 *       actor before any run exists. A wake can never speak as a participant the owner
 *       could not speak as.</li>
 *   <li><b>人=通知，agent=唤醒</b> (SPRINT iron rule): a HUMAN recipient never gets a run —
 *       the fan-out records a {@code wake_dispatch} outcome {@code notify} event (SSE =
 *       the v1 站内 channel); the recipient's unread count is <b>derived</b> from those events
 *       past its read pointer (V112 dropped the {@code mention_count} column).</li>
 *   <li><b>respond_policy branches</b>: ALWAYS/WHEN_MENTIONED submit a run via
 *       {@link SessionWakeupService#wakeupAs} (responder attribution + trigger_source inside
 *       one transaction); JUDGE asks {@link JudgeDecisionService} (throttled per
 *       participant+round, D24-02) and only a {@code "speak":true} verdict submits;
 *       MUTED is audited as {@code skipped_muted}.</li>
 * </ul>
 */
@Service
public class WakeDispatchService {

    private static final Logger logger = LoggerFactory.getLogger(WakeDispatchService.class);

    /** PLAN-0648 task-31: how much of the triggering message rides the wake prompt. */
    static final int WAKE_EXCERPT_LIMIT = 600;
    static final String EVENT_WAKE_DISPATCH = "wake_dispatch";

    private final SessionParticipantRepository participantRepository;
    private final SessionRepository sessionRepository;
    private final SessionParticipantService participantService;
    private final SessionWakeupService sessionWakeupService;
    private final JudgeInputAssembler judgeInputAssembler;
    private final JudgeDecisionService judgeDecisionService;
    private final EventStoreService eventStoreService;
    private final ObjectMapper objectMapper;
    private final ChatRunRepository chatRunRepository;
    private final DbLockTimeout dbLockTimeout;
    /**
     * task-86: the ONLY source of a delegation-derived run's tool surface. Read it as the grant
     * decision, not as a lookup: unresolved means refuse, never "use the column default".
     */
    private final DerivedRunToolSurfaceResolver derivedRunToolSurface;
    private final DelegationChainWalker chainWalker;

    /**
     * PLAN-0660 T5.5 (D-102): the user-channel hint port. Optional on purpose — the dispatch path must
     * behave identically when no user channel exists (unit tests, headless contexts).
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cc01cc.p.xihe.cp.event.UserChannelPort userChannel;

    public WakeDispatchService(SessionParticipantRepository participantRepository,
                               SessionRepository sessionRepository,
                               SessionParticipantService participantService,
                               SessionWakeupService sessionWakeupService,
                               JudgeInputAssembler judgeInputAssembler,
                               JudgeDecisionService judgeDecisionService,
                               EventStoreService eventStoreService,
                               ObjectMapper objectMapper,
                               ChatRunRepository chatRunRepository,
                               DbLockTimeout dbLockTimeout,
                               DerivedRunToolSurfaceResolver derivedRunToolSurface) {
        this.participantRepository = participantRepository;
        this.sessionRepository = sessionRepository;
        this.participantService = participantService;
        this.sessionWakeupService = sessionWakeupService;
        this.judgeInputAssembler = judgeInputAssembler;
        this.judgeDecisionService = judgeDecisionService;
        this.eventStoreService = eventStoreService;
        this.objectMapper = objectMapper;
        this.chatRunRepository = chatRunRepository;
        this.dbLockTimeout = dbLockTimeout;
        this.derivedRunToolSurface = derivedRunToolSurface;
        this.chainWalker = new DelegationChainWalker(sessionRepository, chatRunRepository,
                participantRepository);
    }

    /**
     * Fires one participant wake. Never throws for refuse/skip outcomes — those are audit
     * events; only infrastructure failures propagate.
     *
     * @param parentRunId PLAN-0630 M2: the durable chain parent — non-null only for chain/judge
     *                    hops. Inside the parent run row lock the chain is walked (a missing
     *                    ancestor refuses with {@code ancestor_missing}) and the duplicate-hop
     *                    guard refuses a participant this parent already woke, so two concurrent
     *                    hops from the same parent run can never each admit a run (T2.8/T2.9).
     */
    /** Backwards-compatible entry: a caller with no triggering text gets the reference-only prompt. */
    @Transactional
    public WakeFireResult fire(UUID participantId, String triggerSource, String wakeRoundId,
                               UUID sessionId, String parentRunId) {
        return fire(participantId, triggerSource, wakeRoundId, sessionId, parentRunId, null);
    }

    /**
     * PLAN-0648 task-31 (P0): the woken participant needs the message that woke it. A reference-only
     * prompt ("[mention wake …] respond to the conversation.") made every @-woken agent answer
     * "I received a wake signal but there is no content", which is worse than not waking at all —
     * the real-stack reply on session b6d227f3 was exactly that.
     *
     * @param triggeringContent the message body that caused this wake; {@code null} for triggers
     *                          that carry no user text (schedule ticks, chain hops without one)
     */
    @Transactional
    public WakeFireResult fire(UUID participantId, String triggerSource, String wakeRoundId,
                               UUID sessionId, String parentRunId, String triggeringContent) {
        return fire(participantId, triggerSource, triggerSource, wakeRoundId, sessionId, parentRunId,
                triggeringContent);
    }

    /**
     * PLAN-0665 (A, 2026-11-05 real-stack finding): explicit TO wake. Two different facts must not
     * share one string —
     * <ul>
     *   <li>{@code triggerSource} is the <b>run classification</b> written to
     *       {@code chat_runs.trigger_source}, whose CHECK only allows
     *       {@code user/mention/schedule/judge/guard/chain}. A TO-selected target run IS
     *       user-triggered (the user named that target), so TO passes {@code "user"}.</li>
     *   <li>{@code auditTriggerSource} is the <b>diagnostic label</b> of the {@code wake_dispatch}
     *       audit event and the wake prompt ({@code "to"} for TO fan-out).</li>
     * </ul>
     * Writing {@code "to"} into the column raised {@code ConstraintViolationException} on the real
     * stack while mock-based unit tests stayed green: the derived run was dropped and the 202
     * response silently reported one runId less.
     */
    @Transactional
    public WakeFireResult fire(UUID participantId, String triggerSource, String auditTriggerSource,
                               String wakeRoundId, UUID sessionId, String parentRunId,
                               String triggeringContent) {
        return fire(participantId, triggerSource, auditTriggerSource, wakeRoundId, sessionId,
                parentRunId, triggeringContent, null);
    }

    /** D-1980: automation-created wake runs carry their causal context. */
    public WakeFireResult fire(UUID participantId, String triggerSource, String auditTriggerSource,
                               String wakeRoundId, UUID sessionId, String parentRunId,
                               String triggeringContent, TriggerRecords.Origin origin) {
        String auditLabel = auditTriggerSource == null || auditTriggerSource.isBlank()
                ? triggerSource : auditTriggerSource;
        SessionParticipant participant = participantRepository.findById(participantId).orElse(null);
        if (participant == null || participant.getDisabledAt() != null) {
            // task-60: "gone" and "disabled" are both `refused` but neither is user-actionable the
            // way an authorization refusal is — the detail keeps them out of the suppressed bucket.
            String detail = participant == null ? "participant_gone" : "participant_disabled";
            audit(sessionId, participantId, auditLabel, wakeRoundId, "refused",
                    "participant is gone or disabled", null, parentRunId);
            return new WakeFireResult(false, null, "refused", detail);
        }
        Session session = sessionRepository.findById(sessionId).orElse(null);
        if (session == null) {
            audit(sessionId, participantId, auditLabel, wakeRoundId, "refused",
                    "session is gone", null, parentRunId);
            return new WakeFireResult(false, null, "refused", "session_gone");
        }
        // PLAN-0660 T1.3 (I4): the delivery target must belong to THIS session. Until now the only
        // place that bound participant↔session was the speak-as gate below (`findByIdAndSessionId`);
        // HUMAN recipients no longer pass through it, so the binding is checked here — a foreign
        // participantId must never be notified, counted, or audited into another session's round.
        if (!sessionId.equals(participant.getSessionId())) {
            audit(sessionId, participantId, auditLabel, wakeRoundId, "refused",
                    "cross_session: participant does not belong to this session", null, parentRunId);
            return new WakeFireResult(false, null, "refused", "cross_session");
        }
        // 人=通知 (0618/0630 frozen): a HUMAN recipient only gets a notification. The criterion is
        // "the delivery target exists, is enabled and lives in this session" (above) — NOT "may this
        // subject speak", which is what D23-08 answers and is always false for another human.
        if (SessionParticipant.KIND_HUMAN.equals(participant.getPrincipalKind())) {
            // task-65: the detail says whether the push could actually be handed to the user channel.
            // "notified" with a dead channel would be accounting that claims a delivery nobody got.
            return new WakeFireResult(false, null, "notify",
                    notifyHuman(sessionId, participant, auditLabel, wakeRoundId, parentRunId));
        }

        // D23-08: waking an AGENT writes chat_runs.agent_principal_id, so it carries the SAME
        // authorization as the owner's --as. The judgment comes back as a VALUE (PLAN-0660 T2.1):
        // catching an exception that escaped the inner transactional method is what marked this
        // shared transaction rollback-only, so a plain refusal surfaced as UnexpectedRollbackException
        // at commit time and swallowed the round.
        SessionParticipantService.SpeakDecision speak = participantService.judgeSpeakAs(
                session.getUserId(), session.getWorkspaceId(), sessionId.toString(),
                participantId.toString());
        if (!speak.allowed()) {
            // The ONLY user-actionable `refused`: the policy can be lifted (task-60).
            audit(sessionId, participantId, auditLabel, wakeRoundId, "refused",
                    "authorization: " + speak.code(), null, parentRunId);
            return new WakeFireResult(false, null, "refused", "authorization:" + speak.code());
        }

        String policy = participant.getRespondPolicy() == null
                ? SessionParticipant.RESPOND_WHEN_MENTIONED : participant.getRespondPolicy();
        if (SessionParticipant.RESPOND_MUTED.equals(policy)) {
            // task-60: this is a CONFIG state, not an error, and the earlier `null` audit reason
            // left the durable row with no detail at all — the token is now written to both places
            // so the 202 body and the wake_dispatch row can be joined without guessing.
            audit(sessionId, participantId, auditLabel, wakeRoundId, "skipped_muted",
                    "respond_policy_muted", null, parentRunId);
            return new WakeFireResult(false, null, "skipped_muted", "respond_policy_muted");
        }
        UUID chainParentRunId = null;
        if (parentRunId != null) {
            // T2.8/T2.9: durable chain admission — inside the parent run row lock, same serialization
            // the spawn gate uses. Broken chain (missing ancestor) and duplicate hops refuse here,
            // before any wake run exists.
            try {
                chainParentRunId = UUID.fromString(parentRunId);
            } catch (IllegalArgumentException notUuid) {
                return chainRefused(sessionId, participantId, triggerSource, wakeRoundId,
                        "parent_invalid", parentRunId,
                        "failureType=" + notUuid.getClass().getSimpleName());
            }
            WakeFireResult chainRefused = refuseBrokenChain(
                    sessionId, participantId, participant.getPrincipalId(),
                    triggerSource, wakeRoundId, chainParentRunId, parentRunId);
            if (chainRefused != null) {
                return chainRefused;
            }
        }
        if (SessionParticipant.RESPOND_JUDGE.equals(policy)) {
            JudgeSpeak judged = judgeSaysSpeak(session, participant, auditLabel, wakeRoundId);
            if (!judged.speak()) {
                // task-60: `judged_no` alone cannot be trusted to mean "the model decided not to
                // speak" — three of its four producers are failures (unanswered, malformed verdict,
                // judge call threw). The detail token carries that distinction to the fan-out and
                // into the durable audit reason (which used to be null for all four).
                audit(sessionId, participantId, auditLabel, wakeRoundId, "judged_no",
                        judged.detail(), null, parentRunId);
                return new WakeFireResult(false, null, "judged_no", judged.detail());
            }
        }

        // task-86: a delegation edge — a chain hop with a causal parent run, which is what the
        // dispatch face creates — resolves its tool surface from the WOKEN principal's own
        // context_policy. Two shapes are explicitly rejected here: inheriting the dispatching run's
        // toolMode (that moves the authority to the party that does not bear the permission
        // consequence), and falling through to ChatRun's column default (that is not a decision at
        // all, and it is the measured cause of the derived run landing on "none"). Unresolved is a
        // refusal with an audited reason; the detail token deliberately does NOT start with
        // "authorization:", so WakeFanOutService keeps it in failedTargets instead of laundering it
        // into the suppressed bucket (task-60 rule).
        String derivedToolMode = null;
        if (chainParentRunId != null) {
            DerivedRunToolSurfaceResolver.Resolution surface =
                    derivedRunToolSurface.resolve(participant.getPrincipalId());
            if (!surface.granted()) {
                audit(sessionId, participantId, auditLabel, wakeRoundId, "refused",
                        "derived run has no tool surface grant (reason=" + surface.reason() + ")",
                        null, parentRunId);
                return new WakeFireResult(false, null, "refused",
                        "derived_tool_surface_" + surface.reason());
            }
            derivedToolMode = surface.toolMode();
        }
        String prompt = buildWakePrompt(auditLabel, wakeRoundId, sessionId, triggeringContent,
                participantService.displayNameOf(participant));
        // The responder stamped on the run is the participant's PRINCIPAL id — chat_runs.agent_principal_id
        // carries an FK to agent_principals (V92 R1); the D23-08 gate above has just verified the row.
        SessionWakeupService.WakeupResult result = sessionWakeupService.wakeupAs(
                sessionId.toString(), session.getUserId(), session.getWorkspaceId(), prompt,
                wakeRoundId, participant.getPrincipalId(), triggerSource, chainParentRunId,
                derivedToolMode, origin);
        // PLAN-0630 M5b / D2: a dispatch refusal downstream terminalizes the Run with its own
        // error_code (ChatController listener); this wake-level audit keeps "submitted/deferred",
        // so a reviewer can join the two facts instead of guessing from a stuck Run.
        audit(sessionId, participantId, auditLabel, wakeRoundId,
                result.started() ? "submitted" : "deferred", null, result.runId(), parentRunId);
        return new WakeFireResult(result.started(), result.runId(),
                result.started() ? "submitted" : "deferred");
    }

    /**
     * The prompt handed to the woken participant. It must carry what the participant needs to
     * answer: WHO it answers as (task-29 / D-1890 M1), the triggering message body (sanitised,
     * truncated, never empty when there was text) plus the session id for a self-reference. The
     * {@code [<trigger> wake <round>]} prefix stays — operators and the audit stream grep it.
     *
     * <p>Why the addressee line exists: the excerpt carries the SENDER's framing, so a TO-woken
     * participant read "除了我（xhLead）之外…派给 ewLead" and reported the assignment as if it had
     * dispatched the work itself (real stack 2026-11-19, task-40 §3 batch 2). Naming the addressee
     * and separating it from the sender is the whole fix; the identifier comes from the same
     * principals the roster reads, so the prompt and the roster cannot disagree.</p>
     */
    String buildWakePrompt(String triggerSource, String wakeRoundId, UUID sessionId,
                           String triggeringContent, String responderDisplayName) {
        StringBuilder prompt = new StringBuilder("[")
                .append(triggerSource).append(" wake ").append(wakeRoundId).append("] session=").append(sessionId)
                .append(nl())
                .append("You are ").append(responderName(responderDisplayName)).append('.');
        String excerpt = wakeExcerpt(triggeringContent);
        if (excerpt.isEmpty()) {
            // schedule/guard wakes carry no triggering message, so this branch must not claim one was
            // addressed to the addressee — only the identity sentence is safe here.
            prompt.append(' ').append("Respond to the conversation in your own voice.");
            return prompt.toString();
        }
        prompt.append(" The message below was addressed to you by another participant: answer as the")
                .append(" addressee, in your own voice, not in the sender's.");
        prompt.append(nl()).append(nl())
                .append("Triggering message").append(truncationNote(triggeringContent)).append(':')
                .append(nl()).append(nl()).append(excerpt).append(nl()).append(nl())
                .append("Answer that message as your own turn. Do not describe the wake signal.");
        return prompt.toString();
    }

    /** The addressee name, or a neutral phrase when the principal row is gone. */
    private static String responderName(String displayName) {
        return displayName == null || displayName.isBlank()
                ? "a participant of this conversation" : displayName.strip();
    }

    /**
     * Sanitised, whitespace-collapsed excerpt. {@link LogRedactor} owns the "never leak a secret"
     * rule; it only replaces secret-looking spans, so the message keeps its meaning. Truncation
     * keeps the first {@link #WAKE_EXCERPT_LIMIT} characters — the beginning of a message carries
     * the ask far more often than its tail.
     */
    String wakeExcerpt(String triggeringContent) {
        if (triggeringContent == null || triggeringContent.isBlank()) {
            return "";
        }
        String sanitised = LogRedactor.redact(triggeringContent).strip();
        if (sanitised.length() <= WAKE_EXCERPT_LIMIT) {
            return sanitised;
        }
        int cut = sanitised.offsetByCodePoints(0, WAKE_EXCERPT_LIMIT);
        return sanitised.substring(0, cut);
    }

    private String truncationNote(String triggeringContent) {
        if (triggeringContent == null || triggeringContent.isBlank()) {
            return "";
        }
        return wakeExcerpt(triggeringContent).length() < LogRedactor.redact(triggeringContent).strip().length()
                ? " (truncated)" : "";
    }

    private static String nl() {
        return "\n";
    }
    /**
     * What the judge branch concluded, plus the token that says <b>which</b> of its four producers
     * spoke (task-60). {@code speak=true} carries a null detail.
     */
    private record JudgeSpeak(boolean speak, String detail) {

        static JudgeSpeak spoke() {
            return new JudgeSpeak(true, null);
        }

        /** The one genuine model decision: the verdict answered and said "do not speak". */
        static JudgeSpeak declined() {
            return new JudgeSpeak(false, "judge_declined");
        }

        /** Not a decision at all — the verdict never arrived or could not be used. */
        static JudgeSpeak unavailable(String token) {
            return new JudgeSpeak(false, token);
        }
    }

    /** JUDGE branch (D24-02 dedupe is inside JudgeDecisionService, keyed by participant+round). */
    private JudgeSpeak judgeSaysSpeak(Session session, SessionParticipant participant,
                                   String triggerSource, String wakeRoundId) {
        try {
            // CP-2 (PLAN-0690 T1.2b): window / roster / duty / prompt come from the assembler,
            // which also carries the configured cp.judge.* model identity (no literals here).
            JudgeDecisionService.JudgeInput input =
                    judgeInputAssembler.assemble(session, participant, triggerSource, wakeRoundId);
            JudgeDecisionService.JudgeOutcome outcome = judgeDecisionService.decide(input);
            if (!outcome.answered() || outcome.verdictJson() == null) {
                return JudgeSpeak.unavailable("judge_unanswered");
            }
            JsonNode verdict = objectMapper.readTree(outcome.verdictJson());
            JsonNode speak = verdict.get("speak");
            if (speak == null || !speak.isBoolean()) {
                // Unreachable for rows written after PLAN-0690 T1.2b (strict verdict), but never
                // default a malformed answer to "do not speak" without a trace. The cause rides on
                // the existing wake_judge_failed event as failureType=verdict_invalid (design §7:
                // 零新事件名 — a second event here would split the failure family for log consumers).
                logger.warn("[LIFECYCLE] service=cp event=wake_judge_failed participantId={} round={} "
                        + "failureType={}", participant.getId(), wakeRoundId, "verdict_invalid");
                return JudgeSpeak.unavailable("verdict_invalid");
            }
            return speak.booleanValue() ? JudgeSpeak.spoke() : JudgeSpeak.declined();
        } catch (UnexpectedRollbackException judgeTransactionBroken) {
            // T2.1: never turn a broken transaction into a successful judged_no. A judge write
            // that could not commit is a real dispatch failure; let the fan-out count it as dropped.
            logger.warn("[LIFECYCLE] service=cp event=wake_judge_failed participantId={} round={} "
                    + "failureType={}", participant.getId(), wakeRoundId,
                    judgeTransactionBroken.getClass().getSimpleName());
            throw judgeTransactionBroken;
        } catch (Exception judgeFailed) {
            logger.warn("[LIFECYCLE] service=cp event=wake_judge_failed participantId={} round={} "
                    + "failureType={}", participant.getId(), wakeRoundId,
                    judgeFailed.getClass().getSimpleName());
            // A judge that threw is NOT a decision: the token keeps this out of the suppressed
            // bucket so task-60 cannot launder a real failure into "the model chose silence".
            return JudgeSpeak.unavailable("judge_error:" + judgeFailed.getClass().getSimpleName());
        }
    }

    /**
     * PLAN-0630 M2 (T2.8/T2.9): durable chain admission for a wake hop, running inside the parent
     * run row lock (the same {@code findByIdForUpdate} serialization the spawn gate uses, so two
     * concurrent hops from the same parent run serialize and the second one sees the first one's
     * committed child). Returns {@code null} when the hop may proceed.
     *
     * <ul>
     *   <li>missing parent run or a broken ancestor walk (session physically deleted) →
     *       {@code chain_refused} with {@code ancestor_missing} — the same shared
     *       {@link DelegationChainWalker} determination the spawn budget gate consumes;</li>
     *   <li>this parent run already woke the same responder principal → {@code chain_refused} with
     *       {@code reason=duplicate}: the path-scoped reading, made durable, so a duplicate hop can
     *       never admit a second run.</li>
     * </ul>
     */
    private WakeFireResult refuseBrokenChain(UUID sessionId, UUID participantId, UUID responderPrincipalId,
                                             String triggerSource, String wakeRoundId, UUID parentRunId,
                                             String parentRunIdRaw) {
        dbLockTimeout.apply();
        // task-85 (lock order): Session rows are locked BEFORE any chat_runs row, tree-wide.
        // This hop is the one place that used to invert it: the parent-run lock below came first,
        // and the context-event append later in the same transaction (wakeupAs →
        // EventStoreService#lockSessionForSequence → SessionLockService#lockRow) then asked for the
        // child Session row — while ChatRunTerminalService holds Session then Run. Two transactions
        // with opposite orders on (sessions, chat_runs) deadlocked the spawn path with SQLSTATE
        // 40P01 under load. Taking the Session row here makes this transaction "session → run" too,
        // and the later append re-locks a row it already owns instead of requesting a new one.
        sessionRepository.findByIdForUpdate(sessionId);
        ChatRun parentRun = chatRunRepository.findByIdForUpdate(parentRunId).orElse(null);
        if (parentRun == null) {
            return chainRefused(sessionId, participantId, triggerSource, wakeRoundId,
                    "ancestor_missing", parentRunIdRaw, null);
        }
        try {
            chainWalker.walkFromRun(parentRun);
        } catch (DelegationChainWalker.AncestorMissingException missing) {
            // The walker's own reason rides along as detail: the frozen audit token stays
            // ancestor_missing (design §7.1 / D30-08), the structurally-broken variant is diagnostic.
            return chainRefused(sessionId, participantId, triggerSource, wakeRoundId,
                    "ancestor_missing", parentRunIdRaw,
                    "walkReason=" + missing.reason() + " detail=" + missing.getMessage());
        }
        if (chatRunRepository.existsByParentRunIdAndAgentPrincipalId(
                parentRunId.toString(), responderPrincipalId)) {
            return chainRefused(sessionId, participantId, triggerSource, wakeRoundId,
                    "duplicate", parentRunIdRaw,
                    "responderPrincipalId=" + responderPrincipalId);
        }
        return null;
    }

    /**
     * The one refusal funnel for every chain-admission rejection. Event names are the query/alert
     * contract surface, so this never invents one: the single pre-existing {@code wake_chain_refused}
     * line carries the cause in {@code reason}, and {@link #audit} writes the durable
     * {@code wake_dispatch{outcome=chain_refused, reason=…}} row (design §7.1/§7.2).
     */
    private WakeFireResult chainRefused(UUID sessionId, UUID participantId, String triggerSource,
                                        String wakeRoundId, String reason, String parentRunId,
                                        String detail) {
        logger.warn("[LIFECYCLE] service=cp event=wake_chain_refused sessionId={} participantId={} "
                        + "reason={} parentRunId={} detail={}",
                sessionId, participantId, reason, parentRunId, detail);
        audit(sessionId, participantId, triggerSource, wakeRoundId, "chain_refused", reason, null,
                parentRunId);
        // task-2232: the refusal reason must survive to the fan-out, not only to the audit row.
        // "duplicate" is the one cause that means "this target already has the run" — the caller
        // turns it into the read-only already-targeted bucket instead of a failure. Every other
        // cause (ancestor_missing / parent_invalid) stays a real failure.
        return new WakeFireResult(false, null, "chain_refused", reason);
    }

    /**
     * 人=通知：写 durable {@code wake_dispatch} notify 行 + 推一条最小化 hint（T5.5）。
     *
     * <p>PLAN-0660 T5.3：未读**不再**在这里自增 —— 它是从
     * {@code wake_dispatch ∧ outcome=notify ∧ sequence > last_read_event_seq} 派生的值
     * （`spec/session/user-channel.md` §3，D66-07 / B-4）。</p>
     *
     * <p>PLAN-0660 T5.5：hint 只带 `{sessionId, participantId}`（`spec/session/user-channel.md` §4）
     * —— 不含计数、不含正文；端口可空注入（null ⇒ no-op，既有行为不变）；失败只记
     * `event=user_channel_push_failed` 可计数日志，**不在 dispatch 路径重试**。</p>
     */
    private String notifyHuman(UUID sessionId, SessionParticipant participant,
                               String triggerSource, String wakeRoundId, String parentRunId) {
        audit(sessionId, participant.getId(), triggerSource, wakeRoundId, "notify",
                null, null, parentRunId);
        if (userChannel == null || participant.getPrincipalId() == null) {
            // task-65: opening a TO guard onto a silent no-op would be worse than the 400 it replaced.
            // The durable notify row is still written (the accounting stays true: a notify happened,
            // the unread counter derives from it), but the push could not be handed over — that is an
            // ERROR and a wire-visible detail, never a quiet nothing.
            //
            // D-1571 (task-190): task-65's intent was VISIBILITY (warn -> error), not a rename. The
            // level and the name are separable, and spec/session/chat-session.md:43 requires new
            // semantics to reuse the existing envelope's outcome/reason fields rather than mint a new
            // event name — so this stays the frozen 'user_channel_push_failed' token at ERROR level,
            // with the cause carried in 'reason' (user_channel_absent | principal_missing).
            logger.error("[LIFECYCLE] service=cp event=user_channel_push_failed sessionId={} participantId={} "
                            + "round={} reason={}", sessionId, participant.getId(), wakeRoundId,
                    userChannel == null ? "user_channel_absent" : "principal_missing");
            return "notify_hint_unavailable";
        }
        String userId = participant.getPrincipalId().toString();
        String hintSessionId = sessionId.toString();
        String hintParticipantId = participant.getId().toString();
        Runnable push = () -> {
            try {
                userChannel.participantNotified(userId, hintSessionId, hintParticipantId);
            } catch (RuntimeException failure) {
                logger.warn("[LIFECYCLE] service=cp event=user_channel_push_failed userId={} "
                                + "reason={} sessionId={}", userId,
                        failure.getClass().getSimpleName(), sessionId);
            }
        };
        // PLAN-0660 T5.5 (timing gap): the hint is only a hint — it may never precede the
        // durable notify row. Registering afterCommit makes "commit first, push second" the
        // ordering the receiver relies on; on rollback the synchronization never fires, so a
        // rolled-back notify reaches nobody. Without an active synchronization (direct or
        // non-transactional calls) the push stays synchronous — the port is fire-and-forget.
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    push.run();
                }
            });
        } else {
            push.run();
        }
        return null;
    }

    /**
     * The durable {@code wake_dispatch} audit row. The failure cause rides the {@code reason} field —
     * the same key the spawn gate's audit detail and the docs use (design §7.1 froze the vocabulary
     * under ONE event name; {@code error} was the M3 drift).
     */
    private void audit(UUID sessionId, UUID participantId, String triggerSource,
                       String wakeRoundId, String outcome, String reason, UUID auditRunId,
                       String parentRunId) {
        Session session = sessionId == null ? null : sessionRepository.findById(sessionId).orElse(null);
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("wakeRoundId", wakeRoundId == null ? "" : wakeRoundId);
        payload.put("participantId", participantId == null ? "" : participantId.toString());
        payload.put("triggerSource", triggerSource == null ? "" : triggerSource);
        payload.put("outcome", outcome);
        if (reason != null) {
            payload.put("reason", reason);
        }
        if (auditRunId != null) {
            payload.put("runId", auditRunId.toString());
        }
        // PLAN-0630 M3 (T3.5): the durable chain parent on every wake_dispatch row — a field on the
        // existing event, not a new event name (design §7.2). Non-chain triggers stay without it.
        if (parentRunId != null) {
            payload.put("parentRunId", parentRunId);
        }
        String workspaceId = session == null ? null : session.getWorkspaceId();
        String userId = session == null || session.getUserId() == null ? "" : session.getUserId();
        eventStoreService.append(sessionId == null ? "" : sessionId.toString(), workspaceId, userId,
                EVENT_WAKE_DISPATCH, payload);
        logger.info("[LIFECYCLE] service=cp event=wake_dispatch participantId={} outcome={} "
                + "round={}", participantId, outcome, wakeRoundId);
    }

    /**
     * dispatcheResult: did a run start, which run, the audit outcome — and, since task-60, the
     * <b>detail token</b> that says which of several causes produced that outcome.
     *
     * <p>{@code outcome} is the coarse label the durable {@code wake_dispatch} row carries
     * ({@code submitted}/{@code deferred}/{@code notify}/{@code refused}/{@code skipped_muted}/
     * {@code judged_no}/{@code chain_refused}); {@code detail} is a stable <b>machine token</b>
     * naming the cause inside it. The pair is what lets the fan-out tell "the policy says this
     * target may not speak" apart from "the judge call blew up", instead of collapsing four
     * different situations into one string.</p>
     *
     * <p>Tokens are machine-readable on purpose (no English prose): they land in the 202 body and
     * in the durable audit {@code reason}, and prose on the wire cannot be localized by the UI —
     * the UI maps tokens to copy through i18n. The 3-argument constructor stays for the outcomes
     * that need no detail, so the existing construction sites did not have to be rewritten.</p>
     */
    public record WakeFireResult(boolean dispatched, UUID runId, String outcome, String detail) {

        /** Outcomes with a single cause keep this short form; {@code detail} stays null. */
        public WakeFireResult(boolean dispatched, UUID runId, String outcome) {
            this(dispatched, runId, outcome, null);
        }
    }
}
