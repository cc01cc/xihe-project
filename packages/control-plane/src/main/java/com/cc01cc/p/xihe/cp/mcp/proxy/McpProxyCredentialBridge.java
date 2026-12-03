package com.cc01cc.p.xihe.cp.mcp.proxy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.credentials.CredentialTokenSubstitutionService;
import com.cc01cc.p.xihe.cp.mcp.McpProxyController.AccessContext;
import com.cc01cc.p.xihe.cp.mcp.RequestRewriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;

/** Keeps the tokenized request and the substituted dispatch body at one explicit boundary. */
final class McpProxyCredentialBridge {

    private static final Logger logger = LoggerFactory.getLogger(McpProxyCredentialBridge.class);

    private McpProxyCredentialBridge() {
    }

    static DispatchPayload prepare(CredentialTokenSubstitutionService service,
            RequestRewriter rewriter, McpProxySupport support, String toolName,
            String policyToolName, String serverId, String body, String rewritten,
            HttpHeaders headers, String sessionId, AccessContext access,
            String runId, String responderPrincipalId) {
        if (service == null || McpProxyConstants.CP_MCP_SERVER_ID.equals(serverId)
                || !access.internalService() || runId == null || runId.isBlank()
                || responderPrincipalId == null || responderPrincipalId.isBlank()) {
            return new DispatchPayload(body, rewritten);
        }
        try {
            CredentialTokenSubstitutionService.Result result = service.substitute(
                    toolName, body, new CredentialTokenSubstitutionService.Context(
                            access.userId(), runId, responderPrincipalId,
                            access.applicationSessionId(), access.workspaceId(),
                            support.canonicalToolCallId(headers, body)));
            if (!result.changed()) {
                return new DispatchPayload(body, rewritten);
            }
            return new DispatchPayload(result.body(),
                    rewriter.rewrite(policyToolName, result.body(), sessionId));
        } catch (CpApiException e) {
            logger.warn("[CREDENTIAL] event=token_substitution_denied tool={} runId={} code={}",
                    toolName, runId, e.getCode());
            throw e;
        } catch (RuntimeException e) {
            logger.warn("[CREDENTIAL] event=token_substitution_unavailable tool={} runId={} "
                    + "failureType={}", toolName, runId, e.getClass().getSimpleName());
            throw new CpApiException(HttpStatus.SERVICE_UNAVAILABLE,
                    "CREDENTIAL_SUBSTITUTION_UNAVAILABLE",
                    "Credential substitution failed closed");
        }
    }

    record DispatchPayload(String body, String rewritten) {
    }
}
