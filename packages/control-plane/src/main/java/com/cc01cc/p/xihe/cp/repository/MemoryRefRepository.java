package com.cc01cc.p.xihe.cp.repository;

import com.cc01cc.p.xihe.cp.entity.MemoryRef;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

/**
 * task-2006: the structured provenance child of one memory row.
 *
 * <p>The write side is deliberately absent: refs are created by {@code MemoryWriteService} together
 * with the memory row, so a repository method cannot commit half a ref on its own. This interface
 * only exposes reads that later slices (task-2007/2008) will consume.</p>
 */
@Repository
public interface MemoryRefRepository extends JpaRepository<MemoryRef, UUID> {

    List<MemoryRef> findByMemoryIdOrderByCreatedAtAsc(UUID memoryId);

    long countByMemoryId(UUID memoryId);
}
