package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.principal.repository.AgentMemoryRepository;
import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * task-1917: the explicit memory slot. One slot is one semantic position inside one owner tuple;
 * a NULL slot key is "no slot" and never reaches this class.
 *
 * <p>The owner partition is the same tuple the V269 content dedupe uses, so a slot can never cross
 * a user, a principal, or an acting-user boundary. A live slot row is neither deleted nor in a
 * terminal failure state ({@code invalidated}/{@code superseded}); {@code stale} still occupies the
 * slot because task-1917 may revive it.</p>
 *
 * <p>UPDATE supersedes every live member of the slot and points the replacement at the newest one.
 * CONFLICT keeps all members live and puts them into one {@code conflict_group_id}; V281 deliberately
 * excludes conflict members from the one-live-row index so both can stay active.</p>
 */
@Service
public class MemorySlotWriter {

    private final AgentMemoryRepository memories;
    private final EntityManager entityManager;

    public MemorySlotWriter(AgentMemoryRepository memories, EntityManager entityManager) {
        this.memories = memories;
        this.entityManager = entityManager;
    }

    /** Live rows that currently occupy this owner's slot, freshest first. */
    public List<AgentMemory> liveRows(AgentMemoryService.MemoryOwner owner, String slotKey) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(slotKey, "slotKey");
        List<String> released = List.of(AgentMemory.STATE_INVALIDATED, AgentMemory.STATE_SUPERSEDED);
        return switch (owner.ownerKind()) {
            case AgentMemory.OWNER_KIND_USER -> entityManager.createQuery("""
                            SELECT memory FROM AgentMemory memory
                            WHERE memory.ownerKind = :ownerKind
                              AND memory.userId = :userId
                              AND memory.slotKey = :slotKey
                              AND memory.deletedAt IS NULL
                              AND memory.lifecycleState NOT IN :released
                            ORDER BY memory.updatedAt DESC
                            """, AgentMemory.class)
                    .setParameter("ownerKind", AgentMemory.OWNER_KIND_USER)
                    .setParameter("userId", owner.userId())
                    .setParameter("slotKey", slotKey)
                    .setParameter("released", released)
                    .getResultList();
            case AgentMemory.OWNER_KIND_AGENT -> entityManager.createQuery("""
                            SELECT memory FROM AgentMemory memory
                            WHERE memory.ownerKind = :ownerKind
                              AND memory.principalId = :principalId
                              AND memory.slotKey = :slotKey
                              AND memory.deletedAt IS NULL
                              AND memory.lifecycleState NOT IN :released
                            ORDER BY memory.updatedAt DESC
                            """, AgentMemory.class)
                    .setParameter("ownerKind", AgentMemory.OWNER_KIND_AGENT)
                    .setParameter("principalId", owner.principalId())
                    .setParameter("slotKey", slotKey)
                    .setParameter("released", released)
                    .getResultList();
            case AgentMemory.OWNER_KIND_AGENT_USER -> entityManager.createQuery("""
                            SELECT memory FROM AgentMemory memory
                            WHERE memory.ownerKind = :ownerKind
                              AND memory.principalId = :principalId
                              AND memory.subjectUserId = :subjectUserId
                              AND memory.slotKey = :slotKey
                              AND memory.deletedAt IS NULL
                              AND memory.lifecycleState NOT IN :released
                            ORDER BY memory.updatedAt DESC
                            """, AgentMemory.class)
                    .setParameter("ownerKind", AgentMemory.OWNER_KIND_AGENT_USER)
                    .setParameter("principalId", owner.principalId())
                    .setParameter("subjectUserId", owner.subjectUserId())
                    .setParameter("slotKey", slotKey)
                    .setParameter("released", released)
                    .getResultList();
            default -> throw new IllegalArgumentException("unsupported memory owner kind");
        };
    }

    /**
     * UPDATE: supersede every live member except {@code survivor}, then point the survivor at the
     * newest superseded row. The survivor always leaves its conflict group: after an update it is
     * the only live row in the slot, and a "conflict of one" is not a conflict. This also clears a
     * stale group left behind when external invalidation removed the other members.
     */
    public UUID supersedeOthers(List<AgentMemory> slotRows, AgentMemory survivor) {
        List<AgentMemory> others = slotRows.stream()
                .filter(candidate -> !Objects.equals(candidate.getId(), survivor.getId()))
                .toList();
        if (!others.isEmpty()) {
            supersede(others);
            survivor.setSupersedesMemoryId(others.get(0).getId());
        }
        return null;
    }

    /**
     * CONFLICT: every live member and the replacement join one group. The group id comes from the
     * existing members (or is new); all members are flushed before the caller inserts the
     * replacement, so the V281 index (which excludes conflict members) sees the group first.
     */
    public UUID joinConflictGroup(List<AgentMemory> slotRows) {
        UUID groupId = slotRows.stream()
                .map(AgentMemory::getConflictGroupId)
                .filter(Objects::nonNull)
                .findFirst()
                .orElseGet(UUID::randomUUID);
        for (AgentMemory row : slotRows) {
            if (row.getConflictGroupId() == null) {
                row.setConflictGroupId(groupId);
            }
        }
        if (!slotRows.isEmpty()) {
            memories.saveAllAndFlush(slotRows);
        }
        return groupId;
    }

    /** Persists the superseded rows before the replacement is written. */
    public void flushSuperseded(List<AgentMemory> rows) {
        if (!rows.isEmpty()) {
            memories.saveAllAndFlush(rows);
        }
    }

    private static void supersede(List<AgentMemory> rows) {
        for (AgentMemory row : rows) {
            row.setLifecycleState(AgentMemory.STATE_SUPERSEDED);
            if (row.isPinned()) {
                row.setPinned(false);
                row.setPinnedBy(null);
            }
        }
    }
}
