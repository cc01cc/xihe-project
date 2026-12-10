package com.cc01cc.p.xihe.cp.chat.repository;

import com.cc01cc.p.xihe.cp.chat.entity.TaskExecutionLink;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** task-1649: execution slices attached to a workspace task. */
public interface TaskExecutionLinkRepository extends JpaRepository<TaskExecutionLink, UUID> {

    List<TaskExecutionLink> findByTaskIdOrderByCreatedAtAsc(UUID taskId);

    List<TaskExecutionLink> findByTaskIdInOrderByCreatedAtAsc(Collection<UUID> taskIds);

    List<TaskExecutionLink> findByTaskIdInAndRetiredAtIsNull(Collection<UUID> taskIds);

    List<TaskExecutionLink> findBySessionIdAndRetiredAtIsNull(UUID sessionId);

    Optional<TaskExecutionLink> findByIdAndTaskId(UUID id, UUID taskId);

    Optional<TaskExecutionLink> findFirstByTaskIdAndSessionIdAndRunIdAndAgentPrincipalIdAndRetiredAtIsNull(
            UUID taskId, UUID sessionId, UUID runId, UUID agentPrincipalId);
}
