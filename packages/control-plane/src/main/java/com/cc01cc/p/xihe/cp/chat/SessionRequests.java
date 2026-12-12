package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.context.service.ContextTemplateService;
import org.springframework.http.HttpStatus;

public final class SessionRequests {
    private SessionRequests() {
    }
    public record CreateSessionRequest(String title, String modelProvider, String modelName,
                                       String providerConnectionId, String agentPrincipalId,
                                       String workspaceId, String contextTemplateLayer,
                                       String contextTemplateId, Integer contextTemplateVersion,
                                       String workingRootId) {}
    public static SessionCreationService.Params paramsFrom(CreateSessionRequest request) {
        if (request == null) {
            return new SessionCreationService.Params(null, null, null, null, null, null, null);
        }
        return new SessionCreationService.Params(request.title(), request.modelProvider(), request.modelName(),
                request.providerConnectionId(), request.agentPrincipalId(), templateSelection(request),
                request.workingRootId());
    }
    private static ContextTemplateService.TemplateSelection templateSelection(CreateSessionRequest request) {
        if (request == null) {
            return null;
        }
        boolean any = request.contextTemplateLayer() != null || request.contextTemplateId() != null
                || request.contextTemplateVersion() != null;
        if (!any) {
            return null;
        }
        if (request.contextTemplateLayer() == null || request.contextTemplateId() == null
                || request.contextTemplateVersion() == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "contextTemplateLayer, contextTemplateId and contextTemplateVersion must be provided together");
        }
        return new ContextTemplateService.TemplateSelection(request.contextTemplateLayer(),
                request.contextTemplateId(), request.contextTemplateVersion());
    }
}
