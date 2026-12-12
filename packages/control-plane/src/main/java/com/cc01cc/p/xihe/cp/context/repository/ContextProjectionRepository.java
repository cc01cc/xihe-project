package com.cc01cc.p.xihe.cp.context.repository;

import com.cc01cc.p.xihe.cp.context.entity.ContextProjection;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public interface ContextProjectionRepository extends JpaRepository<ContextProjection, UUID> {

    // Locate by the durable (session_id, projection_type, branch_id) key: a
    // Session may own one projection per branch, so a lookup that omits the
    // branch would silently pick an arbitrary one.
    Optional<ContextProjection> findBySessionIdAndProjectionTypeAndBranchId(
            String sessionId, String projectionType, String branchId);

    long deleteBySessionId(String sessionId);
}
