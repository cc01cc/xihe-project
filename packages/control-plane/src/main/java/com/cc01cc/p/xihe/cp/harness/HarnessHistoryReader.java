package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.HarnessAttachmentLink;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.HarnessEvent;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.HarnessEventChunk;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.HarnessSession;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Minimal owner-aware read seam for imported history.
 *
 * <p>Private rows are visible only to their importer. A workspace-shared row
 * is visible to the workspace; sharing itself is a separate explicit action.
 * The UI and Agent tool faces are intentionally left to HARNESS-003.</p>
 */
@Service
public class HarnessHistoryReader {

    private final HarnessHistoryStore store;

    public HarnessHistoryReader(HarnessHistoryStore store) {
        this.store = store;
    }

    public List<HarnessSession> listSessions(UUID workspaceId, String viewerPrincipalId) {
        return store.listSessions(workspaceId).stream()
                .filter(session -> HarnessHistoryAccess.visibleTo(session, viewerPrincipalId))
                .toList();
    }

    public Optional<SessionDetail> read(
            UUID workspaceId, UUID sessionId, String viewerPrincipalId) {
        Optional<HarnessSession> session = store.findSession(workspaceId, sessionId);
        if (session.isEmpty()
                || !HarnessHistoryAccess.visibleTo(session.get(), viewerPrincipalId)) {
            return Optional.empty();
        }
        List<HarnessEvent> events = store.listEvents(workspaceId, sessionId);
        List<EventDetail> details = events.stream()
                .map(event -> new EventDetail(
                        event,
                        store.listChunks(workspaceId, event.id()),
                        store.listAttachmentLinks(workspaceId, event.id())))
                .toList();
        return Optional.of(new SessionDetail(session.get(), details));
    }

    public record SessionDetail(
            HarnessSession session,
            List<EventDetail> events) {
    }

    public record EventDetail(
            HarnessEvent event,
            List<HarnessEventChunk> chunks,
            List<HarnessAttachmentLink> attachments) {
    }
}
