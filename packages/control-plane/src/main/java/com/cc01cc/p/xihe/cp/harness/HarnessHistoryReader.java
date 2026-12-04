package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.HarnessAttachmentLink;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.HarnessEvent;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.HarnessEventChunk;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.HarnessSession;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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

    public static final int MAX_SEARCH_SESSIONS = 500;
    public static final int MAX_SEARCH_EVENTS_PER_SESSION = 2_000;
    public static final int MAX_SEARCH_RESULTS = 100;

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

    /**
     * Owner-aware metadata search. The result never contains event body text; it only reports
     * whether the query matched session metadata or how many events matched. Callers must perform
     * an explicit {@link #read(UUID, UUID, String)} to obtain content.
     */
    public List<SessionSearchHit> search(
            UUID workspaceId, String viewerPrincipalId, String query) {
        String needle = normalize(query);
        if (needle.isEmpty() || viewerPrincipalId == null || viewerPrincipalId.isBlank()) {
            return List.of();
        }
        List<SessionSearchHit> hits = new ArrayList<>();
        Map<UUID, Optional<HarnessHistoryStore.SourceIdentity>> identities =
                new HashMap<>();
        int scanned = 0;
        for (HarnessSession session : listSessions(workspaceId, viewerPrincipalId)) {
            if (hits.size() >= MAX_SEARCH_RESULTS) {
                break;
            }
            if (scanned++ >= MAX_SEARCH_SESSIONS) {
                break;
            }
            HarnessHistoryStore.SourceIdentity identity = identities
                    .computeIfAbsent(session.id(),
                            id -> store.sourceIdentity(workspaceId, id))
                    .orElse(null);
            if (matchesMetadata(session, needle)) {
                hits.add(hit(session, identity, false, 0));
                continue;
            }
            int eventMatches = matchingEvents(workspaceId, session.id(), needle);
            if (eventMatches > 0) {
                hits.add(hit(session, identity, true, eventMatches));
            }
        }
        return List.copyOf(hits);
    }

    private static SessionSearchHit hit(
            HarnessSession session,
            HarnessHistoryStore.SourceIdentity identity,
            boolean eventBodyMatched,
            int matchedEventCount) {
        return new SessionSearchHit(
                session,
                identity == null ? null : identity.sourceKind(),
                identity == null ? null : identity.formatFamily(),
                identity == null ? null : identity.formatVersion(),
                eventBodyMatched,
                matchedEventCount);
    }

    private static boolean matchesMetadata(HarnessSession session, String needle) {
        String haystack = normalize(session.title() + " " + session.cwdLabel() + " "
                + session.sourceSessionId());
        return haystack.contains(needle);
    }

    private int matchingEvents(UUID workspaceId, UUID sessionId, String needle) {
        int matches = 0;
        List<HarnessEvent> events = store.listEvents(workspaceId, sessionId);
        for (int index = 0;
             index < events.size() && index < MAX_SEARCH_EVENTS_PER_SESSION;
             index++) {
            HarnessEvent event = events.get(index);
            if (event.contentText() != null
                    && normalize(event.contentText()).contains(needle)) {
                matches++;
            }
        }
        return matches;
    }

    private static String normalize(String value) {
        return value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
    }

    public record SessionDetail(
            HarnessSession session,
            List<EventDetail> events) {
    }

    public record SessionSearchHit(
            HarnessSession session,
            String sourceKind,
            String formatFamily,
            Integer formatVersion,
            boolean eventBodyMatched,
            int matchedEventCount) {
    }

    public record EventDetail(
            HarnessEvent event,
            List<HarnessEventChunk> chunks,
            List<HarnessAttachmentLink> attachments) {
    }
}
