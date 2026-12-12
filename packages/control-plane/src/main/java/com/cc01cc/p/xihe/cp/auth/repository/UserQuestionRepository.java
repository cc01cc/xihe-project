package com.cc01cc.p.xihe.cp.auth.repository;

import com.cc01cc.p.xihe.cp.auth.entity.UserQuestion;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface UserQuestionRepository extends JpaRepository<UserQuestion, UUID> {
    List<UserQuestion> findByAddresseeUserIdAndStateOrderByCreatedAtDesc(UUID addresseeUserId,
            String state, Pageable pageable);
    long countByAddresseeUserIdAndState(UUID addresseeUserId, String state);
    Optional<UserQuestion> findByIdAndAddresseeUserId(UUID id, UUID addresseeUserId);
    List<UserQuestion> findBySessionIdOrderByCreatedAtDesc(UUID sessionId);
    List<UserQuestion> findByRunIdAndStateIn(UUID runId, Collection<String> states);
    boolean existsByRunIdAndState(UUID runId, String state);
    Optional<UserQuestion> findFirstByRunIdAndStateOrderByCreatedAtDescIdDesc(UUID runId, String state);
    Optional<UserQuestion> findFirstByRunIdOrderByCreatedAtDescIdDesc(UUID runId);
    @Query("select q.state from UserQuestion q where q.id = :id")
    Optional<String> findStateById(@Param("id") UUID id);
    @Transactional
    @Modifying
    @Query("update UserQuestion q set q.state = 'answered', q.answer = :answer, q.settledAt = :at "
            + "where q.id = :id and q.state = 'pending' "
            + "and (q.expiresAt is null or q.expiresAt > :at)")
    int markAnswered(@Param("id") UUID id, @Param("answer") String answer, @Param("at") Instant at);
    @Transactional
    @Modifying
    @Query("update UserQuestion q set q.state = :state, q.settledAt = :at "
            + "where q.id = :id and q.state = 'pending'")
    int settlePending(@Param("id") UUID id, @Param("state") String state, @Param("at") Instant at);
    @Transactional
    @Modifying
    @Query("update UserQuestion q set q.state = :state, q.settledAt = :at "
            + "where q.runId = :runId and q.state = 'pending'")
    int settlePendingForRun(@Param("runId") UUID runId, @Param("state") String state,
            @Param("at") Instant at);
    @Transactional
    @Modifying
    @Query("update UserQuestion q set q.state = 'expired', q.settledAt = :at "
            + "where q.addresseeUserId = :addresseeUserId and q.state = 'pending' "
            + "and q.expiresAt is not null and q.expiresAt <= :at")
    int settleExpiredForAddressee(@Param("addresseeUserId") UUID addresseeUserId,
            @Param("at") Instant at);
    @Transactional
    @Modifying
    @Query("update UserQuestion q set q.state = 'expired', q.settledAt = :at "
            + "where q.id = :id and q.state = 'pending' "
            + "and q.expiresAt is not null and q.expiresAt <= :at")
    int settleExpiredById(@Param("id") UUID id, @Param("at") Instant at);
    @Transactional
    @Modifying
    @Query("update UserQuestion q set q.state = 'expired', q.settledAt = :at "
            + "where q.state = 'pending' "
            + "and q.expiresAt is not null and q.expiresAt <= :at")
    int settleExpiredAll(@Param("at") Instant at);
}
