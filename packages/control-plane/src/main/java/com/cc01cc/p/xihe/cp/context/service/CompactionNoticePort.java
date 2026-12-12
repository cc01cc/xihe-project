package com.cc01cc.p.xihe.cp.context.service;

public interface CompactionNoticePort {
    void sendCompactionNotice(String sessionId, String state, String reason);
}
