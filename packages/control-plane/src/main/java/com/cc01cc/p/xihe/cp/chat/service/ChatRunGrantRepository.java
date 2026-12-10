package com.cc01cc.p.xihe.cp.chat.service;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface ChatRunGrantRepository extends JpaRepository<ChatRunGrantRow, UUID> {
}
