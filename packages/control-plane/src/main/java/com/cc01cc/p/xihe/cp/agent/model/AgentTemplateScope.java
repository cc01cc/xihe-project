package com.cc01cc.p.xihe.cp.agent.model;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;

import java.util.UUID;

/**
 * task-1914: the four scopes a template row can live in. The name is the config layer name so the
 * migration and the read path use one vocabulary; no fifth "effective" scope exists.
 */
public record AgentTemplateScope(String name, UUID id) {

    public static final String INSTANCE = "instance";
    public static final String WORKSPACE_DEFAULT = "workspace-default";
    public static final String USER = "user";
    public static final String WORKSPACE = "workspace";

    public static AgentTemplateScope instance() {
        return new AgentTemplateScope(INSTANCE, null);
    }

    public static AgentTemplateScope workspaceDefault() {
        return new AgentTemplateScope(WORKSPACE_DEFAULT, null);
    }

    public static AgentTemplateScope user(UUID userId) {
        return new AgentTemplateScope(USER, userId);
    }

    public static AgentTemplateScope workspace(UUID workspaceId) {
        return new AgentTemplateScope(WORKSPACE, workspaceId);
    }

    public static AgentTemplateScope parse(String name, UUID id) {
        if (name == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "scope is required");
        }
        return switch (name) {
            case INSTANCE, WORKSPACE_DEFAULT -> {
                if (id != null) {
                    throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                            name + " templates are deployment-wide and take no scope id");
                }
                yield new AgentTemplateScope(name, null);
            }
            case USER, WORKSPACE -> {
                if (id == null) {
                    throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                            name + " templates require a scope id");
                }
                yield new AgentTemplateScope(name, id);
            }
            default -> throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "scope must be one of instance, workspace-default, user, workspace");
        };
    }
}
