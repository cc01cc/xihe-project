package com.cc01cc.p.xihe.cp.agent.model;

import java.util.UUID;

public record AgentSaveAsTemplateRequest(String name, String description, String scope, UUID scopeId) {
}
