package com.cc01cc.p.xihe.cp.policy.repository;

import com.cc01cc.p.xihe.cp.policy.entity.PolicyRevisionEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.Optional;

public interface PolicyRevisionRepository extends JpaRepository<PolicyRevisionEntity, Short> {
    @Transactional(readOnly = true)
    @Query("select r.seq from PolicyRevisionEntity r where r.id = :id")
    Optional<Long> currentSeq(@Param("id") Short id);
    @Modifying
    @Transactional
    @Query("update PolicyRevisionEntity r set r.seq = r.seq + 1, r.updatedAt = :now where r.id = :id")
    int bump(@Param("id") Short id, @Param("now") Instant now);
}
