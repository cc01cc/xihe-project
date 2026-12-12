package com.cc01cc.p.xihe.cp.operation;

import com.cc01cc.p.xihe.cp.runtime.RuntimeJobClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
public class JobReconciliationService {
    private static final Logger logger = LoggerFactory.getLogger(JobReconciliationService.class);
    private final JobStateService jobStateService;
    private final RuntimeJobClient runtimeJobClient;
    private final Duration window;
    public JobReconciliationService(
            JobStateService jobStateService,
            RuntimeJobClient runtimeJobClient,
            @Value("${cp.job.reconcile-window-hours:168}") long windowHours) {
        this.jobStateService = jobStateService;
        this.runtimeJobClient = runtimeJobClient;
        this.window = Duration.ofHours(windowHours);
    }
    @Scheduled(fixedDelayString = "${cp.job.reconcile-interval-ms:300000}",
            initialDelayString = "${cp.job.reconcile-initial-delay-ms:120000}")
    public void reconcileRunningJobs() {
        List<JobStateService.JobStateRef> candidates =
                jobStateService.findRunningSince(Instant.now().minus(window));
        if (candidates.isEmpty()) {
            return;
        }
        int interrupted = 0;
        String currentBootId = runtimeJobClient.runtimeBootId();
        if (currentBootId != null) {
            List<String> workspaces = candidates.stream()
                    .map(JobStateService.JobStateRef::workspaceId)
                    .filter(java.util.Objects::nonNull)
                    .distinct()
                    .toList();
            for (String workspaceId : workspaces) {
                interrupted += jobStateService.markInterruptedForRuntimeRestart(workspaceId, currentBootId);
            }
        }
        int synced = 0;
        int orphaned = 0;
        int unreachable = 0;
        for (JobStateService.JobStateRef ref : candidates) {
            if (ref.workspaceJobId() == null || ref.jobId() == null) {
                continue;
            }
            RuntimeJobClient.JobStatusResult result =
                    runtimeJobClient.jobStatus(ref.workspaceId(), ref.jobId());
            if (result.unreachable()) {
                unreachable++;
                continue;
            }
            if (!result.found()) {
                Map<String, Object> incoming = new LinkedHashMap<>();
                incoming.put("status", "orphaned");
                incoming.put("cancelReason", "destroy_orphan");
                jobStateService.upsertById(ref.workspaceJobId(), incoming);
                orphaned++;
                continue;
            }
            jobStateService.syncJobInfoById(ref.workspaceJobId(), ref.workspaceId(), result.job());
            synced++;
        }
        logger.info("[LIFECYCLE] service=cp event=job_reconcile_completed candidates={} synced={} orphaned={} unreachable={} interrupted={}",
                candidates.size(), synced, orphaned, unreachable, interrupted);
    }
}
