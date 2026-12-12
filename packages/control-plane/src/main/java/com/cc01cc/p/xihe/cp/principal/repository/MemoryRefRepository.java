package com.cc01cc.p.xihe.cp.principal.repository;

import com.cc01cc.p.xihe.cp.principal.entity.MemoryRef;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

/**
 * The structured provenance child of one memory row.
 *
 * <p>The write side is deliberately absent: refs are created by {@code MemoryWriteService} together
 * with the memory row, so a repository method cannot commit half a ref on its own. This interface
 * only exposes the reads the deletion and export faces consume.</p>
 */
@Repository
public interface MemoryRefRepository extends JpaRepository<MemoryRef, UUID> {

    List<MemoryRef> findByMemoryIdOrderByCreatedAtAsc(UUID memoryId);

    long countByMemoryId(UUID memoryId);

    /** The source-resource deletion lookup (for example {@code file:/docs/release.md}). */
    List<MemoryRef> findByRefKindAndRefId(String refKind, String refId);

    /** Every memory that recorded this session as a source. */
    List<MemoryRef> findBySessionId(UUID sessionId);

    /** Every memory that recorded this run as a source. */
    List<MemoryRef> findByRunId(UUID runId);
}
