package com.cc01cc.p.xihe.cp.chat.repository;

import com.cc01cc.p.xihe.cp.chat.entity.JudgeDecision;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

/**
 * Write-only — the audit table has no read API (v1), so this repository
 * deliberately exposes no finder methods beyond the JPA defaults.
 */
public interface JudgeDecisionRepository extends JpaRepository<JudgeDecision, UUID> {
}
