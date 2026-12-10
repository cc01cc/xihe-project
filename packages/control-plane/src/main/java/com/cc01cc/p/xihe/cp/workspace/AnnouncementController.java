package com.cc01cc.p.xihe.cp.workspace;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.workspace.entity.Announcement;
import com.cc01cc.p.xihe.cp.workspace.service.AnnouncementService;
import com.cc01cc.p.xihe.cp.workspace.service.AnnouncementService.AnnouncementView;
import com.cc01cc.p.xihe.cp.workspace.service.AnnouncementService.RefView;
import com.cc01cc.p.xihe.cp.workspace.service.AnnouncementService.SubscriptionView;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * task-1651: the announcements face. `GET /api/v1/announcements` is the global message-center
 * feed (the page has no workspace context), while publishing is workspace-scoped unless the
 * announcement is instance-visible. `system` is never a human publish target.
 *
 * <p>Authorization lives in {@link AnnouncementService}; the controller only maps the wire
 * request and the authenticated subject. Read responses never reveal an invisible row: the
 * repository answers it as not found.</p>
 */
@RestController
public class AnnouncementController {

    private final AnnouncementService service;

    public AnnouncementController(AnnouncementService service) {
        this.service = service;
    }

    @GetMapping("/api/v1/announcements")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:read")
    public List<AnnouncementView> list(
            @RequestParam(value = "channel", required = false) String channel,
            @RequestParam(value = "limit", required = false) Integer limit) {
        return service.list(actor(), channel, limit);
    }

    @GetMapping("/api/v1/announcements/subscriptions")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:read")
    public List<SubscriptionView> subscriptions() {
        return service.subscriptions(actor());
    }

    @PutMapping("/api/v1/announcements/subscriptions/{channel}")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:write")
    public SubscriptionView updateSubscription(@PathVariable String channel,
                                               @RequestBody SubscriptionRequest request) {
        return service.updateSubscription(actor(), channel, request == null ? null : request.subscription());
    }

    @GetMapping("/api/v1/announcements/{announcementId}")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:read")
    public AnnouncementView get(@PathVariable UUID announcementId) {
        return service.get(actor(), announcementId);
    }

    @PostMapping("/api/v1/announcements/{announcementId}/read")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:write")
    public ResponseEntity<Void> markRead(@PathVariable UUID announcementId) {
        service.markRead(actor(), announcementId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/api/v1/workspaces/{workspaceId}/announcements")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:WRITE_WORKSPACE_CONTENT")
    public ResponseEntity<AnnouncementView> publishWorkspace(
            @PathVariable UUID workspaceId, @RequestBody PublishRequest request) {
        return created(workspaceId, request);
    }

    /**
     * Instance-visible announcements are published without a workspace path. A body workspaceId is
     * allowed only as an optional tag; `private` / `workspace` still require it.
     */
    @PostMapping("/api/v1/announcements")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:WRITE_INSTANCE_CONTENT")
    public ResponseEntity<AnnouncementView> publish(@RequestBody PublishRequest request) {
        if (request == null || !Announcement.VISIBILITY_INSTANCE.equals(request.visibility())) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "WORKSPACE_ENDPOINT_REQUIRED",
                    "Private/workspace announcements must use the workspace-scoped endpoint");
        }
        return created(null, request);
    }

    private ResponseEntity<AnnouncementView> created(UUID workspaceId, PublishRequest request) {
        if (request == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Request body is required");
        }
        List<RefView> refs = request.refs() == null ? List.of() : request.refs().stream()
                .map(ref -> ref == null ? null : new RefView(ref.type(), ref.id()))
                .toList();
        AnnouncementView view = service.publish(actor(), Announcement.AUTHOR_HUMAN, workspaceId,
                request.channel(), request.title(), request.body(), request.visibility(),
                request.notifyMode(), request.mentions(), refs);
        return ResponseEntity.status(HttpStatus.CREATED).body(view);
    }

    private static UUID actor() {
        String userId = TenantContext.getUserId();
        if (userId == null || userId.isBlank()) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED",
                    "Authentication required");
        }
        try {
            return UUID.fromString(userId);
        } catch (IllegalArgumentException failure) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED",
                    "Authentication required");
        }
    }

    public record PublishRequest(UUID workspaceId, String channel, String title, String body,
                                 String visibility,
                                 @JsonProperty("notify") String notifyMode, List<String> mentions,
                                 List<RefRequest> refs) {
    }

    public record RefRequest(String type, String id) {
    }

    public record SubscriptionRequest(String subscription) {
    }
}
