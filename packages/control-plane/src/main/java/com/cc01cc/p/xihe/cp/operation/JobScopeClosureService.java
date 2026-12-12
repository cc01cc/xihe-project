package com.cc01cc.p.xihe.cp.operation;

import com.cc01cc.p.xihe.cp.runtime.RuntimeJobClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class JobScopeClosureService {
    private static final Logger logger = LoggerFactory.getLogger(JobScopeClosureService.class);
    private final JobStateService jobStateService;
    private final RuntimeJobClient runtimeJobClient;
    public JobScopeClosureService(JobStateService jobStateService, RuntimeJobClient runtimeJobClient) {
        this.jobStateService = jobStateService;
        this.runtimeJobClient = runtimeJobClient;
    }
    public int closeRunScope(String runId) {
        return close(jobStateService.findActiveForScope(JobStateService.SCOPE_RUN, runId),
                JobStateService.REASON_SCOPE_RUN_END, JobStateService.SCOPE_RUN, runId);
    }
    public int closeSessionScope(String sessionId) {
        return close(jobStateService.findActiveForScope(JobStateService.SCOPE_SESSION, sessionId),
                JobStateService.REASON_SCOPE_SESSION_STOP, JobStateService.SCOPE_SESSION, sessionId);
    }
    private int close(List<JobStateService.ActiveJob> actives, String reason,
                      String scope, String boundaryKey) {
        if (actives == null || actives.isEmpty()) {
            return 0;
        }
        int closed = 0;
        int unconfirmed = 0;
        for (JobStateService.ActiveJob job : actives) {
            String jobId = job.archive().jobId();
            if (jobId != null && !jobId.isBlank()) {
                RuntimeJobClient.JobCancelResult result =
                        runtimeJobClient.cancelJob(job.archive().workspaceId(), jobId);
                if (!result.reachable()) {
                    unconfirmed++;
                    continue;
                }
                if (!result.found()) {
                    Map<String, Object> orphaned = new LinkedHashMap<>();
                    orphaned.put("status", "orphaned");
                    orphaned.put("cancelReason", JobStateService.REASON_JOB_MISSING);
                    jobStateService.upsertById(job.workspaceJobId(), orphaned);
                    closed++;
                    continue;
                }
                if (!"cancelled".equals(result.status())) {
                    unconfirmed++;
                    continue;
                }
            }
            Map<String, Object> incoming = new LinkedHashMap<>();
            incoming.put("status", "cancelled");
            incoming.put("cancelReason", reason);
            incoming.put("cleanupStatus", "completed");
            jobStateService.upsertById(job.workspaceJobId(), incoming);
            closed++;
        }
        logger.info("[LIFECYCLE] service=cp event=job_scope_closed scope={} boundaryKey={} closed={} unconfirmed={}",
                scope, boundaryKey, closed, unconfirmed);
        return closed;
    }
}
