package com.cc01cc.p.xihe.cp.plugin;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface SessionPluginBindingRepository
        extends JpaRepository<SessionPluginBinding, SessionPluginBinding.AttachmentKey> {
    List<SessionPluginBinding> findBySessionIdAndDetachedAtIsNullOrderByAttachedAtAsc(
            UUID sessionId);
    Optional<SessionPluginBinding> findBySessionIdAndBindingId(UUID sessionId, UUID bindingId);
    long countByBindingId(UUID bindingId);
    @Query("select coalesce(max(a.revision), 0) from SessionPluginBinding a"
            + " where a.sessionId = :sessionId")
    int maxRevision(@Param("sessionId") UUID sessionId);
}
