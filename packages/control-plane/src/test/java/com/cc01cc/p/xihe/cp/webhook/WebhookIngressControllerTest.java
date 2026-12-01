package com.cc01cc.p.xihe.cp.webhook;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class WebhookIngressControllerTest {

    private static final UUID ENDPOINT = UUID.randomUUID();

    private WebhookIngressService ingress;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        ingress = mock(WebhookIngressService.class);
        mockMvc = MockMvcBuilders
                .standaloneSetup(new WebhookIngressController(ingress, 128 * 1024))
                .setControllerAdvice(new ProblemDetailsHandler(5000))
                .build();
    }

    @Test
    void acceptedRequestReturns202WithTheDurableEventId() throws Exception {
        UUID eventId = UUID.randomUUID();
        when(ingress.accept(any(), anyString(), anyString(), anyString(), anyString(), any(),
                any())).thenReturn(new WebhookIngressService.IngressResult(
                eventId, ENDPOINT, false));

        mockMvc.perform(post("/api/v1/webhooks/" + ENDPOINT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-XH-Webhook-Timestamp", "1764547200")
                        .header("X-XH-Webhook-Nonce", "n-1")
                        .header("X-XH-Webhook-Event-Id", "evt-1")
                        .header("X-XH-Webhook-Signature", "00")
                        .content("{}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.eventId").value(eventId.toString()))
                .andExpect(jsonPath("$.duplicate").value(false))
                .andExpect(jsonPath("$.endpointId").value(ENDPOINT.toString()));
    }

    @Test
    void bodyAbove128KiBIsRefusedBeforeTheService() throws Exception {
        mockMvc.perform(post("/api/v1/webhooks/" + ENDPOINT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(new String(new byte[128 * 1024 + 1],
                                java.nio.charset.StandardCharsets.UTF_8)))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.code").value("WEBHOOK_BODY_TOO_LARGE"));
        verify(ingress, never()).accept(any(), anyString(), anyString(), anyString(),
                anyString(), any(), any());
    }

    @Test
    void signatureFailureKeepsTheUnauthorizedProblemShape() throws Exception {
        when(ingress.accept(any(), (String) isNull(), (String) isNull(), (String) isNull(),
                (String) isNull(), any(), any())).thenThrow(new CpApiException(
                HttpStatus.UNAUTHORIZED,
                "WEBHOOK_SIGNATURE_INVALID", "Webhook signature is invalid"));

        mockMvc.perform(post("/api/v1/webhooks/" + ENDPOINT))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("WEBHOOK_SIGNATURE_INVALID"))
                .andExpect(header().exists("X-Request-Id"));
    }

    @Test
    void unknownEndpointIs404RatherThanInvalidUuid() throws Exception {
        mockMvc.perform(post("/api/v1/webhooks/not-a-uuid"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("WEBHOOK_ENDPOINT_NOT_FOUND"));
    }
}
