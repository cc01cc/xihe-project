package com.cc01cc.p.xihe.cp.policy.repository;

import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.auth.entity.UserStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface GrantPresetBindingRepository extends JpaRepository<GrantPresetBinding, UUID> {
    List<GrantPresetBinding> findBySubjectTypeAndSubjectId(String subjectType, UUID subjectId);
    List<GrantPresetBinding> findBySubjectTypeAndSubjectIdAndScopeType(String subjectType, UUID subjectId,
                                                                     String scopeType);
    List<GrantPresetBinding> findBySubjectTypeAndScopeType(String subjectType, String scopeType);
    List<GrantPresetBinding> findBySubjectTypeAndScopeTypeAndScopeId(String subjectType,
                                                                   String scopeType, UUID scopeId);
    boolean existsBySubjectTypeAndSubjectIdAndScopeTypeAndScopeId(String subjectType, UUID subjectId,
                                                                 String scopeType, UUID scopeId);
    List<GrantPresetBinding> findByRoleId(UUID roleId);
    long countByRoleId(UUID roleId);
    List<GrantPresetBinding> findByRoleIdIn(Collection<UUID> roleIds);
    @Query("select count(b) from GrantPresetBinding b join User u on u.id = b.subjectId "
            + "where b.roleId = :roleId and b.scopeType = 'instance' "
            + "and b.subjectType = 'user' and u.status = :status and u.deletedAt is null")
    long countActiveUserBindingsForRole(@Param("roleId") UUID roleId,
                                        @Param("status") UserStatus status);
    @Query("select count(distinct b.subjectId) from GrantPresetBinding b join User u "
            + "on u.id = b.subjectId where b.subjectType = 'user' and b.scopeType = 'instance' "
            + "and b.roleId in :roleIds and u.status = :status and u.deletedAt is null")
    long countActiveUsersWithInstanceRoles(@Param("roleIds") java.util.Collection<UUID> roleIds,
                                           @Param("status") UserStatus status);
    @Query("select count(b) from GrantPresetBinding b join User u on u.id = b.subjectId "
            + "where b.roleId = :roleId and b.scopeType = 'workspace' and b.scopeId = :scopeId "
            + "and b.subjectType = 'user' and u.status = :status and u.deletedAt is null")
    long countActiveUserBindingsForRoleInWorkspace(@Param("roleId") UUID roleId,
                                                   @Param("scopeId") UUID scopeId,
                                                   @Param("status") UserStatus status);
    @Modifying
    @Query("delete from GrantPresetBinding b where b.subjectType = :subjectType and b.subjectId = :subjectId")
    int deleteBySubject(@Param("subjectType") String subjectType, @Param("subjectId") UUID subjectId);
    @Modifying
    @Query("delete from GrantPresetBinding b where b.roleId = :roleId")
    void deleteByRoleId(@Param("roleId") UUID roleId);
}
