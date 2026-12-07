package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.harness.DshV4HistoryReader.DshDetail;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.HarnessAttachmentLink;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.HarnessEvent;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.HarnessSession;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.SessionMetadata;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.SourceIdentity;
import com.cc01cc.p.xihe.cp.harness.HarnessHistoryStore.SourceMetadata;
import com.cc01cc.p.xihe.cp.harness.HarnessIngressStore.ItemView;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * Read-only browse/search projection for imported harness history.
 *
 * <p>Search deliberately answers metadata and match counts only. Body text is
 * returned exclusively by {@link #detail}, which the Agent invokes through the
 * audited {@code harness_history_read} face. The human UI and the Agent face
 * share this service so the two cannot disagree about completeness flags.</p>
 */
@Service
public class HarnessHistoryCatalogService {

    public static final int MAX_BROWSE_SESSIONS = 500;
    public static final int MAX_SEARCH_HITS = 100;
    public static final int MAX_EVENTS = 2_000;
    public static final int MAX_DETECTIONS = 100;
    public static final int DEFAULT_LIMIT = 100;

    private final HarnessHistoryReader reader;
    private final HarnessHistoryStore store;
    private final HarnessIngressStore ingress;
    private final DshV4HistoryReader dsh;
    private final JdbcHarnessHistoryReadStore readStore;

    public HarnessHistoryCatalogService(
            HarnessHistoryReader reader,
            HarnessHistoryStore store,
            HarnessIngressStore ingress,
            DshV4HistoryReader dsh,
            JdbcHarnessHistoryReadStore readStore) {
        this.reader = reader;
        this.store = store;
        this.ingress = ingress;
        this.dsh = dsh;
        this.readStore = readStore;
    }

    public CatalogView browse(UUID workspaceId, String viewerPrincipalId, BrowseFilter filter) {
        BrowseFilter effective = filter == null ? BrowseFilter.empty() : filter;
        int limit = clamp(effective.limit(), DEFAULT_LIMIT, MAX_BROWSE_SESSIONS);
        List<SourceMetadata> sourceRows = readStore == null
                ? store.listSourceMetadata(workspaceId) : readStore.listSources(workspaceId);
        List<SourceView> sources = sourceRows.stream()
                .filter(source -> visibleSource(source, viewerPrincipalId))
                .map(HarnessHistoryCatalogService::sourceView)
                .toList();
        List<SessionView> sessions = new ArrayList<>();
        for (HarnessSession session : reader.listSessions(workspaceId, viewerPrincipalId)) {
            SessionView view = sessionView(workspaceId, session, viewerPrincipalId);
            if (!matches(view, effective, workspaceId, session.id())) {
                continue;
            }
            sessions.add(view);
            if (sessions.size() >= limit) {
                break;
            }
        }
        List<DetectionView> detections = ingress
                .listRecentItems(workspaceId, viewerPrincipalId, MAX_DETECTIONS).stream()
                .filter(item -> item.sourceKind() != null
                        && !item.sourceKind().isBlank()
                        && (effective.sourceKind() == null
                        || effective.sourceKind().equalsIgnoreCase(item.sourceKind())))
                .map(HarnessHistoryCatalogService::detectionView)
                .toList();
        long metadataOnly = sessions.stream().filter(SessionView::metadataOnly).count();
        long unverified = sessions.stream().filter(SessionView::unverified).count();
        return new CatalogView(
                Instant.now(),
                sources,
                List.copyOf(sessions),
                detections,
                new Stats(
                        sources.size(),
                        sessions.size(),
                        detections.size(),
                        metadataOnly,
                        unverified));
    }

    public Optional<SessionDetailView> detail(
            UUID workspaceId, UUID sessionId, String viewerPrincipalId, boolean includeDsh) {
        Optional<HarnessHistoryReader.SessionDetail> detail =
                reader.read(workspaceId, sessionId, viewerPrincipalId);
        if (detail.isEmpty()) {
            return Optional.empty();
        }
        HarnessSession session = detail.get().session();
        SessionView sessionView = sessionView(workspaceId, session, viewerPrincipalId);
        List<EventView> events = new ArrayList<>();
        for (HarnessHistoryReader.EventDetail event : detail.get().events()) {
            if (events.size() >= MAX_EVENTS) {
                break;
            }
            events.add(eventView(event));
        }
        DshDetail dshDetail = null;
        String dshUnavailable = null;
        if (includeDsh && "dsh".equalsIgnoreCase(sessionView.sourceKind())) {
            dshDetail = dsh.read(workspaceId, sessionId).orElse(null);
            if (dshDetail == null) {
                dshUnavailable = "DSH_PROJECTION_MISSING";
            }
        }
        return Optional.of(new SessionDetailView(
                sessionView, List.copyOf(events), dshDetail, dshUnavailable));
    }

    public List<SearchHitView> search(
            UUID workspaceId,
            String viewerPrincipalId,
            String query,
            String sourceKind,
            int limit) {
        int bounded = clamp(limit, 20, MAX_SEARCH_HITS);
        List<SearchHitView> hits = new ArrayList<>();
        for (HarnessHistoryReader.SessionSearchHit hit
                : reader.search(workspaceId, viewerPrincipalId, query)) {
            SessionView view = sessionView(workspaceId, hit.session(), viewerPrincipalId);
            if (sourceKind != null && !sourceKind.isBlank()
                    && !sourceKind.equalsIgnoreCase(view.sourceKind())) {
                continue;
            }
            hits.add(new SearchHitView(
                    view.sessionId(),
                    view.sourceKind(),
                    view.formatFamily(),
                    view.formatVersion(),
                    view.adapterVersion(),
                    view.completeness(),
                    view.metadataOnly(),
                    view.unverified(),
                    view.title(),
                    view.cwdLabel(),
                    view.sourceSessionId(),
                    view.startedAt(),
                    view.endedAt(),
                    hit.eventBodyMatched(),
                    hit.matchedEventCount(),
                    false));
            if (hits.size() >= bounded) {
                break;
            }
        }
        return List.copyOf(hits);
    }

    public DetectionPage detections(
            UUID workspaceId, String viewerPrincipalId, String sourceKind, int limit) {
        int bounded = clamp(limit, 20, MAX_DETECTIONS);
        List<DetectionView> items = ingress
                .listRecentItems(workspaceId, viewerPrincipalId, bounded).stream()
                .filter(item -> sourceKind == null || sourceKind.isBlank()
                        || sourceKind.equalsIgnoreCase(item.sourceKind()))
                .map(HarnessHistoryCatalogService::detectionView)
                .toList();
        return new DetectionPage(items);
    }

    private SessionView sessionView(
            UUID workspaceId, HarnessSession session, String viewerPrincipalId) {
        SessionMetadata metadata = store.sessionMetadata(workspaceId, session.id()).orElse(null);
        if (metadata == null && readStore != null) {
            metadata = readStore.sessionMetadata(workspaceId, session.id()).orElse(null);
        }
        if (metadata == null) {
            metadata = fallbackMetadata(workspaceId, session);
        }
        boolean metadataOnly = metadata.metadataOnly();
        boolean unverified = metadata.unverified()
                || !"high".equalsIgnoreCase(metadata.detectionConfidence());
        return new SessionView(
                session.id(),
                metadata.sourceKind(),
                metadata.sourceId(),
                metadata.sourceLabel(),
                metadata.sourceSessionId(),
                session.title(),
                session.cwdLabel(),
                session.startedAt(),
                session.endedAt(),
                metadata.visibility(),
                metadata.ownerPrincipalId(),
                session.lastImportedAt(),
                metadata.formatFamily(),
                metadata.formatVersion(),
                metadata.adapterVersion(),
                metadata.normalizedSchemaVersion(),
                metadata.completeness(),
                metadata.projectionDomain(),
                metadata.detectionConfidence(),
                metadata.detectionEvidence(),
                metadataOnly,
                unverified);
    }

    private SessionMetadata fallbackMetadata(UUID workspaceId, HarnessSession session) {
        SourceIdentity identity = store.sourceIdentity(workspaceId, session.id()).orElse(null);
        return new SessionMetadata(
                session.id(),
                session.sourceId(),
                identity == null ? null : identity.sourceKind(),
                null,
                identity == null ? null : identity.sourceKind(),
                session.sourceSessionId(),
                identity == null ? null : identity.formatFamily(),
                identity == null ? null : identity.formatVersion(),
                identity == null ? null : identity.adapterVersion(),
                null,
                "unknown",
                null,
                "unverified",
                "format metadata is unavailable in this store",
                session.visibility().name().toLowerCase(Locale.ROOT),
                session.ownerPrincipalId(),
                session.lastImportedAt());
    }

    private boolean matches(
            SessionView view, BrowseFilter filter, UUID workspaceId, UUID sessionId) {
        if (filter.sourceKind() != null && !filter.sourceKind().isBlank()
                && !filter.sourceKind().equalsIgnoreCase(view.sourceKind())) {
            return false;
        }
        if (filter.project() != null && !filter.project().isBlank()
                && !contains(view.cwdLabel(), filter.project())) {
            return false;
        }
        if (filter.from() != null
                && (view.startedAt() == null || view.startedAt().isBefore(filter.from()))) {
            return false;
        }
        if (filter.to() != null
                && (view.startedAt() == null || view.startedAt().isAfter(filter.to()))) {
            return false;
        }
        if (filter.query() != null && !filter.query().isBlank()
                && !contains(view.title(), filter.query())
                && !contains(view.cwdLabel(), filter.query())
                && !contains(view.sourceSessionId(), filter.query())) {
            return false;
        }
        if (filter.role() != null && !filter.role().isBlank()) {
            boolean hasRole = false;
            List<HarnessEvent> events = store.listEvents(workspaceId, sessionId);
            for (int index = 0; index < events.size() && index < MAX_EVENTS; index++) {
                if (filter.role().equalsIgnoreCase(events.get(index).role())) {
                    hasRole = true;
                    break;
                }
            }
            return hasRole;
        }
        return true;
    }

    private static EventView eventView(HarnessHistoryReader.EventDetail detail) {
        HarnessEvent event = detail.event();
        List<AttachmentView> attachments = detail.attachments().stream()
                .map(HarnessHistoryCatalogService::attachmentView)
                .toList();
        return new EventView(
                event.id(),
                event.sequence(),
                event.role(),
                event.eventType(),
                event.toolName(),
                event.occurredAt(),
                event.contentText(),
                event.contentHash(),
                event.rawFileId(),
                detail.chunks().size(),
                attachments);
    }

    private static AttachmentView attachmentView(HarnessAttachmentLink link) {
        return new AttachmentView(
                link.id(),
                link.fileId(),
                link.status().name().toLowerCase(Locale.ROOT),
                link.sourceKind().name().toLowerCase(Locale.ROOT),
                link.sourceRef(),
                link.originalName(),
                link.mimeType(),
                link.sizeBytes(),
                link.fileId() == null ? null : "/api/v1/files/" + link.fileId());
    }

    private static SourceView sourceView(SourceMetadata source) {
        boolean unverified = source.detectionConfidence() == null
                || !"high".equalsIgnoreCase(source.detectionConfidence());
        return new SourceView(
                source.id(),
                source.sourceKind(),
                source.sourceId(),
                source.label(),
                source.formatFamily(),
                source.formatVersion(),
                source.adapterVersion(),
                source.detectionConfidence(),
                source.detectionEvidence(),
                unverified,
                source.createdAt(),
                source.lastImportAt());
    }

    private static DetectionView detectionView(ItemView item) {
        boolean unverified = "unverified".equalsIgnoreCase(item.detectionConfidence())
                || item.metadataOnly();
        return new DetectionView(
                item.sourceSessionId(),
                item.sourceKind(),
                item.status(),
                item.completeness(),
                item.formatFamily(),
                item.formatVersion(),
                item.adapterVersion(),
                item.normalizedSchemaVersion(),
                item.projectionDomain(),
                item.detectionConfidence(),
                item.detectionEvidence(),
                item.errorCode(),
                item.errorDetail(),
                item.eventCount(),
                item.chunkCount(),
                item.attachmentCount(),
                item.metadataOnly(),
                unverified,
                item.startedAt(),
                item.finishedAt());
    }

    private static boolean visibleSource(SourceMetadata source, String viewerPrincipalId) {
        if (source == null || viewerPrincipalId == null || viewerPrincipalId.isBlank()) {
            return false;
        }
        return "workspace_shared".equalsIgnoreCase(source.visibility())
                || viewerPrincipalId.equals(source.ownerPrincipalId());
    }

    private static boolean contains(String value, String needle) {
        return value != null
                && needle != null
                && value.toLowerCase(Locale.ROOT).contains(needle.toLowerCase(Locale.ROOT));
    }

    private static int clamp(int value, int fallback, int maximum) {
        if (value <= 0) {
            return fallback;
        }
        return Math.min(value, maximum);
    }

    public record BrowseFilter(
            String sourceKind,
            String project,
            Instant from,
            Instant to,
            String role,
            String query,
            int limit) {

        public static BrowseFilter empty() {
            return new BrowseFilter(null, null, null, null, null, null, 0);
        }
    }

    public record CatalogView(
            Instant generatedAt,
            List<SourceView> sources,
            List<SessionView> sessions,
            List<DetectionView> detections,
            Stats stats) {
    }

    public record Stats(
            int sourceCount,
            int sessionCount,
            int detectionCount,
            long metadataOnlyCount,
            long unverifiedCount) {
    }

    public record SourceView(
            UUID id,
            String sourceKind,
            String sourceId,
            String label,
            String formatFamily,
            Integer formatVersion,
            String adapterVersion,
            String detectionConfidence,
            String detectionEvidence,
            boolean unverified,
            Instant createdAt,
            Instant lastImportAt) {
    }

    public record SessionView(
            UUID sessionId, String sourceKind, String sourceId, String sourceLabel,
            String sourceSessionId, String title, String cwdLabel,
            Instant startedAt, Instant endedAt, String visibility, String ownerPrincipalId,
            Instant lastImportedAt, String formatFamily, Integer formatVersion,
            String adapterVersion, String normalizedSchemaVersion, String completeness,
            String projectionDomain, String detectionConfidence, String detectionEvidence,
            boolean metadataOnly, boolean unverified) {
    }

    public record DetectionView(
            String sourceSessionId, String sourceKind, String status, String completeness,
            String formatFamily, Integer formatVersion, String adapterVersion,
            String normalizedSchemaVersion, String projectionDomain,
            String detectionConfidence, String detectionEvidence,
            String errorCode, String errorDetail, int eventCount, int chunkCount,
            int attachmentCount, boolean metadataOnly, boolean unverified,
            Instant startedAt, Instant finishedAt) {
    }

    public record DetectionPage(List<DetectionView> detections) {}

    public record SessionDetailView(
            SessionView session,
            List<EventView> events,
            DshDetail dsh,
            String dshUnavailableReason) {
    }

    public record EventView(
            UUID eventId,
            long sequence,
            String role,
            String eventType,
            String toolName,
            Instant occurredAt,
            String contentText,
            String contentHash,
            UUID rawFileId,
            int chunkCount,
            List<AttachmentView> attachments) {
    }

    public record AttachmentView(
            UUID linkId,
            UUID fileId,
            String status,
            String sourceKind,
            String sourceRef,
            String originalName,
            String mimeType,
            long sizeBytes,
            String href) {
    }

    public record SearchHitView(
            UUID sessionId, String sourceKind, String formatFamily, Integer formatVersion,
            String adapterVersion, String completeness, boolean metadataOnly,
            boolean unverified, String title, String cwdLabel, String sourceSessionId,
            Instant startedAt, Instant endedAt, boolean eventBodyMatched,
            int matchedEventCount, boolean contextEligible) {
    }
}
