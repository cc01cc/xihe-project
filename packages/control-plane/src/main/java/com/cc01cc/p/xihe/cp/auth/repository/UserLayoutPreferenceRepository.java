package com.cc01cc.p.xihe.cp.auth.repository;

import com.cc01cc.p.xihe.cp.auth.entity.UserLayoutPreference;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** task-1867: one preference row per user and scope, with a CAS guard on edits. */
public interface UserLayoutPreferenceRepository extends JpaRepository<UserLayoutPreference, UUID> {

    @Query("SELECT p FROM UserLayoutPreference p "
            + "WHERE p.userId = :userId AND p.scopeKind = 'global' AND p.workspaceId IS NULL")
    Optional<UserLayoutPreference> findGlobal(@Param("userId") UUID userId);

    @Query("SELECT p FROM UserLayoutPreference p "
            + "WHERE p.userId = :userId AND p.scopeKind = 'workspace' AND p.workspaceId = :workspaceId")
    Optional<UserLayoutPreference> findWorkspace(
            @Param("userId") UUID userId, @Param("workspaceId") UUID workspaceId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE UserLayoutPreference p SET "
            + "p.navWidth = :navWidth, "
            + "p.treeWidth = :treeWidth, "
            + "p.dockWidth = :dockWidth, "
            + "p.orgTreeWidth = :orgTreeWidth, "
            + "p.sessionOrder = :sessionOrder, "
            + "p.pinnedPanelViews = :pinnedPanelViews, "
            + "p.mainFloorHintShown = :mainFloorHintShown, "
            + "p.schemaVersion = :schemaVersion, "
            + "p.revision = p.revision + 1, "
            + "p.updatedAt = :updatedAt "
            + "WHERE p.id = :id AND p.revision = :expectedRevision")
    int casUpdate(@Param("id") UUID id,
                  @Param("expectedRevision") long expectedRevision,
                  @Param("navWidth") Integer navWidth,
                  @Param("treeWidth") Integer treeWidth,
                  @Param("dockWidth") Integer dockWidth,
                  @Param("orgTreeWidth") Integer orgTreeWidth,
                  @Param("sessionOrder") tools.jackson.databind.JsonNode sessionOrder,
                  @Param("pinnedPanelViews") tools.jackson.databind.JsonNode pinnedPanelViews,
                  @Param("mainFloorHintShown") boolean mainFloorHintShown,
                  @Param("schemaVersion") int schemaVersion,
                  @Param("updatedAt") Instant updatedAt);
}
