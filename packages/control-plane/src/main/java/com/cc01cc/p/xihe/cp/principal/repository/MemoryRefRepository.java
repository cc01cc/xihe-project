package com.cc01cc.p.xihe.cp.principal.repository;

import com.cc01cc.p.xihe.cp.principal.entity.MemoryRef;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.UUID;

@Repository
public interface MemoryRefRepository extends JpaRepository<MemoryRef, UUID> {
    List<MemoryRef> findByMemoryIdOrderByCreatedAtAsc(UUID memoryId);
    long countByMemoryId(UUID memoryId);
    List<MemoryRef> findByRefKindAndRefId(String refKind, String refId);
    List<MemoryRef> findBySessionId(UUID sessionId);
    List<MemoryRef> findByRunId(UUID runId);
}
