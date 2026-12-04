package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class McpBudgetInstancePayloadTest {

    @Test
    void maxTokensIsRejectedWithReadableCode() {
        McpBudgetCapController.CapRequest request = new McpBudgetCapController.CapRequest(
                "instance", null, "playwright", 10L, 1L, 100L, 80, null, 3, 8);
        CpApiException error = assertThrows(CpApiException.class,
                () -> McpBudgetCapService.validateInstanceRequest(request));
        assertEquals("MCP_BUDGET_TOKENS_UNSUPPORTED", error.getCode());
        assertEquals("MCP tool calls expose no token usage", prefix(error.getMessage()));
    }

    @Test
    void instanceScopeIdMustBeOmittedAndDepthMustStayPositive() {
        McpBudgetCapController.CapRequest withScope = new McpBudgetCapController.CapRequest(
                "instance", java.util.UUID.randomUUID(), "playwright", 10L, null, 100L,
                80, "month", 3, 8);
        assertEquals("INVALID_REQUEST",
                assertThrows(CpApiException.class,
                        () -> McpBudgetCapService.validateInstanceRequest(withScope)).getCode());
        McpBudgetCapController.CapRequest zeroDepth = new McpBudgetCapController.CapRequest(
                "instance", null, "playwright", 10L, null, 100L, 80, "month", 0, 8);
        assertEquals("INVALID_REQUEST",
                assertThrows(CpApiException.class,
                        () -> McpBudgetCapService.validateInstanceRequest(zeroDepth)).getCode());
    }

    @Test
    void runLayerIsReadOnlyAndNeverGetsACapWriter() {
        McpBudgetCapController.CapRequest run = new McpBudgetCapController.CapRequest(
                "run", java.util.UUID.randomUUID(), "playwright", 5L, null, 50L,
                80, null, null, null);
        assertEquals("MCP_BUDGET_RUN_LAYER_READ_ONLY",
                assertThrows(CpApiException.class,
                        () -> McpBudgetCapService.validateWriteScope(run)).getCode());
    }

    @Test
    void parentCeilingAcceptsATighteningChildAndRejectsAWideningOne() {
        McpBudgetCapResolver resolver = org.mockito.Mockito.mock(McpBudgetCapResolver.class);
        org.mockito.Mockito.when(resolver.instanceLimit("srv"))
                .thenReturn(new McpBudgetTypes.InstanceLimit("srv", "month", 10L, 1_000L,
                        80, 3, 8));
        McpBudgetCapService service = new McpBudgetCapService(null, null, null, null,
                null, null, resolver);
        service.requireParentCeiling("workspace", java.util.UUID.randomUUID(),
                java.util.UUID.randomUUID(), "srv", 10L, 999L);
        CpApiException over = assertThrows(CpApiException.class,
                () -> service.requireParentCeiling("workspace", java.util.UUID.randomUUID(),
                        java.util.UUID.randomUUID(), "srv", 11L, null));
        assertEquals("MCP_BUDGET_CAP_ABOVE_PARENT", over.getCode());
        assertEquals(org.springframework.http.HttpStatus.CONFLICT, over.getStatus());
    }

    private static String prefix(String detail) {
        return detail.substring(0, "MCP tool calls expose no token usage".length());
    }
}
