package com.cc01cc.p.xihe.cp.chat.repository;

import com.cc01cc.p.xihe.cp.chat.entity.ConversationThread;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

/** Thread rows only; visibility is decided by the service (no role-name query). */
public interface ConversationThreadRepository extends JpaRepository<ConversationThread, UUID> {
}
