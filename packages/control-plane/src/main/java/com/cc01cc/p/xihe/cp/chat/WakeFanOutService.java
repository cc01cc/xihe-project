package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.context.service.EventStoreService;
import com.cc01cc.p.xihe.cp.chat.service.WakeDispatchService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

@Service
public class WakeFanOutService {
    private static final Logger logger = LoggerFactory.getLogger(WakeFanOutService.class);
    static final long DEFAULT_WAIT_SECONDS = 60;
    static final String EVENT_WAKE_DISPATCH = "wake_dispatch";
    private final WakeDispatchService wakeDispatchService;
    private final ConfigService configService;
    private final EventStoreService eventStoreService;
    private final Map<String, CompletableFuture<Void>> terminalAwaiters = new ConcurrentHashMap<>();
    private static final java.util.concurrent.ExecutorService WAKE_POOL =
            java.util.concurrent.Executors.newFixedThreadPool(4, runnable -> {
                Thread thread = new Thread(runnable, "wake-fanout");
                thread.setDaemon(true);
                return thread;
            });
    private static final java.util.concurrent.ExecutorService OBSERVER =
            java.util.concurrent.Executors.newCachedThreadPool(runnable -> {
                Thread thread = new Thread(runnable, "wake-observer");
                thread.setDaemon(true);
                return thread;
            });
    private static final long QUEUE_WAIT_LOG_THRESHOLD_MS = 200;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ChatRunStatusReadService chatRunStatus;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cc01cc.p.xihe.cp.event.UserChannelPort userChannel;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository participantRepository;
    public WakeFanOutService(WakeDispatchService wakeDispatchService, ConfigService configService) {
        this(wakeDispatchService, configService, null);
    }
    @Autowired
    public WakeFanOutService(WakeDispatchService wakeDispatchService, ConfigService configService,
                             EventStoreService eventStoreService) {
        this.wakeDispatchService = wakeDispatchService;
        this.configService = configService;
        this.eventStoreService = eventStoreService;
    }
    boolean isAwaiting(String runId) {
        return terminalAwaiters.containsKey(runId);
    }
    @EventListener
    public void onRunTerminalized(ChatRunTerminalizedEvent event) {
        CompletableFuture<Void> awaiter = terminalAwaiters.remove(event.runId());
        if (awaiter != null) {
            awaiter.complete(null);
        }
    }
    public WakeHandoff fanOut(UUID sessionId, String workspaceId, String userId, String rootRunId,
                              String content, List<MentionParser.RosterEntry> roster) {
        return fanOut(sessionId, workspaceId, userId, rootRunId, content, roster, null);
    }
    public WakeHandoff fanOut(UUID sessionId, String workspaceId, String userId, String rootRunId,
                              String content, List<MentionParser.RosterEntry> roster,
                              List<UUID> ccParticipantIds) {
        return fanOut(sessionId, workspaceId, userId, rootRunId, content, roster, ccParticipantIds, null);
    }
    public WakeHandoff fanOut(UUID sessionId, String workspaceId, String userId, String rootRunId,
                              String content, List<MentionParser.RosterEntry> roster,
                              List<UUID> ccParticipantIds, Set<UUID> skipParticipantIds) {
        if (roster == null || roster.isEmpty()) {
            logger.warn("[LIFECYCLE] service=cp event=wake_handoff_skipped sessionId={} round={} "
                            + "reason=empty_roster rosterSize=0",
                    sessionId, "wake:mention:" + rootRunId);
            return WakeHandoff.skipped("empty_roster");
        }
        MentionParser.ParseResult parsed = MentionParser.parse(content, roster);
        Set<UUID> skip = skipParticipantIds == null ? Set.of() : skipParticipantIds;
        List<MentionParser.RosterEntry> recipients = (parsed.all()
                ? roster.stream().filter(MentionParser.RosterEntry::enabled).toList()
                : parsed.mentions().stream()
                        .map(mention -> roster.stream()
                                .filter(entry -> entry.participantId().equals(mention.participantId()))
                                .findFirst().orElse(null))
                        .filter(entry -> entry != null && entry.enabled())
                        .toList())
                .stream()
                .filter(entry -> !skip.contains(entry.participantId()))
                .toList();
        List<MentionParser.RosterEntry> ccObservers = resolveCcObservers(sessionId, ccParticipantIds,
                roster, recipients).stream()
                .filter(entry -> !skip.contains(entry.participantId()))
                .toList();
        String wakeRoundId = "wake:mention:" + rootRunId;
        if (recipients.isEmpty() && parsed.unresolvedTokens().isEmpty() && ccObservers.isEmpty()) {
            logger.warn("[LIFECYCLE] service=cp event=wake_handoff_skipped sessionId={} round={} "
                            + "reason=no_recipients rosterSize={} contentLength={}",
                    sessionId, wakeRoundId, roster.size(),
                    content == null ? 0 : content.length());
            return WakeHandoff.skipped("no_recipients");
        }
        long enqueuedAt = System.currentTimeMillis();
        wakePool().submit(() -> {
            long waitedMs = System.currentTimeMillis() - enqueuedAt;
            if (waitedMs > QUEUE_WAIT_LOG_THRESHOLD_MS) {
                logger.warn("[LIFECYCLE] service=cp event=wake_handoff_queued sessionId={} round={} waitMs={}",
                        sessionId, wakeRoundId, waitedMs);
            }
            runSerial(sessionId, workspaceId, userId, wakeRoundId, recipients,
                    parsed.unresolvedTokens(), ccObservers, content);
        });
        logger.info("[LIFECYCLE] service=cp event=wake_handoff_enqueued sessionId={} round={} "
                        + "recipients={} ccObservers={} unresolved={}",
                sessionId, wakeRoundId, recipients.size(), ccObservers.size(),
                parsed.unresolvedTokens().size());
        return WakeHandoff.enqueued(wakeRoundId, recipients.size(), ccObservers.size());
    }
    private static boolean isSuppression(String outcome, String detail) {
        if ("skipped_muted".equals(outcome)) {
            return "respond_policy_muted".equals(detail);
        }
        if ("judged_no".equals(outcome)) {
            return "judge_declined".equals(detail);
        }
        if ("refused".equals(outcome)) {
            return detail != null && detail.startsWith("authorization:");
        }
        return false;
    }
    public TargetedWake targetedFanOut(UUID sessionId, String workspaceId, String userId,
                                       String rootRunId, String content,
                                       List<UUID> targetParticipantIds) {
        return targetedWake(sessionId, workspaceId, userId, rootRunId, content, targetParticipantIds,
                "wake:to:" + rootRunId, "user", "to", null);
    }
    public TargetedWake agentHandoffFanOut(UUID sessionId, String workspaceId, String userId,
                                           String callingRunId, String content,
                                           List<UUID> targetParticipantIds) {
        return targetedWake(sessionId, workspaceId, userId, callingRunId, content,
                targetParticipantIds, "wake:to:agent:" + callingRunId, "chain", "to", callingRunId);
    }
    private TargetedWake targetedWake(UUID sessionId, String workspaceId, String userId,
                                      String rootRunId, String content,
                                      List<UUID> targetParticipantIds, String wakeRoundId,
                                      String runTriggerSource, String auditLabel, String parentRunId) {
        if (targetParticipantIds == null || targetParticipantIds.isEmpty()) {
            return new TargetedWake(List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                    0);
        }
        List<UUID> runIds = new ArrayList<>();
        List<TargetedFailure> failedTargets = new ArrayList<>();
        List<TargetedFailure> deferredTargets = new ArrayList<>();
        List<TargetedFailure> notifiedTargets = new ArrayList<>();
        List<TargetedFailure> suppressedTargets = new ArrayList<>();
        List<TargetedFailure> alreadyTargeted = new ArrayList<>();
        for (UUID participantId : targetParticipantIds) {
            WakeDispatchService.WakeFireResult result;
            try {
                result = wakeDispatchService.fire(participantId, runTriggerSource, auditLabel,
                        wakeRoundId, sessionId, parentRunId, content);
            } catch (RuntimeException failure) {
                failedTargets.add(new TargetedFailure(participantId.toString(),
                        failure.getClass().getSimpleName()));
                logger.error("[LIFECYCLE] service=cp event=to_target_dispatch_failed sessionId={} "
                                + "targetParticipantId={} round={} reason={} runIds={}", sessionId,
                        participantId, wakeRoundId, failure.getClass().getSimpleName(), runIds, failure);
                continue;
            }
            if (result.dispatched() && result.runId() != null) {
                runIds.add(result.runId());
                observeTerminalAsync(result.runId().toString(), waitSeconds());
            } else {
                String reason = result.outcome() == null ? "not_dispatched" : result.outcome();
                if ("chain_refused".equals(reason) && "duplicate".equals(result.detail())) {
                    alreadyTargeted.add(new TargetedFailure(participantId.toString(), reason,
                            result.detail()));
                    logger.info("[LIFECYCLE] service=cp event=to_target_already_targeted sessionId={} "
                                    + "targetParticipantId={} round={} runIds={}", sessionId,
                            participantId, wakeRoundId, runIds);
                } else if ("deferred".equals(reason)) {
                    deferredTargets.add(new TargetedFailure(participantId.toString(), reason));
                    logger.info("[LIFECYCLE] service=cp event=to_target_deferred sessionId={} "
                                    + "targetParticipantId={} round={} runIds={}", sessionId,
                            participantId, wakeRoundId, runIds);
                } else if (isSuppression(reason, result.detail())) {
                    suppressedTargets.add(new TargetedFailure(participantId.toString(), reason,
                            result.detail()));
                    logger.info("[LIFECYCLE] service=cp event=to_target_suppressed sessionId={} "
                                    + "targetParticipantId={} round={} outcome={} detail={} runIds={}",
                            sessionId, participantId, wakeRoundId, reason, result.detail(), runIds);
                } else if ("notify".equals(reason)) {
                    notifiedTargets.add(new TargetedFailure(participantId.toString(), reason,
                            result.detail()));
                    logger.info("[LIFECYCLE] service=cp event=to_target_notified sessionId={} "
                                    + "targetParticipantId={} round={} runIds={}", sessionId,
                            participantId, wakeRoundId, runIds);
                } else {
                    failedTargets.add(new TargetedFailure(participantId.toString(), reason,
                            result.detail()));
                    logger.error("[LIFECYCLE] service=cp event=to_target_dispatch_failed sessionId={} "
                                    + "targetParticipantId={} round={} reason={} runIds={}", sessionId,
                            participantId, wakeRoundId, reason, runIds);
                }
            }
        }
        logger.info("[LIFECYCLE] service=cp event=wake_to_handoff sessionId={} round={} targets={} "
                        + "dispatched={} deferred={} failed={} notified={} suppressed={} alreadyTargeted={}",
                sessionId,
                wakeRoundId, targetParticipantIds.size(), runIds.size(), deferredTargets.size(),
                failedTargets.size(), notifiedTargets.size(), suppressedTargets.size(),
                alreadyTargeted.size());
        return new TargetedWake(List.copyOf(runIds), List.copyOf(failedTargets),
                List.copyOf(deferredTargets), List.copyOf(notifiedTargets),
                List.copyOf(suppressedTargets), List.copyOf(alreadyTargeted),
                targetParticipantIds.size());
    }
    public record TargetedWake(List<UUID> runIds, List<TargetedFailure> failedTargets,
                               List<TargetedFailure> deferredTargets,
                               List<TargetedFailure> notifiedTargets,
                               List<TargetedFailure> suppressedTargets,
                               List<TargetedFailure> alreadyTargeted,
                               int targets) {
        public TargetedWake {
            runIds = List.copyOf(runIds);
            failedTargets = List.copyOf(failedTargets);
            deferredTargets = List.copyOf(deferredTargets);
            notifiedTargets = List.copyOf(notifiedTargets);
            suppressedTargets = List.copyOf(suppressedTargets);
            alreadyTargeted = List.copyOf(alreadyTargeted);
        }
        public int accounted() {
            return runIds.size() + failedTargets.size() + deferredTargets.size()
                    + notifiedTargets.size() + suppressedTargets.size() + alreadyTargeted.size();
        }
    }
    public record TargetedFailure(String participantId, String reason, String detail) {
        public TargetedFailure(String participantId, String reason) {
            this(participantId, reason, null);
        }
    }
    public record WakeHandoff(boolean enqueued, String roundId, int recipients, int ccObservers,
                              String skipReason) {
        static WakeHandoff enqueued(String roundId, int recipients, int ccObservers) {
            return new WakeHandoff(true, roundId, recipients, ccObservers, null);
        }
        static WakeHandoff skipped(String reason) {
            return new WakeHandoff(false, null, 0, 0, reason);
        }
    }
    private List<MentionParser.RosterEntry> resolveCcObservers(UUID sessionId, List<UUID> ccParticipantIds,
            List<MentionParser.RosterEntry> roster, List<MentionParser.RosterEntry> mentionRecipients) {
        if (ccParticipantIds == null || ccParticipantIds.isEmpty()) {
            return List.of();
        }
        Set<UUID> alreadyWoken = new HashSet<>();
        for (MentionParser.RosterEntry recipient : mentionRecipients) {
            alreadyWoken.add(recipient.participantId());
        }
        Map<UUID, MentionParser.RosterEntry> byId = new LinkedHashMap<>();
        for (MentionParser.RosterEntry entry : roster) {
            byId.putIfAbsent(entry.participantId(), entry);
        }
        List<MentionParser.RosterEntry> observers = new ArrayList<>();
        Set<UUID> seen = new HashSet<>();
        for (UUID participantId : ccParticipantIds) {
            if (participantId == null || !seen.add(participantId) || alreadyWoken.contains(participantId)) {
                continue;
            }
            MentionParser.RosterEntry entry = byId.get(participantId);
            if (entry == null) {
                logger.warn("[LIFECYCLE] service=cp event=wake_dispatch triggerSource=cc "
                                + "outcome=ignored reason=not_in_roster sessionId={} participantId={}",
                        sessionId, participantId);
                continue;
            }
            if (!entry.enabled()) {
                logger.info("[LIFECYCLE] service=cp event=wake_dispatch triggerSource=cc "
                                + "outcome=ignored reason=disabled sessionId={} participantId={}",
                        sessionId, participantId);
                continue;
            }
            observers.add(entry);
        }
        return observers;
    }
    private void runSerial(UUID sessionId, String workspaceId, String userId, String wakeRoundId,
                           List<MentionParser.RosterEntry> recipients,
                           List<String> unresolvedTokens,
                           List<MentionParser.RosterEntry> ccObservers,
                           String triggeringContent) {
        for (String token : unresolvedTokens) {
            logger.info("[LIFECYCLE] service=cp event=wake_mention_unresolved sessionId={} "
                    + "token={} round={}", sessionId, token, wakeRoundId);
            auditUnresolvedTargetName(sessionId, workspaceId, userId, wakeRoundId, "mention");
        }
        int started = 0;
        int deferred = 0;
        int dropped = 0;
        for (MentionParser.RosterEntry recipient : recipients) {
            WakeDispatchService.WakeFireResult result;
            try {
                result = wakeDispatchService.fire(recipient.participantId(), "mention",
                        wakeRoundId, sessionId, null, triggeringContent);
            } catch (RuntimeException failure) {
                dropped++;
                logger.error("[LIFECYCLE] service=cp event=wake_handoff_dropped sessionId={} "
                        + "participantId={} round={} reason={}", sessionId, recipient.participantId(),
                        wakeRoundId, failure.getClass().getSimpleName(), failure);
                continue;
            }
            if (result.dispatched() && result.runId() != null) {
                started++;
                observeTerminalAsync(result.runId().toString(), waitSeconds());
            } else {
                deferred++;
                logger.info("[LIFECYCLE] service=cp event=wake_handoff_deferred sessionId={} "
                                + "participantId={} round={} reason={}", sessionId,
                        recipient.participantId(), wakeRoundId, result.outcome());
            }
        }
        lastRound = new WakeRoundStats(wakeRoundId, recipients.size(), recipients.size(), started,
                deferred, dropped, unresolvedTokens.size(), ccObservers.size());
        logger.info("[LIFECYCLE] service=cp event=wake_handoff_completed sessionId={} round={} "
                        + "recipients={} started={} deferred={} dropped={} unresolved={} cc={}",
                sessionId, wakeRoundId, recipients.size(), started, deferred, dropped,
                unresolvedTokens.size(), ccObservers.size());
        for (MentionParser.RosterEntry observer : ccObservers) {
            try {
                notifyObserver(sessionId, workspaceId, userId, wakeRoundId, observer);
            } catch (RuntimeException failure) {
                logger.error("[LIFECYCLE] service=cp event=wake_dispatch triggerSource=cc "
                                + "outcome=failed sessionId={} participantId={} round={} failureType={}",
                        sessionId, observer.participantId(), wakeRoundId,
                        failure.getClass().getSimpleName(), failure);
            }
        }
    }
    private void notifyObserver(UUID sessionId, String workspaceId, String userId, String wakeRoundId,
                                MentionParser.RosterEntry observer) {
        notifyObserver(sessionId, workspaceId, userId, wakeRoundId, observer.participantId());
    }
    public List<UUID> notifyExplicitObservers(UUID sessionId, String workspaceId, String userId,
                                              String wakeRoundId, List<UUID> participantIds) {
        List<UUID> notified = new ArrayList<>();
        if (participantIds == null || participantIds.isEmpty()) {
            return notified;
        }
        if (participantRepository == null) {
            logger.warn("[LIFECYCLE] service=cp event=wake_roster_unreadable sessionId={} round={} " +
                    "scope=explicit_cc observers={}", sessionId, wakeRoundId, participantIds.size());
            return notified;
        }
        Set<UUID> seen = new HashSet<>();
        for (UUID participantId : participantIds) {
            if (participantId == null || !seen.add(participantId)) {
                continue;
            }
            var row = participantRepository.findByIdAndSessionId(participantId, sessionId);
            if (row.isEmpty()) {
                logger.warn("[LIFECYCLE] service=cp event=wake_dispatch triggerSource=cc " +
                        "outcome=ignored reason=not_in_roster sessionId={} participantId={} round={}",
                        sessionId, participantId, wakeRoundId);
                continue;
            }
            if (row.get().getDisabledAt() != null) {
                logger.info("[LIFECYCLE] service=cp event=wake_dispatch triggerSource=cc " +
                        "outcome=ignored reason=disabled sessionId={} participantId={} round={}",
                        sessionId, participantId, wakeRoundId);
                continue;
            }
            notifyObserver(sessionId, workspaceId, userId, wakeRoundId, participantId);
            notified.add(participantId);
        }
        return notified;
    }
    public void auditUnresolvedTargetName(UUID sessionId, String workspaceId, String userId,
                                          String wakeRoundId, String triggerSource) {
        if (eventStoreService == null) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("wakeRoundId", wakeRoundId);
        payload.put("participantId", "");
        payload.put("triggerSource", triggerSource);
        payload.put("outcome", "refused");
        payload.put("reason", "mention_unresolved");
        eventStoreService.append(sessionId.toString(), workspaceId, userId, EVENT_WAKE_DISPATCH, payload);
    }
    private void notifyObserver(UUID sessionId, String workspaceId, String userId, String wakeRoundId,
                                UUID participantId) {
        if (eventStoreService != null) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("wakeRoundId", wakeRoundId);
            payload.put("participantId", participantId.toString());
            payload.put("triggerSource", "cc");
            payload.put("outcome", "notify");
            eventStoreService.append(sessionId.toString(), workspaceId, userId, EVENT_WAKE_DISPATCH, payload);
        }
        pushObserverHint(sessionId, participantId);
        logger.info("[LIFECYCLE] service=cp event=wake_dispatch triggerSource=cc outcome=notify " +
                "sessionId={} participantId={} round={}", sessionId, participantId, wakeRoundId);
    }
    private void pushObserverHint(UUID sessionId, UUID participantId) {
        if (userChannel == null || participantRepository == null) {
            return;
        }
        participantRepository.findById(participantId).ifPresent(row -> {
            if (row.getPrincipalId() == null) {
                return;
            }
            try {
                userChannel.participantNotified(row.getPrincipalId().toString(),
                        sessionId.toString(), row.getId().toString());
            } catch (RuntimeException failure) {
                logger.warn("[LIFECYCLE] service=cp event=user_channel_push_failed userId={} "
                                + "reason={} sessionId={}", row.getPrincipalId(),
                        failure.getClass().getSimpleName(), sessionId);
            }
        });
    }
    private boolean alreadyTerminal(String runId) {
        if (chatRunStatus == null) {
            return false;
        }
        try {
            return chatRunStatus.findById(UUID.fromString(runId))
                    .map(view -> isTerminalStatus(view.status()))
                    .orElse(false);
        } catch (RuntimeException unreadable) {
            return false;
        }
    }
    private static boolean isTerminalStatus(String status) {
        return status != null && (status.equals("succeeded") || status.equals("failed")
                || status.equals("partial") || status.equals("ambiguous") || status.equals("cancelled"));
    }
    record WakeRoundStats(String roundId, int enqueued, int recipients, int started, int deferred,
                          int dropped, int unresolved, int ccObservers) {
        boolean balanced() {
            return enqueued == started + deferred + dropped;
        }
    }
    private volatile WakeRoundStats lastRound;
    WakeRoundStats lastRoundStats() {
        return lastRound;
    }
    private void observeTerminalAsync(String runId, long waitSeconds) {
        OBSERVER.submit(() -> {
            try {
                awaitTerminal(runId, waitSeconds);
            } catch (RuntimeException observerFailed) {
                logger.warn("[LIFECYCLE] service=cp event=wake_observe_failed runId={} reason={}",
                        runId, observerFailed.getClass().getSimpleName());
            }
        });
    }
    private void awaitTerminal(String runId, long waitSeconds) {
        if (alreadyTerminal(runId)) {
            logger.info("[LIFECYCLE] service=cp event=wake_await_already_terminal runId={}", runId);
            return;
        }
        CompletableFuture<Void> awaiter = new CompletableFuture<>();
        terminalAwaiters.put(runId, awaiter);
        if (alreadyTerminal(runId)) {
            terminalAwaiters.remove(runId, awaiter);
            logger.info("[LIFECYCLE] service=cp event=wake_await_raced_terminal runId={}", runId);
            return;
        }
        try {
            awaiter.get(waitSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            logger.warn("[LIFECYCLE] service=cp event=wake_await_interrupted runId={}", runId);
        } catch (Exception timedOut) {
            logger.warn("[LIFECYCLE] service=cp event=wake_await_timeout runId={} waitSeconds={} "
                    + "reason=no_terminal_event", runId, waitSeconds);
        } finally {
            terminalAwaiters.remove(runId, awaiter);
        }
    }
    private long waitSeconds() {
        try {
            String configured = configService == null ? null
                    : configService.resolve("agent-config", "wakeDispatchWaitSeconds", null, null);
            return configured == null ? DEFAULT_WAIT_SECONDS
                    : Math.max(1, Long.parseLong(configured.trim()));
        } catch (RuntimeException unreadable) {
            return DEFAULT_WAIT_SECONDS;
        }
    }
    private static java.util.concurrent.ExecutorService wakePool() {
        return WAKE_POOL;
    }
}
