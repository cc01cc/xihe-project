package com.cc01cc.p.xihe.cp.chat.repository;

import com.cc01cc.p.xihe.cp.chat.entity.SessionBranch;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface SessionBranchRepository extends JpaRepository<SessionBranch, UUID> {
    Optional<SessionBranch> findBySessionIdAndParentBranchIdIsNull(String sessionId);
    Optional<SessionBranch> findBySessionIdAndIdempotencyKey(String sessionId, String idempotencyKey);
    List<SessionBranch> findBySessionIdOrderByCreatedAtAscIdAsc(String sessionId);
    @Modifying
    @Query("delete from SessionBranch b where b.sessionId = :sessionId")
    void deleteAllBySessionId(@Param("sessionId") String sessionId);
}
