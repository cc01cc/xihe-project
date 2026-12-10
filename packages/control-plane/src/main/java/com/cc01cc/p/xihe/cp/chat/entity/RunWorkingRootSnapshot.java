package com.cc01cc.p.xihe.cp.chat.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;

import java.time.Instant;
import java.util.UUID;

/**
 * task-2088: the working root frozen on one Run. The host path is CP-private audit state;
 * Runtime execution keeps resolving the path from {@code rootId}.
 */
@Embeddable
public class RunWorkingRootSnapshot {

    @Column(name = "working_root_id", columnDefinition = "uuid")
    private UUID rootId;

    @Column(name = "working_root_host_path", columnDefinition = "TEXT")
    private String hostPath;

    @Column(name = "working_root_source", length = 24)
    private String source;

    @Column(name = "working_root_resolved_at")
    private Instant resolvedAt;

    public UUID getRootId() {
        return rootId;
    }

    public void setRootId(UUID rootId) {
        this.rootId = rootId;
    }

    public String getHostPath() {
        return hostPath;
    }

    public void setHostPath(String hostPath) {
        this.hostPath = hostPath;
    }

    public String getSource() {
        return source;
    }

    public void setSource(String source) {
        this.source = source;
    }

    public Instant getResolvedAt() {
        return resolvedAt;
    }

    public void setResolvedAt(Instant resolvedAt) {
        this.resolvedAt = resolvedAt;
    }
}
