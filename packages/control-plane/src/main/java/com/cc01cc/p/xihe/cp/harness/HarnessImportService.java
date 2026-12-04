package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.harness.HarnessFormatRegistry.Completeness;
import com.cc01cc.p.xihe.cp.harness.HarnessFormatRegistry.Detection;
import com.cc01cc.p.xihe.cp.harness.HarnessFormatRegistry.Resolution;
import com.cc01cc.p.xihe.cp.harness.HarnessSourceAdapter.SessionDescriptor;

import java.io.IOException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Minimal, storage-neutral harness history importer.
 *
 * <p>One source adapter is read-only. The importer persists only through the
 * {@link HarnessHistoryStore} boundary; a JDBC implementation can later wrap
 * each session in one transaction without changing the protocol.</p>
 */
public final class HarnessImportService {

    public static final int CHUNK_CHARS = 2_000;
    public static final int MAX_EVENTS_PER_SESSION = 20_000;
    public static final int MAX_EVENT_CHARS = 2_000_000;
    public static final int MAX_SESSIONS_PER_RUN = 2_000;
    private static final long DEFAULT_RUN_BUDGET_MILLIS = 60_000L;
    private static final int BUDGET_CHECK_INTERVAL = 256;
    private final HarnessHistoryStore store;
    private final HarnessSourceAdapter adapter;
    private final HarnessImportHooks.Authorizer authorizer;
    private final HarnessImportHooks.AuditSink audit;
    private final HarnessAttachmentMaterializer materializer;
    private final HarnessImportHooks.AttachmentQuota attachmentQuota;
    private final HarnessFormatRegistry formats;
    private final HarnessIngressStore ingress;
    private final HarnessDomainStore domainStore;
    private final HarnessRawSnapshotStore rawSnapshots;
    private final Clock clock;
    private final long runBudgetMillis;

    public HarnessImportService(
            HarnessHistoryStore store,
            HarnessSourceAdapter adapter,
            HarnessImportHooks.Authorizer authorizer,
            HarnessImportHooks.AuditSink audit) {
        this(store, adapter, authorizer, audit, null, null, Clock.systemUTC());
    }

    public HarnessImportService(
            HarnessHistoryStore store,
            HarnessSourceAdapter adapter,
            HarnessImportHooks.Authorizer authorizer,
            HarnessImportHooks.AuditSink audit,
            Clock clock) {
        this(store, adapter, authorizer, audit, null, null, clock);
    }

    public HarnessImportService(
            HarnessHistoryStore store,
            HarnessSourceAdapter adapter,
            HarnessImportHooks.Authorizer authorizer,
            HarnessImportHooks.AuditSink audit,
            HarnessAttachmentMaterializer materializer,
            Clock clock) {
        this(store, adapter, authorizer, audit, materializer, null, clock);
    }

    public HarnessImportService(
            HarnessHistoryStore store,
            HarnessSourceAdapter adapter,
            HarnessImportHooks.Authorizer authorizer,
            HarnessImportHooks.AuditSink audit,
            HarnessAttachmentMaterializer materializer,
            HarnessImportHooks.AttachmentQuota attachmentQuota,
            Clock clock) {
        this(store, adapter, authorizer, audit, materializer, attachmentQuota, clock,
                DEFAULT_RUN_BUDGET_MILLIS);
    }

    public HarnessImportService(
            HarnessHistoryStore store,
            HarnessSourceAdapter adapter,
            HarnessImportHooks.Authorizer authorizer,
            HarnessImportHooks.AuditSink audit,
            HarnessAttachmentMaterializer materializer,
            HarnessImportHooks.AttachmentQuota attachmentQuota,
            Clock clock,
            long runBudgetMillis) {
        this(store, adapter, authorizer, audit, materializer, attachmentQuota,
                clock, runBudgetMillis, null, null, null);
    }

    public HarnessImportService(
            HarnessHistoryStore store,
            HarnessSourceAdapter adapter,
            HarnessImportHooks.Authorizer authorizer,
            HarnessImportHooks.AuditSink audit,
            HarnessAttachmentMaterializer materializer,
            HarnessImportHooks.AttachmentQuota attachmentQuota,
            Clock clock,
            long runBudgetMillis,
            HarnessIngressStore ingress) {
        this(store, adapter, authorizer, audit, materializer, attachmentQuota,
                clock, runBudgetMillis, ingress, null, null);
    }

    public HarnessImportService(
            HarnessHistoryStore store,
            HarnessSourceAdapter adapter,
            HarnessImportHooks.Authorizer authorizer,
            HarnessImportHooks.AuditSink audit,
            HarnessAttachmentMaterializer materializer,
            HarnessImportHooks.AttachmentQuota attachmentQuota,
            Clock clock,
            long runBudgetMillis,
            HarnessIngressStore ingress,
            HarnessDomainStore domainStore) {
        this(store, adapter, authorizer, audit, materializer, attachmentQuota,
                clock, runBudgetMillis, ingress, domainStore, null);
    }

    public HarnessImportService(
            HarnessHistoryStore store,
            HarnessSourceAdapter adapter,
            HarnessImportHooks.Authorizer authorizer,
            HarnessImportHooks.AuditSink audit,
            HarnessAttachmentMaterializer materializer,
            HarnessImportHooks.AttachmentQuota attachmentQuota,
            Clock clock,
            long runBudgetMillis,
            HarnessIngressStore ingress,
            HarnessDomainStore domainStore,
            HarnessRawSnapshotStore rawSnapshots) {
        this.store = Objects.requireNonNull(store, "store");
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.authorizer = Objects.requireNonNull(authorizer, "authorizer");
        this.audit = Objects.requireNonNull(audit, "audit");
        this.materializer = materializer;
        this.attachmentQuota = attachmentQuota;
        this.formats = HarnessFormatRegistry.of(List.of(adapter));
        this.ingress = ingress;
        this.domainStore = domainStore;
        this.rawSnapshots = rawSnapshots;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.runBudgetMillis = Math.max(1, runBudgetMillis);
    }

    public ImportReport run(String ownerPrincipalId, boolean dryRun) {
        return run(ownerPrincipalId, null, dryRun);
    }

    public ImportReport run(String ownerPrincipalId, UUID workspaceId, boolean dryRun) {
        requireText(ownerPrincipalId, "ownerPrincipalId");
        String sourceKind = requireText(adapter.sourceKind(), "sourceKind");
        String sourceId = requireText(adapter.sourceId(), "sourceId");
        authorizer.requireImport(ownerPrincipalId, sourceKind);
        UUID importId = startIngress(ownerPrincipalId, workspaceId, sourceKind, sourceId, dryRun);

        List<SessionDescriptor> descriptors;
        try {
            descriptors = List.copyOf(adapter.listSessions());
        } catch (IOException | RuntimeException error) {
            audit.record(new HarnessImportHooks.AuditEvent(
                    "harness.import.source", ownerPrincipalId, sourceKind, "",
                    "FAILED", 0, 0, 0, "SOURCE_LIST_FAILED"));
            ImportReport failedReport = HarnessImportReports.report(
                    dryRun, sourceKind, 0,
                    new HarnessImportReports.Tally(0, 0, 1, 0, 0, 0),
                    List.of(new SessionOutcome(
                            "", SessionStatus.FAILED, 0, 0, 0,
                            "SOURCE_LIST_FAILED", detail(error))),
                    List.of(issue("", "", "SOURCE_LIST_FAILED",
                            error.getClass().getSimpleName())));
            finishIngress(workspaceId, importId, 0, 0, 0, 1, "SOURCE_LIST_FAILED");
            return failedReport;
        }

        List<ImportIssue> issues = new ArrayList<>();
        if (descriptors.size() > MAX_SESSIONS_PER_RUN) {
            descriptors = descriptors.subList(0, MAX_SESSIONS_PER_RUN);
            issues.add(issue("", "", "SESSION_SCAN_LIMIT",
                    "listed sessions were truncated to " + MAX_SESSIONS_PER_RUN));
        }
        HarnessHistoryStore.HarnessSource source = dryRun
                ? store.findSource(workspaceId, sourceKind, sourceId).orElse(null)
                : store.ensureSource(workspaceId, new HarnessHistoryStore.NewSource(
                        sourceKind, sourceId, adapter.label(), ownerPrincipalId),
                        declaredSourceFormat());

        HarnessImportReports.Tally tally = new HarnessImportReports.Tally();
        List<SessionOutcome> outcomes = new ArrayList<>();
        long deadline = System.nanoTime() + runBudgetMillis * 1_000_000L;
        for (SessionDescriptor descriptor : descriptors) {
            String sessionId = descriptor == null ? "" : safe(descriptor.sourceSessionId());
            if (System.nanoTime() > deadline) {
                tally.failed++;
                SessionOutcome outcome = new SessionOutcome(
                        sessionId, SessionStatus.FAILED, 0, 0, 0,
                        "IMPORT_TIME_BUDGET_EXCEEDED",
                        "remaining sessions were not scanned");
                outcomes.add(outcome);
                issues.add(issue(sessionId, "", "IMPORT_TIME_BUDGET_EXCEEDED",
                        "run exceeded " + runBudgetMillis + " ms"));
                auditFailed(ownerPrincipalId, sourceKind, sessionId, "IMPORT_TIME_BUDGET_EXCEEDED");
                continue;
            }
            try {
                String detectedSessionId = descriptor == null
                        ? "" : safe(descriptor.sourceSessionId());
                Detection detection = detect(detectedSessionId);
                Resolution resolution = formats.resolve(detection);
                if (resolution.status() != HarnessFormatRegistry.Status.SUPPORTED) {
                    SessionStatus status = resolution.status()
                            == HarnessFormatRegistry.Status.UNVERIFIED
                            ? SessionStatus.METADATA_ONLY : SessionStatus.FAILED;
                    SessionOutcome outcome = new SessionOutcome(
                            detectedSessionId, status, 0, 0, 0,
                            resolution.errorCode(), resolution.evidence());
                    outcomes.add(outcome);
                    tally.add(outcome);
                    recordItem(workspaceId, importId, detectedSessionId,
                            descriptor == null ? null : descriptor.cursor(),
                            status, detection, resolution, outcome);
                    audit.record(auditEvent(
                            ownerPrincipalId, sourceKind, detectedSessionId,
                            status.name(), outcome));
                    if (status == SessionStatus.FAILED) {
                        issues.add(issue(detectedSessionId, "", resolution.errorCode(),
                                resolution.evidence()));
                    }
                    continue;
                }
                SessionOutcome outcome = runSession(
                        ownerPrincipalId, workspaceId, sourceKind, source, descriptor,
                        dryRun, issues, deadline, detection, resolution);
                outcomes.add(outcome);
                tally.add(outcome);
                recordItem(workspaceId, importId, detectedSessionId,
                        descriptor.cursor(), statusFor(outcome), detection, resolution, outcome);
                if (!dryRun && resolution.status()
                        == HarnessFormatRegistry.Status.SUPPORTED) {
                    updateSourceDetection(workspaceId, source, detection, resolution);
                }
            } catch (Exception error) {
                tally.failed++;
                SessionOutcome outcome = new SessionOutcome(
                        sessionId, SessionStatus.FAILED, 0, 0, 0,
                        "SESSION_IMPORT_FAILED", detail(error));
                outcomes.add(outcome);
                issues.add(issue(sessionId, "", "SESSION_IMPORT_FAILED",
                        error.getClass().getSimpleName()));
                auditFailed(ownerPrincipalId, sourceKind, sessionId, "SESSION_IMPORT_FAILED");
                recordItem(workspaceId, importId, sessionId, null,
                        SessionStatus.FAILED, null, null, outcome);
            }
        }
        finishIngress(workspaceId, importId, descriptors.size(), tally.imported,
                tally.skipped, tally.failed, null);
        return HarnessImportReports.report(
                dryRun, sourceKind, descriptors.size(), tally, outcomes, issues);
    }

    private UUID startIngress(
            String ownerPrincipalId,
            UUID workspaceId,
            String sourceKind,
            String sourceId,
            boolean dryRun) {
        if (ingress == null || dryRun || workspaceId == null) {
            return null;
        }
        return ingress.startImport(new HarnessIngressStore.Start(
                workspaceId, sourceKind, sourceId, ownerPrincipalId, false,
                adapter.format()));
    }

    private void finishIngress(
            UUID workspaceId,
            UUID importId,
            int listed,
            int imported,
            int skipped,
            int failed,
            String errorCode) {
        if (ingress == null || importId == null || workspaceId == null) {
            return;
        }
        ingress.finishImport(workspaceId, importId, new HarnessIngressStore.Finish(
                failed > 0 ? "completed_with_failures" : "completed",
                listed, imported, skipped, failed, errorCode));
    }

    private void recordItem(
            UUID workspaceId,
            UUID importId,
            String sourceSessionId,
            String cursor,
            SessionStatus status,
            Detection detection,
            Resolution resolution,
            SessionOutcome outcome) {
        if (ingress == null || importId == null || workspaceId == null) {
            return;
        }
        Completeness completeness = resolution == null
                ? Completeness.METADATA_ONLY : resolution.completeness();
        ingress.recordItem(workspaceId, importId, new HarnessIngressStore.Item(
                sourceSessionId,
                status == null ? "failed" : status.name().toLowerCase(
                        java.util.Locale.ROOT),
                cursor,
                completeness,
                detection,
                resolution,
                outcome.eventCount(),
                outcome.chunkCount(),
                outcome.attachmentCount(),
                outcome.errorCode(),
                outcome.errorDetail()));
    }

    private void updateSourceDetection(
            UUID workspaceId,
            HarnessHistoryStore.HarnessSource source,
            Detection detection,
            Resolution resolution) {
        if (ingress == null || workspaceId == null || source == null) {
            return;
        }
        ingress.updateSourceDetection(workspaceId, source.id(), detection, resolution);
    }

    private Detection detect(String sourceSessionId) {
        try {
            Detection detection = adapter.detectFormat(sourceSessionId);
            return detection == null
                    ? Detection.unverified(adapter.sourceKind(),
                            adapter.format().family(), 0, "adapter returned no detection")
                    : detection;
        } catch (IOException | RuntimeException error) {
            return Detection.unverified(adapter.sourceKind(),
                    adapter.format().family(), 0,
                    "detection failed: " + error.getClass().getSimpleName());
        }
    }

    private HarnessHistoryStore.SourceFormat declaredSourceFormat() {
        HarnessFormatRegistry.AdapterFormat format = adapter.format();
        return new HarnessHistoryStore.SourceFormat(
                format.family(), format.version(), format.adapterVersion(),
                "high", "adapter-declared");
    }

    private static SessionStatus statusFor(SessionOutcome outcome) {
        return outcome.status();
    }

    private void auditFailed(
            String ownerPrincipalId, String sourceKind, String sessionId, String code) {
        audit.record(new HarnessImportHooks.AuditEvent(
                "harness.import.session", ownerPrincipalId, sourceKind,
                sessionId, "FAILED", 0, 0, 0, code));
    }

    private SessionOutcome runSession(
            String ownerPrincipalId,
            UUID workspaceId,
            String sourceKind,
            HarnessHistoryStore.HarnessSource source,
            SessionDescriptor descriptor,
            boolean dryRun,
            List<ImportIssue> issues,
            long deadline,
            Detection detection,
            Resolution resolution) throws IOException {
        return new HarnessSessionImporter(
                store, adapter, materializer, attachmentQuota, audit, clock, domainStore,
                rawSnapshots)
                .run(ownerPrincipalId, workspaceId, sourceKind, source, descriptor,
                        dryRun, issues, deadline, detection, resolution);
    }

    private HarnessImportHooks.AuditEvent auditEvent(
            String ownerPrincipalId,
            String sourceKind,
            String sourceSessionId,
            String outcome,
            SessionOutcome result) {
        return new HarnessImportHooks.AuditEvent(
                "harness.import.session",
                ownerPrincipalId,
                sourceKind,
                sourceSessionId,
                outcome,
                result.eventCount(),
                result.chunkCount(),
                result.attachmentCount(),
                result.errorCode());
    }

    private static ImportIssue issue(
            String sourceSessionId, String sourceEventId, String code, String detail) {
        return new ImportIssue(sourceSessionId, sourceEventId, code, detail);
    }

    private static String requireText(String value, String field) {
        if (blank(value)) {
            throw new IllegalArgumentException(field + " is required");
        }
        return value;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private static String detail(Exception error) {
        String message = error.getMessage();
        return message == null || message.isBlank()
                ? error.getClass().getSimpleName() : message;
    }

    public record SessionOutcome(
            String sourceSessionId,
            SessionStatus status,
            int eventCount,
            int chunkCount,
            int attachmentCount,
            String errorCode,
            String errorDetail) {
    }

    public record ImportIssue(
            String sourceSessionId,
            String sourceEventId,
            String code,
            String detail) {
    }

    public record ImportReport(
            boolean dryRun,
            String sourceKind,
            int listed,
            int imported,
            int skipped,
            int failed,
            int eventCount,
            int chunkCount,
            int attachmentCount,
            List<SessionOutcome> outcomes,
            List<ImportIssue> issues) {
    }

    public enum SessionStatus {
        IMPORTED,
        WOULD_IMPORT,
        SKIPPED,
        WOULD_SKIP,
        METADATA_ONLY,
        FAILED
    }
}
