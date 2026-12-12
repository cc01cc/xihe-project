package com.cc01cc.p.xihe.cp.auth.repository;

import com.cc01cc.p.xihe.cp.auth.entity.InstanceIdentity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface InstanceIdentityRepository extends JpaRepository<InstanceIdentity, Short> {
    @Modifying
    @Query(value = "INSERT INTO instance_identity (id, instance_id, created_at, updated_at) "
            + "SELECT 1, CAST(:instanceId AS UUID), NOW(), NOW() "
            + "WHERE NOT EXISTS (SELECT 1 FROM instance_identity WHERE id = 1)",
            nativeQuery = true)
    int insertIfAbsent(@Param("instanceId") String instanceId);
    @Modifying
    @Query(value = "UPDATE provider_connections SET owner_id = :ownerId "
            + "WHERE owner_type = 'INSTANCE' AND owner_id = 'instance'", nativeQuery = true)
    int backfillInstanceConnectionOwner(@Param("ownerId") String ownerId);
    @Query(value = "SELECT COUNT(*) FROM provider_connections "
            + "WHERE owner_type = 'INSTANCE' AND owner_id = 'instance'", nativeQuery = true)
    long countSentinelInstanceConnections();
}
