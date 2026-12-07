package com.cc01cc.p.xihe.cp.agent.model;

import java.util.UUID;

/** task-1914: derive a template from one Agent. Only configuration fields are copied. */
public record AgentSaveAsTemplateRequest(String name, String description, String scope, UUID scopeId) {
}
