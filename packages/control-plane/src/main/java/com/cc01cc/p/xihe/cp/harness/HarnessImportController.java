package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.logging.RequestIdFilter;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.auth.service.MultiuserUsageService;
import jakarta.annotation.PreDestroy;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;

import java.io.IOException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;

/**
 * Minimal public entry point for a configured harness adapter.
 *
 * <p>No adapter is installed by default. Callers receive a typed 501 instead
 * of an ad-hoc importer or a source-specific fallback.</p>
 */
@RestController
@RequestMapping("/api/v1/harness/imports")
public class HarnessImportController {

    private static final String IMPORT_ATOM = ToolFaceRegistry.ACTION_WRITE_WORKSPACE_CONTENT;

    private final HarnessHistoryStore store;
    private final HarnessAdapterRegistry adapters;
    private final RequesterAuthority requesterAuthority;
    private final AuditLogger audit;
    private final HarnessAttachmentMaterializer materializer;
    private final MultiuserUsageService multiuserUsage;
    private final HarnessIngressStore ingress;
    private final HarnessDomainStore domainStore;
    private final HarnessRawSnapshotStore rawSnapshots;
    private final ExecutorService scanExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore scanSlots = new Semaphore(2);

    public HarnessImportController(
            HarnessHistoryStore store,
            HarnessAdapterRegistry adapters,
            RequesterAuthority requesterAuthority,
            AuditLogger audit,
            HarnessAttachmentMaterializer materializer,
            MultiuserUsageService multiuserUsage,
            HarnessIngressStore ingress,
            HarnessDomainStore domainStore,
            HarnessRawSnapshotStore rawSnapshots) {
        this.store = store;
        this.adapters = adapters;
        this.requesterAuthority = requesterAuthority;
        this.audit = audit;
        this.materializer = materializer;
        this.multiuserUsage = multiuserUsage;
        this.ingress = ingress;
        this.domainStore = domainStore;
        this.rawSnapshots = rawSnapshots;
    }

    @PostMapping
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:WRITE_WORKSPACE_CONTENT")
    public ResponseBodyEmitter run(
            @RequestParam(required = false) String sourceKind,
            @RequestParam(defaultValue = "false") boolean dryRun) {
        UUID workspaceId = workspaceId();
        String owner = owner();
        HarnessSourceAdapter adapter = adapter(sourceKind);
        Set<String> capabilities = TenantContext.getCapabilities();
        String workspaceRole = TenantContext.getWorkspaceRole();
        String workspaceSource = TenantContext.getWorkspaceSource();
        String requestId = org.slf4j.MDC.get(RequestIdFilter.MDC_KEY);
        requesterAuthority.requireActionAtom(IMPORT_ATOM);
        ResponseBodyEmitter emitter = new ResponseBodyEmitter(120_000L);
        if (!scanSlots.tryAcquire()) {
            emitter.completeWithError(new CpApiException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "HARNESS_IMPORT_BUSY",
                    "Harness import executor is saturated"));
            return emitter;
        }
        try {
            scanExecutor.execute(() -> {
                try {
                    TenantContext.setUserId(owner);
                    TenantContext.setWorkspaceId(workspaceId.toString());
                    TenantContext.setWorkspaceRole(workspaceRole);
                    TenantContext.setWorkspaceSource(workspaceSource);
                    TenantContext.setCapabilities(capabilities);
                    if (requestId != null) {
                        org.slf4j.MDC.put(RequestIdFilter.MDC_KEY, requestId);
                    }
                    HarnessImportService.ImportReport report =
                            service(adapter, owner, workspaceId)
                                    .run(owner, workspaceId, dryRun);
                    emitter.send(report, org.springframework.http.MediaType.APPLICATION_JSON);
                    emitter.complete();
                } catch (IOException | RuntimeException error) {
                    emitter.completeWithError(error);
                } finally {
                    scanSlots.release();
                    TenantContext.clear();
                    org.slf4j.MDC.remove(RequestIdFilter.MDC_KEY);
                }
            });
        } catch (RejectedExecutionException rejected) {
            scanSlots.release();
            emitter.completeWithError(new CpApiException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "HARNESS_IMPORT_BUSY",
                    "Harness import executor is saturated"));
        }
        return emitter;
    }

    private HarnessImportService service(
            HarnessSourceAdapter adapter, String owner, UUID workspaceId) {
        return new HarnessImportService(
                store,
                adapter,
                (actor, kind) -> requesterAuthority.requireActionAtom(IMPORT_ATOM),
                event -> audit.record(
                        null,
                        "harness.import",
                        event.action(),
                        auditDetail(event),
                        workspaceId.toString(),
                        event.ownerPrincipalId()),
                materializer,
                (principal, bytes) -> {
                    if (multiuserUsage != null) {
                        multiuserUsage.requireHarnessImportBytesAllowed(
                                UUID.fromString(principal), bytes);
                    }
                },
                java.time.Clock.systemUTC(),
                60_000L,
                ingress,
                domainStore,
                rawSnapshots);
    }

    @PreDestroy
    void shutdown() {
        scanExecutor.shutdownNow();
    }

    private HarnessSourceAdapter adapter(String sourceKind) {
        var available = adapters.availableAdapters();
        if (available.isEmpty()) {
            throw new CpApiException(HttpStatus.NOT_IMPLEMENTED,
                    "HARNESS_ADAPTER_UNAVAILABLE",
                    "No harness source adapter is available");
        }
        if (sourceKind == null || sourceKind.isBlank()) {
            if (available.size() == 1) {
                return available.getFirst();
            }
            throw new CpApiException(HttpStatus.BAD_REQUEST,
                    "HARNESS_SOURCE_KIND_REQUIRED",
                    "sourceKind is required when multiple adapters are configured");
        }
        return adapters.available(sourceKind).orElseThrow(() -> new CpApiException(
                HttpStatus.NOT_FOUND,
                "HARNESS_SOURCE_UNAVAILABLE",
                "Requested harness source is not available ("
                        + adapters.status(sourceKind)
                                .map(HarnessAdapterRegistry.AdapterStatus::reason)
                                .orElse("UNKNOWN_SOURCE") + ")"));
    }

    private static UUID workspaceId() {
        String value = TenantContext.getWorkspaceId();
        if (value == null || value.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST,
                    "WORKSPACE_CONTEXT_REQUIRED",
                    "Workspace context is required");
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException error) {
            throw new CpApiException(HttpStatus.BAD_REQUEST,
                    "INVALID_WORKSPACE_ID", "Workspace context must be a UUID", error);
        }
    }

    private static String owner() {
        String value = TenantContext.getUserId();
        if (value == null || value.isBlank()) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED,
                    "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        return value;
    }

    private static String auditDetail(HarnessImportHooks.AuditEvent event) {
        return "outcome=" + event.outcome()
                + " source=" + event.sourceKind()
                + " session=" + event.sourceSessionId()
                + " events=" + event.eventCount()
                + " chunks=" + event.chunkCount()
                + " attachments=" + event.attachmentCount()
                + " error=" + (event.errorCode() == null ? "" : event.errorCode());
    }
}
