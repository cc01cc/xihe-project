package com.cc01cc.p.xihe.cp.webhook;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.trigger.TriggerDeliveryStore;
import com.cc01cc.p.xihe.cp.trigger.TriggerRecords;
import com.cc01cc.p.xihe.cp.trigger.TriggerSubscriptionService;
import com.cc01cc.p.xihe.cp.trigger.TriggerTypes;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Endpoint lifecycle on the existing automation subscription face.
 *
 * <p>Creating an endpoint also creates its subscription in the caller's transaction. The
 * subscription is constrained to {@code webhook.received} and the three delivery-safe actions;
 * {@code wake_agent}/{@code advise} are refused here as well as by the venue's CHECK.</p>
 */
@Service
public class WebhookEndpointService {

    private final TriggerSubscriptionService subscriptions;
    private final TriggerDeliveryStore deliveries;
    private final WebhookEndpointRepository endpoints;
    private final WebhookCrypto crypto;
    private final RequesterAuthority authority;
    private final AuditLogger audit;

    public WebhookEndpointService(TriggerSubscriptionService subscriptions,
                                  TriggerDeliveryStore deliveries,
                                  WebhookEndpointRepository endpoints,
                                  WebhookCrypto crypto,
                                  RequesterAuthority authority,
                                  AuditLogger audit) {
        this.subscriptions = subscriptions;
        this.deliveries = deliveries;
        this.endpoints = endpoints;
        this.crypto = crypto;
        this.authority = authority;
        this.audit = audit;
    }

    public record EndpointView(
            UUID id,
            UUID subscriptionId,
            UUID workspaceId,
            boolean enabled) {
    }

    public record CreatedEndpointView(EndpointView endpoint, String secret) {
    }

    @Transactional
    public CreatedEndpointView create(UUID workspaceId, UUID callerId,
                                      TriggerTypes.ActionKind actionKind,
                                      ObjectNode actionSpec) {
        requireManage(workspaceId, callerId);
        if (actionKind == null || actionKind == TriggerTypes.ActionKind.ADVISE
                || actionKind == TriggerTypes.ActionKind.WAKE_AGENT) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "webhook.received allows notify_human, start_agent_run and start_workspace_job");
        }
        TriggerRecords.Subscription subscription = subscriptions.create(
                workspaceId, "user", callerId, TriggerTypes.EventType.WEBHOOK_RECEIVED,
                (ObjectNode) JsonNodeFactory.instance.objectNode(),
                TriggerTypes.HandlerKind.AUTOMATION, actionKind, actionSpec,
                "user", callerId);
        UUID endpointId = UUID.randomUUID();
        String secret = crypto.newSecret();
        endpoints.insert(endpointId, subscription.id(),
                crypto.encrypt(endpointId.toString(), secret), crypto.keyVersion(), callerId);
        audit.recordDurableChange(callerId.toString(), workspaceId.toString(),
                "webhook_endpoint_created", "webhook_endpoint", endpointId.toString(),
                "subscriptionId=" + subscription.id());
        return new CreatedEndpointView(
                new EndpointView(endpointId, subscription.id(), workspaceId, true), secret);
    }

    @Transactional
    public EndpointView disable(UUID workspaceId, UUID endpointId, UUID callerId) {
        requireManage(workspaceId, callerId);
        WebhookRecords.Endpoint endpoint = endpoints.findEnabled(endpointId)
                .filter(row -> workspaceId.equals(row.workspaceId()))
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "WEBHOOK_ENDPOINT_NOT_FOUND", "Webhook endpoint not found"));
        if (endpoints.setEnabled(endpointId, false) != 1) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "WEBHOOK_ENDPOINT_NOT_FOUND",
                    "Webhook endpoint not found");
        }
        deliveries.cancelPendingForSubscription(endpoint.subscriptionId(), "endpoint_disabled");
        audit.recordDurableChange(callerId.toString(), workspaceId.toString(),
                "webhook_endpoint_disabled", "webhook_endpoint", endpointId.toString(),
                "subscriptionId=" + endpoint.subscriptionId());
        return new EndpointView(endpointId, endpoint.subscriptionId(), workspaceId, false);
    }

    private void requireManage(UUID workspaceId, UUID callerId) {
        if (authority == null || !authority.holdsActionAtom(
                callerId, ToolFaceRegistry.ACTION_AUTOMATION_MANAGE, workspaceId)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "AUTOMATION_MANAGE is required to manage webhook endpoints");
        }
    }
}
