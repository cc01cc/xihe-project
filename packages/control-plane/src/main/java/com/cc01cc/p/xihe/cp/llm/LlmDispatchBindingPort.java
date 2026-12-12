package com.cc01cc.p.xihe.cp.llm;

import com.cc01cc.p.xihe.cp.proxy.ProxySelection;
import java.util.Map;

public interface LlmDispatchBindingPort {
    Binding resolveRun(LlmDispatchRequest request, LlmRunSnapshot run,
                       String expectedOperation);
    LeaseBinding resolveLease(LlmDispatchRequest request, String expectedOperation, LlmRunSnapshot run);
    record Binding(
            String providerConnectionId,
            String providerId,
            String baseUrl,
            long connectionRevision,
            String apiTypeId,
            int apiTypeVersion,
            Map<String, Object> definition,
            String apiKey,
            String userId,
            String workspaceId,
            String sessionId,
            Map<String, String> transportHeaders,
            ProxySelection proxySelection) {
        public Binding {
            transportHeaders = transportHeaders == null ? Map.of() : Map.copyOf(transportHeaders);
            proxySelection = proxySelection == null ? ProxySelection.systemValue() : proxySelection;
        }
        public Binding(
                String providerConnectionId,
                String providerId,
                String baseUrl,
                long connectionRevision,
                String apiTypeId,
                int apiTypeVersion,
                Map<String, Object> definition,
                String apiKey,
                String userId,
                String workspaceId,
                String sessionId,
                Map<String, String> transportHeaders) {
            this(providerConnectionId, providerId, baseUrl, connectionRevision, apiTypeId,
                    apiTypeVersion, definition, apiKey, userId, workspaceId, sessionId,
                    transportHeaders, ProxySelection.systemValue());
        }
        public Binding(
                String providerConnectionId,
                String providerId,
                String baseUrl,
                long connectionRevision,
                String apiTypeId,
                int apiTypeVersion,
                Map<String, Object> definition,
                String apiKey,
                String userId,
                String workspaceId,
                String sessionId) {
            this(providerConnectionId, providerId, baseUrl, connectionRevision, apiTypeId,
                    apiTypeVersion, definition, apiKey, userId, workspaceId, sessionId, Map.of(),
                    ProxySelection.systemValue());
        }
    }
    record LeaseBinding(
            Binding binding,
            String apiTypeId,
            int apiTypeVersion) {
    }
}
