package com.cc01cc.p.xihe.cp.agent.model;

import java.util.List;
import java.util.UUID;

public record AgentCloneRequest(String name, String mode, List<UUID> presetIds) {
    public static final String MODE_RUNTIME = "runtime";
    public static final String MODE_TEMPLATE = "template";
}
