package com.cc01cc.p.xihe.cp.auth.repository;

import com.cc01cc.p.xihe.cp.auth.entity.InstanceOwner;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public interface InstanceOwnerRepository extends JpaRepository<InstanceOwner, Short> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from InstanceOwner o where o.id = 1")
    Optional<InstanceOwner> lockSingleton();
}
