package com.cc01cc.p.xihe.cp.scratchpad.repository;

import com.cc01cc.p.xihe.cp.scratchpad.entity.ScratchpadNotebook;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ScratchpadNotebookRepository extends JpaRepository<ScratchpadNotebook, UUID> {

    List<ScratchpadNotebook> findByContainerIdAndArchivedAtIsNullOrderByUpdatedAtDesc(
            UUID containerId);

    List<ScratchpadNotebook> findByContainerIdOrderByArchivedAtAscUpdatedAtDesc(UUID containerId);

    Optional<ScratchpadNotebook> findByIdAndContainerId(UUID id, UUID containerId);

    Optional<ScratchpadNotebook> findByContainerIdAndLastOpKey(UUID containerId, String lastOpKey);

    long countByContainerIdAndArchivedAtIsNull(UUID containerId);

    List<ScratchpadNotebook> findByArchivedAtIsNullAndExpiresAtLessThanEqual(Instant cutoff);
}
