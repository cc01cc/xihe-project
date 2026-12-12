package com.cc01cc.p.xihe.cp.chat;

import java.util.List;
import java.util.Map;

public record FollowUpCreateRequest(
        String content,
        List<String> attachments,
        String branchId,
        Map<String, Integer> toolTimeouts,
        String provider,
        String model) {
}
