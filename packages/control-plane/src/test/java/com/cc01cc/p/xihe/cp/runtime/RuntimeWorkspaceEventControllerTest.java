package com.cc01cc.p.xihe.cp.runtime;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.event.WorkspaceEvent;
import com.cc01cc.p.xihe.cp.event.WorkspaceEventManager;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RuntimeWorkspaceEventControllerTest {

    @Test
    void acceptsRuntimeEventAfterActiveWorkspaceCheck() {
        WorkspaceService workspaceService = Mockito.mock(WorkspaceService.class);
        WorkspaceEventManager eventManager = Mockito.mock(WorkspaceEventManager.class);
        RuntimeWorkspaceEventIngressService ingress =
                Mockito.mock(RuntimeWorkspaceEventIngressService.class);
        RuntimeWorkspaceEventController controller =
                new RuntimeWorkspaceEventController(workspaceService, eventManager, ingress);
        String sourceEventId = UUID.randomUUID().toString();
        UUID eventFactId = UUID.randomUUID();
        RuntimeWorkspaceEventController.PublishWorkspaceEventRequest request =
                new RuntimeWorkspaceEventController.PublishWorkspaceEventRequest(
                        "file_changed", "src/main.ts", "modified", "runtime", null, null,
                        null, sourceEventId);
        when(ingress.registerFileChanged(eq("ws-1"), any())).thenReturn(eventFactId);
        when(eventManager.publish("ws-1", null, "file_changed", "src/main.ts", "modified", "runtime",
                null, null))
                .thenReturn(new WorkspaceEvent("ws-1", "ws-1", 7L, "file_changed", "src/main.ts",
                        "modified", "runtime", null, null));

        ResponseEntity<?> response = controller.publish("ws-1", request);

        verify(workspaceService).requireActiveWorkspace("ws-1");
        verify(ingress).registerFileChanged(
                eq("ws-1"),
                eq(new RuntimeWorkspaceEventIngressService.FileEvent(
                        sourceEventId, null, "src/main.ts", "modified")));
        verify(eventManager).publish(eq("ws-1"), isNull(), eq("file_changed"), eq("src/main.ts"),
                eq("modified"), eq("runtime"), isNull(), isNull());
        assertEquals(202, response.getStatusCode().value());
        Map<?, ?> body = (Map<?, ?>) response.getBody();
        assertTrue((Boolean) body.get("accepted"));
        assertEquals(7L, body.get("sequence"));
        assertEquals(eventFactId.toString(), body.get("eventId"));
    }

    /**
     * PLAN-0639 M7 (VM14): the Runtime attributes a host event to the deepest
     * declared root and sends that root on the wire; dropping it here (the pre-M7
     * shape) made every multi-root file event arrive labelled with the workspace id.
     */
    @Test
    void forwardsTheRuntimeRootAttribution() {
        WorkspaceService workspaceService = Mockito.mock(WorkspaceService.class);
        WorkspaceEventManager eventManager = Mockito.mock(WorkspaceEventManager.class);
        RuntimeWorkspaceEventIngressService ingress =
                Mockito.mock(RuntimeWorkspaceEventIngressService.class);
        RuntimeWorkspaceEventController controller =
                new RuntimeWorkspaceEventController(workspaceService, eventManager, ingress);
        RuntimeWorkspaceEventController.PublishWorkspaceEventRequest request =
                new RuntimeWorkspaceEventController.PublishWorkspaceEventRequest(
                        "file_changed", "notes/a.md", "modified", "runtime", null, null,
                        "root-b", UUID.randomUUID().toString());
        when(ingress.registerFileChanged(eq("ws-1"), any())).thenReturn(UUID.randomUUID());
        when(eventManager.publish("ws-1", "root-b", "file_changed", "notes/a.md", "modified",
                "runtime", null, null))
                .thenReturn(new WorkspaceEvent("ws-1", "root-b", 9L, "file_changed", "notes/a.md",
                        "modified", "runtime", null, null));

        controller.publish("ws-1", request);

        verify(eventManager).publish(eq("ws-1"), eq("root-b"), eq("file_changed"), eq("notes/a.md"),
                eq("modified"), eq("runtime"), isNull(), isNull());
    }

    @Test
    void snapshotRequiredNeverRegistersAFileEventFact() {
        WorkspaceService workspaceService = Mockito.mock(WorkspaceService.class);
        WorkspaceEventManager eventManager = Mockito.mock(WorkspaceEventManager.class);
        RuntimeWorkspaceEventIngressService ingress =
                Mockito.mock(RuntimeWorkspaceEventIngressService.class);
        RuntimeWorkspaceEventController controller =
                new RuntimeWorkspaceEventController(workspaceService, eventManager, ingress);
        RuntimeWorkspaceEventController.PublishWorkspaceEventRequest request =
                new RuntimeWorkspaceEventController.PublishWorkspaceEventRequest(
                        "snapshot_required", null, null, "runtime", "overflow", null,
                        null, null);
        when(eventManager.publish(
                "ws-1", null, "snapshot_required", null, null, "runtime", "overflow", null))
                .thenReturn(new WorkspaceEvent(
                        "ws-1", "ws-1", 11L, "snapshot_required", null, null,
                        "runtime", "overflow", null));

        ResponseEntity<?> response = controller.publish("ws-1", request);

        verify(ingress, never()).registerFileChanged(any(), any());
        assertEquals(202, response.getStatusCode().value());
        Map<?, ?> body = (Map<?, ?>) response.getBody();
        assertTrue((Boolean) body.get("accepted"));
        assertFalse(body.containsKey("eventId"));
    }

    @Test
    void sseFailureHappensAfterTheDurableIngressCall() {
        WorkspaceService workspaceService = Mockito.mock(WorkspaceService.class);
        WorkspaceEventManager eventManager = Mockito.mock(WorkspaceEventManager.class);
        RuntimeWorkspaceEventIngressService ingress =
                Mockito.mock(RuntimeWorkspaceEventIngressService.class);
        RuntimeWorkspaceEventController controller =
                new RuntimeWorkspaceEventController(workspaceService, eventManager, ingress);
        RuntimeWorkspaceEventController.PublishWorkspaceEventRequest request =
                new RuntimeWorkspaceEventController.PublishWorkspaceEventRequest(
                        "file_changed", "src/a.ts", "modified", "runtime", null, null,
                        null, UUID.randomUUID().toString());
        when(ingress.registerFileChanged(eq("ws-1"), any())).thenReturn(UUID.randomUUID());
        when(eventManager.publish(
                "ws-1", null, "file_changed", "src/a.ts", "modified", "runtime", null, null))
                .thenThrow(new CpApiException(
                        HttpStatus.SERVICE_UNAVAILABLE, "SSE_UNAVAILABLE", "SSE is down"));

        assertThrows(CpApiException.class, () -> controller.publish("ws-1", request));

        InOrder order = inOrder(ingress, eventManager);
        order.verify(ingress).registerFileChanged(eq("ws-1"), any());
        order.verify(eventManager).publish(
                "ws-1", null, "file_changed", "src/a.ts", "modified", "runtime", null, null);
    }
}
