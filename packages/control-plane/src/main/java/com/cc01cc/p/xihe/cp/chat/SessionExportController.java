package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/sessions")
public class SessionExportController {
    private static final Logger logger = LoggerFactory.getLogger(SessionExportController.class);
    private static final int EXPORT_CHUNK_BYTES = 32 * 1024;
    private final SessionService sessionService;
    private final BranchPathService branchPathService;
    private final SessionExportStreamRenderer streamRenderer;
    public SessionExportController(SessionService sessionService,
                                   BranchPathService branchPathService,
                                   SessionExportStreamRenderer streamRenderer) {
        this.sessionService = sessionService;
        this.branchPathService = branchPathService;
        this.streamRenderer = streamRenderer;
    }
    @PreAuthorize("isAuthenticated()")
    @GetMapping("/{sessionId}/export")
    public StreamingResponseBody export(@PathVariable String sessionId,
                                        @RequestParam(value = "branchId", required = false) String branchId,
                                        HttpServletResponse response) {
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        if (userId == null || workspaceId == null) {
            throw CpApiException.workspaceContextRequired();
        }
        if (!isUuid(sessionId)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "sessionId must be a UUID");
        }
        try {
            sessionService.requireCurrent(sessionId, userId, workspaceId);
        } catch (CpApiException e) {
            throw e;
        }
        if (branchId == null || branchId.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "branchId is required");
        }
        String canonicalBranchId;
        try {
            canonicalBranchId = UUID.fromString(branchId).toString();
        } catch (IllegalArgumentException invalidBranchId) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "branchId must be a UUID");
        }
        BranchPathService.BranchVisibility visibility;
        String rootBranchId;
        try {
            visibility = branchPathService.resolveVisibility(sessionId, canonicalBranchId);
            rootBranchId = branchPathService.resolvePath(sessionId, canonicalBranchId);
        } catch (CpApiException e) {
            throw e;
        }
        SessionExportService.ExportResult result = streamRenderer.render(sessionId, workspaceId,
                rootBranchId, visibility);
        logger.info("[LIFECYCLE] service=cp event=session_export sessionId={} messages={} messagesTruncated={} contentTruncated={}",
                sessionId, result.messages(), result.messagesTruncated(), result.contentTruncated());
        byte[] payload = result.markdown().getBytes(StandardCharsets.UTF_8);
        response.setStatus(HttpStatus.OK.value());
        response.setContentType("text/markdown;charset=UTF-8");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition.attachment()
                        .filename("session-" + sessionId + ".md", StandardCharsets.UTF_8)
                        .build()
                        .toString());
        return output -> writeExport(output, payload, sessionId);
    }
    private void writeExport(OutputStream output, byte[] payload, String sessionId) throws IOException {
        int written = 0;
        try {
            while (written < payload.length) {
                int length = Math.min(EXPORT_CHUNK_BYTES, payload.length - written);
                output.write(payload, written, length);
                written += length;
                output.flush();
            }
        } catch (IOException disconnected) {
            logger.warn("[LIFECYCLE] service=cp event=session_export_client_disconnected sessionId={} "
                    + "writtenBytes={} totalBytes={}", sessionId, written, payload.length);
            throw disconnected;
        }
    }
    private static boolean isUuid(String value) {
        try {
            UUID.fromString(value);
            return true;
        } catch (IllegalArgumentException invalidUuid) {
            return false;
        }
    }
}
