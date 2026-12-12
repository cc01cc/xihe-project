package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.auth.entity.UserQuestion;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserQuestionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class ChatRunDispatchRecoveryService {
    private static final Logger logger = LoggerFactory.getLogger(ChatRunDispatchRecoveryService.class);
    private final ChatRunRepository runs;
    private final UserQuestionRepository questions;
    private final RunDispatchQueue queue;
    private final ChatRunDispatchQueueService dispatchQueueService;
    private final ChatRunDispatchDrainService drainService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private SpawnChildJoinProjection spawnChildJoins;
    public ChatRunDispatchRecoveryService(ChatRunRepository runs,
                                          UserQuestionRepository questions,
                                          RunDispatchQueue queue,
                                          ChatRunDispatchQueueService dispatchQueueService,
                                          ChatRunDispatchDrainService drainService) {
        this.runs = runs;
        this.questions = questions;
        this.queue = queue;
        this.dispatchQueueService = dispatchQueueService;
        this.drainService = drainService;
    }
    @Order(Ordered.LOWEST_PRECEDENCE)
    @EventListener(ApplicationReadyEvent.class)
    public void replayParkedAnswersOnStartup() {
        List<ChatRun> queued = runs.findByStatus("queued");
        if (queued.isEmpty()) {
            return;
        }
        Set<String> sessions = new LinkedHashSet<>();
        int rebuilt = 0;
        for (ChatRun run : queued) {
            try {
                Optional<UserQuestion> answered = questions
                        .findFirstByRunIdAndStateOrderByCreatedAtDescIdDesc(
                                run.getId(), UserQuestion.STATE_ANSWERED);
                if (answered.isEmpty()) {
                    if (rebuildSpawnJoin(run)) {
                        sessions.add(run.getSessionId());
                        rebuilt++;
                    }
                    continue;
                }
                if (!dispatchQueueService.renewParkedLease(run.getId().toString())) {
                    logger.info("[LIFECYCLE] service=cp event=chat_run_dispatch_rebuild_skipped "
                                    + "runId={} reason=not_queued_anymore", run.getId());
                    continue;
                }
                UserQuestion row = answered.get();
                queue.park(new RunDispatchQueue.Entry(run.getId().toString(), run.getSessionId(),
                        Instant.now(), new RunDispatchQueue.QuestionResume(
                                run.getId().toString(), run.getSessionId(),
                                row.getId().toString(), row.getAnswer())));
                sessions.add(run.getSessionId());
                rebuilt++;
                logger.info("[LIFECYCLE] service=cp event=chat_run_dispatch_queue_rebuilt "
                                + "sessionId={} runId={} questionId={}",
                        run.getSessionId(), run.getId(), row.getId());
            } catch (Exception e) {
                logger.error("[LIFECYCLE] service=cp event=chat_run_dispatch_rebuild_failed "
                        + "runId={} sessionId={}", run.getId(), run.getSessionId(), e);
            }
        }
        for (String sessionId : sessions) {
            try {
                drainService.drain(sessionId);
            } catch (Exception e) {
                logger.error("[LIFECYCLE] service=cp event=chat_run_dispatch_replay_drain_failed sessionId={}",
                        sessionId, e);
            }
        }
        logger.info("[LIFECYCLE] service=cp event=chat_run_dispatch_replay_completed rebuilt={} sessions={}",
                rebuilt, sessions.size());
    }
    private boolean rebuildSpawnJoin(ChatRun run) {
        if (spawnChildJoins == null || !spawnChildJoins.hasProjection(run.getId())
                || spawnChildJoins.hasLiveChildren(run.getId())) {
            return false;
        }
        if (queue.isParked(run.getSessionId(), run.getId().toString())) {
            return false;
        }
        List<SpawnJoinChildResult> childResults;
        try {
            childResults = spawnChildJoins.childResultsForParent(run.getId());
        } catch (RuntimeException invalidJoin) {
            logger.error("[LIFECYCLE] service=cp event=chat_run_spawn_join_rebuild_failed "
                            + "runId={} sessionId={} reason={}",
                    run.getId(), run.getSessionId(), invalidJoin.getMessage());
            return false;
        }
        if (!dispatchQueueService.renewParkedLease(run.getId().toString())) {
            logger.info("[LIFECYCLE] service=cp event=chat_run_dispatch_rebuild_skipped "
                    + "runId={} reason=not_queued_anymore", run.getId());
            return false;
        }
        queue.park(new RunDispatchQueue.Entry(run.getId().toString(), run.getSessionId(),
                Instant.now(), new RunDispatchQueue.SpawnJoinResume(
                        run.getId().toString(), run.getSessionId(), childResults)));
        logger.info("[LIFECYCLE] service=cp event=chat_run_spawn_join_rebuilt sessionId={} "
                        + "runId={} childResults={}",
                run.getSessionId(), run.getId(), childResults.size());
        return true;
    }
}
