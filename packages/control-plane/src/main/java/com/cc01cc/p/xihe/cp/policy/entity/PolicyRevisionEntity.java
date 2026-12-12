package com.cc01cc.p.xihe.cp.policy.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

@Entity
@Table(name = "policy_revision")
public class PolicyRevisionEntity {
    public static final short SINGLETON_ID = 1;
    @Id
    @Column(name = "id", nullable = false)
    private Short id;
    @Column(name = "seq", nullable = false)
    private Long seq;
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;
    public PolicyRevisionEntity() {
    }
    public PolicyRevisionEntity(Short id, Long seq, Instant updatedAt) {
        this.id = id;
        this.seq = seq;
        this.updatedAt = updatedAt;
    }
    public Short getId() {
        return id;
    }
    public Long getSeq() {
        return seq;
    }
    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
