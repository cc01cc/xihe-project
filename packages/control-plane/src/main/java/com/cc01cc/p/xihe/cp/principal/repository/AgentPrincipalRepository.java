package com.cc01cc.p.xihe.cp.principal.repository;

import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import jakarta.persistence.LockModeType;

import java.util.List;
import java.util.UUID;

public interface AgentPrincipalRepository extends JpaRepository<AgentPrincipal, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select p from AgentPrincipal p where p.id = :id")
    java.util.Optional<AgentPrincipal> findByIdForUpdate(
            @org.springframework.data.repository.query.Param("id") UUID id);

    /**
     * The default list view filters on the audit creator. The column is a
     * {@code uuid} behind {@code UuidStringConverter}, so plain equality (no {@code IgnoreCase}
     * — it would emit {@code lower(uuid)} and fail on Postgres) binds as a uuid and keeps the
     * {@code idx_agent_principals_created_by_user} index usable. Visibility only — authorization is
     * still atoms + memberships + bindings.
     */
    List<AgentPrincipal> findByCreatedByUserId(String createdByUserId);

    /** The owner field is the visibility/governance relation, never the creator audit. */
    List<AgentPrincipal> findByAgentOwnerUserId(UUID agentOwnerUserId);

    /**
     * The principals a template is actually referenced by. {@code templateId} is a TEXT
     * column holding the template id string, so the caller passes the string form it stored — the
     * query never casts a uuid into text (that would defeat the index and could match a prefix).
     */
    List<AgentPrincipal> findByTemplateId(String templateId);

}
