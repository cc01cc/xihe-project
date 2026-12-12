package com.cc01cc.p.xihe.cp.auth.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

import java.util.UUID;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.repository.query.Param;
import org.springframework.data.jpa.repository.Query;
import jakarta.persistence.LockModeType;
import com.cc01cc.p.xihe.cp.auth.entity.User;

import java.util.Optional;

/**
 * The admin list endpoint takes optional filters ({@code q}/{@code status}/{@code includeDeleted}/
 * paging), so this repository extends {@link JpaSpecificationExecutor} and a Specification keeps
 * the null-combinations out of JPQL string concatenation.
 *
 * <p>The instance tier is a role binding, so "how many usable administrators are left" is a
 * binding query ({@code GrantDefaultService#countActiveInstanceAdmins}), not a counter here.</p>
 */
public interface UserRepository extends JpaRepository<User, UUID>, JpaSpecificationExecutor<User> {
    Optional<User> findByEmail(String email);
    boolean existsByEmail(String email);

    /** Username is a unique account handle (login + member lookup). */
    Optional<User> findByUsername(String username);
    boolean existsByUsername(String username);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.id = :id")
    Optional<User> findByIdForUpdate(UUID id);

    /** Creation/transfer must freeze an ACTIVE, non-soft-deleted human as Agent Owner. */
    @Query("select u from User u where u.id = :id and u.status = com.cc01cc.p.xihe.cp.auth.entity.UserStatus.ACTIVE"
            + " and u.deletedAt is null")
    Optional<User> findUsableHumanById(@Param("id") UUID id);

}
