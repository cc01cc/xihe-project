package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.harness.HarnessImportService.ImportIssue;
import com.cc01cc.p.xihe.cp.harness.HarnessImportService.ImportReport;
import com.cc01cc.p.xihe.cp.harness.HarnessImportService.SessionOutcome;

import java.util.List;

/** Keeps the importer's counters and report construction out of the orchestration method. */
final class HarnessImportReports {

    private HarnessImportReports() {
    }

    static ImportReport report(
            boolean dryRun,
            String sourceKind,
            int listed,
            Tally tally,
            List<SessionOutcome> outcomes,
            List<ImportIssue> issues) {
        return new ImportReport(
                dryRun, sourceKind, listed, tally.imported, tally.skipped, tally.failed,
                tally.eventCount, tally.chunkCount, tally.attachmentCount,
                List.copyOf(outcomes), List.copyOf(issues));
    }

    static final class Tally {
        int imported;
        int skipped;
        int failed;
        int eventCount;
        int chunkCount;
        int attachmentCount;

        Tally() {
        }

        Tally(
                int imported, int skipped, int failed,
                int eventCount, int chunkCount, int attachmentCount) {
            this.imported = imported;
            this.skipped = skipped;
            this.failed = failed;
            this.eventCount = eventCount;
            this.chunkCount = chunkCount;
            this.attachmentCount = attachmentCount;
        }

        void add(SessionOutcome outcome) {
            switch (outcome.status()) {
                case IMPORTED -> imported++;
                case SKIPPED, METADATA_ONLY -> skipped++;
                case WOULD_IMPORT, WOULD_SKIP -> {
                    // Dry-run outcomes are not counted as persisted imports.
                }
                case FAILED -> failed++;
            }
            eventCount += outcome.eventCount();
            chunkCount += outcome.chunkCount();
            attachmentCount += outcome.attachmentCount();
        }
    }
}
