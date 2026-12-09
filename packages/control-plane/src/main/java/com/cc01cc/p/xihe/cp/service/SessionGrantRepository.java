package com.cc01cc.p.xihe.cp.service;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface SessionGrantRepository extends JpaRepository<SessionGrantRow, UUID> {
}
