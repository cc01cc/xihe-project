package com.cc01cc.p.xihe.cp.util;

/**
 * A business-owned fail-open counter registration consumed by observability.
 *
 * <p>The interface lives below both slices so the observability module never
 * imports workspace, checkpoint, or chat services.</p>
 */
public interface AuditFailOpenMetricSource {

    String auditFailOpenComponent();

    long auditFailOpenFailureCount();
}
