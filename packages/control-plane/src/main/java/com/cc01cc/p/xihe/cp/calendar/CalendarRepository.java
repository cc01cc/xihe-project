package com.cc01cc.p.xihe.cp.calendar;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface CalendarRepository extends JpaRepository<CalendarSubject, UUID> {

    List<CalendarSubject> findByStatusOrderByCreatedAtAsc(String status);

    List<CalendarSubject> findByOwnerPrincipalKindAndOwnerPrincipalId(
            String ownerPrincipalKind, UUID ownerPrincipalId);

    Optional<CalendarSubject> findFirstByOwnerPrincipalKindAndOwnerPrincipalIdAndDefaultCalendarTrue(
            String ownerPrincipalKind, UUID ownerPrincipalId);
}
