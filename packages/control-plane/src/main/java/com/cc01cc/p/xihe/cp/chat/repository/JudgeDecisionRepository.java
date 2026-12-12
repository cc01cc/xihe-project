package com.cc01cc.p.xihe.cp.chat.repository;

import com.cc01cc.p.xihe.cp.chat.entity.JudgeDecision;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.UUID;

public interface JudgeDecisionRepository extends JpaRepository<JudgeDecision, UUID> {
}
