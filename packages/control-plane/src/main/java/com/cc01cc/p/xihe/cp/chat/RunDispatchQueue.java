package com.cc01cc.p.xihe.cp.chat;

import org.springframework.stereotype.Component;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;

@Component
public class RunDispatchQueue {
    public record QuestionResume(String runId, String sessionId, String questionId, String answer)
            implements ResumePayload {
    }
    public record ApprovalResume(String runId, String sessionId, String requestId,
                                 String userId, String workspaceId, ApprovalDecision decision)
            implements ResumePayload {
    }
    public record SpawnJoinResume(String runId, String sessionId,
                                  List<SpawnJoinChildResult> childResults)
            implements ResumePayload {
        public SpawnJoinResume {
            childResults = childResults == null ? List.of() : List.copyOf(childResults);
        }
    }
    public sealed interface ResumePayload permits QuestionResume, ApprovalResume, SpawnJoinResume {
    }
    public record Entry(String runId, String sessionId, Instant parkedAt, ResumePayload payload) {
    }
    private final ConcurrentHashMap<String, ConcurrentLinkedDeque<Entry>> bySession =
            new ConcurrentHashMap<>();
    public void park(Entry entry) {
        bySession.computeIfAbsent(entry.sessionId(), ignored -> new ConcurrentLinkedDeque<>()).addLast(entry);
    }
    public boolean parkIfAbsent(Entry entry) {
        for (ConcurrentLinkedDeque<Entry> deque : bySession.values()) {
            for (Entry parked : deque) {
                if (parked.runId().equals(entry.runId())) {
                    return false;
                }
            }
        }
        park(entry);
        return true;
    }
    public Entry pollFirst(String sessionId) {
        ConcurrentLinkedDeque<Entry> deque = bySession.get(sessionId);
        if (deque == null) {
            return null;
        }
        Entry head = deque.pollFirst();
        if (deque.isEmpty()) {
            bySession.remove(sessionId, deque);
        }
        return head;
    }
    public void reparkFirst(Entry entry) {
        bySession.computeIfAbsent(entry.sessionId(), ignored -> new ConcurrentLinkedDeque<>()).offerFirst(entry);
    }
    public boolean remove(String runId) {
        for (ConcurrentLinkedDeque<Entry> deque : bySession.values()) {
            if (deque.removeIf(entry -> entry.runId().equals(runId))) {
                return true;
            }
        }
        return false;
    }
    public int position(String sessionId, String runId) {
        ConcurrentLinkedDeque<Entry> deque = bySession.get(sessionId);
        if (deque == null) {
            return -1;
        }
        int index = 0;
        for (Entry entry : deque) {
            if (entry.runId().equals(runId)) {
                return index;
            }
            index++;
        }
        return -1;
    }
    public boolean isParked(String sessionId, String runId) {
        return position(sessionId, runId) >= 0;
    }
    public int parkedCount(String sessionId) {
        ConcurrentLinkedDeque<Entry> deque = bySession.get(sessionId);
        return deque == null ? 0 : deque.size();
    }
    public List<Entry> parkedEntries(String sessionId) {
        ConcurrentLinkedDeque<Entry> deque = bySession.get(sessionId);
        return deque == null ? List.of() : new ArrayList<>(deque);
    }
}
