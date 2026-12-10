package com.cc01cc.p.xihe.cp.files;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.runtime.RuntimeWorkspaceFileClient;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceBackendPolicy;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRange;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Workspace file endpoints always go through the Runtime. CP no longer reads
 * or writes {@code storagePath} directly. The legacy CP-hosted workspace file
 * route has been removed; for non-attachment files, clients should call the
 * Runtime directly with the workspace-scoped bearer token.
 */
@RestController
public class WorkspaceFileController {

    private static final Logger logger = LoggerFactory.getLogger(WorkspaceFileController.class);
    private static final long MAX_UPLOAD_SIZE = RuntimeWorkspaceFileClient.MAX_WORKSPACE_FILE_BYTES;
    /**
     * BL-381 / PLAN-0683: attachment preview budget. A single ranged response is
     * clamped to this many bytes; the {@code Content-Range} total stays the real
     * file length (the budget caps bytes-on-wire, never the reported file size).
     */
    private static final long ATTACHMENT_PREVIEW_BUDGET_BYTES = 8L * 1024 * 1024;
    /**
     * BL-381 / PLAN-0683 audit B1: strict single-range grammar for the {@code bytes} unit.
     *
     * <p>{@link HttpRange#parseRanges(String)} is deliberately permissive — it drops empty
     * list elements (`bytes=0-9,` → one range), accepts a sign (`bytes=+0-9` → {@code 0-9})
     * and concatenates multi-ranges. Any of those silently turning into a 206 is a wire
     * contract violation ({@code verify.md} V1 freezes 400 + {@code Content-Range: bytes
     * *}{@code /total} for malformed/multi-range/non-bytes input), so the header is validated
     * strictly here before the permissive parser runs.</p>
     */
    private static final Pattern SINGLE_BYTES_RANGE =
            Pattern.compile("^(?:bytes=\\d+-\\d*|bytes=-\\d+)$");

    private final ChatAttachmentService chatAttachmentService;
    private final FileStorageService fileStorageService;
    private final WorkspaceService workspaceService;
    private final WorkspaceBackendPolicy backendPolicy;
    private final RuntimeWorkspaceFileClient runtimeFileClient;

    public WorkspaceFileController(
            ChatAttachmentService chatAttachmentService,
            FileStorageService fileStorageService,
            WorkspaceService workspaceService,
            WorkspaceBackendPolicy backendPolicy,
            RuntimeWorkspaceFileClient runtimeFileClient) {
        this.chatAttachmentService = chatAttachmentService;
        this.fileStorageService = fileStorageService;
        this.workspaceService = workspaceService;
        this.backendPolicy = backendPolicy;
        this.runtimeFileClient = runtimeFileClient;
    }

    @GetMapping("/api/v1/files/{fileId:[a-fA-F0-9\\\\-]{36}}")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> serveAttachment(
            @PathVariable String fileId,
            @RequestHeader(value = HttpHeaders.RANGE, required = false) String rangeHeader,
            @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false)
            String ifNoneMatch) {
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        if (userId == null || workspaceId == null) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.FORBIDDEN, "FORBIDDEN", "File access denied");
        }
        try {
            var attachment = chatAttachmentService.findWorkspaceAttachmentForDownload(
                    fileId, userId, workspaceId);
            if (attachment.isEmpty()) {
                return ProblemDetailsHandler.problemResponse(
                        HttpStatus.NOT_FOUND, "FILE_NOT_FOUND", "File not found");
            }
            // Chat attachments live in the CP blob store (XIHE_FILES_BASE_PATH),
            // not in workspace storage; serving them does not cross the Runtime boundary.
            var download = attachment.orElseThrow();
            FileStorageService.FileContent content = download.content();
            String contentType = content.mimeType() != null
                    ? content.mimeType() : "application/octet-stream";
            MediaType mediaType = MediaType.parseMediaType(contentType);
            if (matchesIfNoneMatch(ifNoneMatch, content.sha256())) {
                return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
                        .eTag(content.sha256())
                        .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                        .build();
            }
            if (rangeHeader == null || rangeHeader.isBlank()) {
                return ResponseEntity.ok()
                        .eTag(content.sha256())
                        .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                        .contentType(mediaType)
                        .contentLength(content.sizeBytes())
                        .header(HttpHeaders.CONTENT_DISPOSITION,
                                contentDisposition(content, mediaType))
                        .header("X-Content-Type-Options", "nosniff")
                        .header("Content-Security-Policy", "default-src 'none'; sandbox")
                        .body(new InputStreamResource(fileStorageService.open(content)));
            }
            return serveAttachmentRange(content, mediaType, rangeHeader);
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        } catch (FileStorageException e) {
            return FileStorageProblem.response(e);
        } catch (Exception e) {
            logger.error("Failed to serve attachment fileId={}", fileId, e);
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.INTERNAL_SERVER_ERROR, "FILE_READ_FAILED", "File read failed");
        }
    }

    /**
     * BL-381 / PLAN-0683: single-segment byte ranges with a server-side preview budget.
     *
     * <p>Only the response length is clamped ({@code end = min(end, start + budget - 1)}),
     * never the start offset, and {@code Content-Range} always reports the real file
     * length. Multi-range requests are rejected explicitly: the implicit Spring MVC
     * range handling answers them with 206 + no {@code Content-Range} + a concatenated
     * body (see {@code plans/PLAN-0683-.../evidence/t0.3-cp-range-probe.md}), which is not
     * an acceptable wire contract.</p>
     */
    private ResponseEntity<?> serveAttachmentRange(
            FileStorageService.FileContent content, MediaType mediaType, String rangeHeader)
            throws IOException {
        long total = content.sizeBytes();
        String header = rangeHeader.trim();
        if (!SINGLE_BYTES_RANGE.matcher(header).matches()) {
            // Reject before `HttpRange.parseRanges` can normalize the input into a valid range.
            return rangeProblem(HttpStatus.BAD_REQUEST, "INVALID_RANGE",
                    "Invalid Range header", total);
        }
        List<HttpRange> ranges;
        try {
            ranges = HttpRange.parseRanges(header);
        } catch (IllegalArgumentException e) {
            return rangeProblem(HttpStatus.BAD_REQUEST, "INVALID_RANGE",
                    "Invalid Range header", total);
        }
        if (ranges.size() != 1) {
            // Unreachable after the strict grammar check above; kept so relaxing the pattern
            // can never silently reintroduce concatenated multi-range 206 responses.
            return rangeProblem(HttpStatus.BAD_REQUEST, "INVALID_RANGE",
                    "Multiple ranges are not supported", total);
        }
        HttpRange range = ranges.get(0);
        long start;
        long end;
        try {
            start = range.getRangeStart(total);
            end = range.getRangeEnd(total);
        } catch (IllegalArgumentException e) {
            return rangeProblem(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE,
                    "RANGE_NOT_SATISFIABLE", "Requested range is not satisfiable", total);
        }
        if (start < 0 || start >= total || end < start) {
            return rangeProblem(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE,
                    "RANGE_NOT_SATISFIABLE", "Requested range is not satisfiable", total);
        }
        long clampedEnd = Math.min(end, start + ATTACHMENT_PREVIEW_BUDGET_BYTES - 1);
        byte[] slice = fileStorageService.readRange(
                content, start, Math.toIntExact(clampedEnd - start + 1));
        return ResponseEntity.status(HttpStatus.PARTIAL_CONTENT)
                .eTag(content.sha256())
                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                .header(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + clampedEnd + "/" + total)
                .contentType(mediaType)
                .contentLength(slice.length)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        contentDisposition(content, mediaType))
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", "default-src 'none'; sandbox")
                .body(slice);
    }

    private static ResponseEntity<Map<String, Object>> rangeProblem(
            HttpStatus status, String code, String detail, long total) {
        Map<String, Object> body = ProblemDetailsHandler.problemResponse(status, code, detail).getBody();
        return ResponseEntity.status(status)
                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                .header(HttpHeaders.CONTENT_RANGE, "bytes */" + total)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(body);
    }

    @PostMapping("/api/v1/workspaces/{workspaceId}/files/upload")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:WRITE_WORKSPACE_CONTENT")
    public ResponseEntity<?> uploadFile(
            @PathVariable String workspaceId,
            @RequestParam("file") MultipartFile file) {
        try {
            String userId = TenantContext.getUserId();
            String tenantWorkspaceId = TenantContext.getWorkspaceId();
            if (userId == null || tenantWorkspaceId == null) {
                return ProblemDetailsHandler.workspaceContextRequired();
            }
            if (!workspaceId.equals(tenantWorkspaceId)) {
                return ProblemDetailsHandler.problemResponse(
                        HttpStatus.FORBIDDEN, "FORBIDDEN", "Workspace context mismatch");
            }
            if (!workspaceService.isWorkspaceMember(workspaceId, userId)) {
                return ProblemDetailsHandler.problemResponse(
                        HttpStatus.NOT_FOUND, "WORKSPACE_NOT_FOUND", "Workspace not found");
            }
            // PLAN-0612 M4: an existing docker workspace's file operations fail closed (503)
            // while the backend is frozen; direct_attach workspaces are unaffected.
            Workspace workspace = workspaceService.requireAccessibleWorkspace(workspaceId, userId);
            backendPolicy.requireOperationAllowed(workspace);
            if (file.getSize() > MAX_UPLOAD_SIZE) {
                return ProblemDetailsHandler.problemResponse(
                        HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE",
                        "Workspace file exceeds the 64 MiB file-tool limit");
            }
            String originalName = file.getOriginalFilename();
            if (originalName == null || originalName.isBlank()) {
                return ProblemDetailsHandler.problemResponse(
                        HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Filename is required");
            }
            if (workspace.getDefaultWorkingRootId() == null) {
                return ProblemDetailsHandler.problemResponse(
                        HttpStatus.CONFLICT, "WORKING_ROOT_REQUIRED",
                        "Workspace has no default working root");
            }
            if (!runtimeFileClient.writeBinary(workspaceId,
                    workspace.getDefaultWorkingRootId().toString(), originalName, file.getBytes())) {
                return ProblemDetailsHandler.problemResponse(
                        HttpStatus.BAD_GATEWAY, "RUNTIME_UNAVAILABLE", "Runtime rejected the upload");
            }
            return ResponseEntity.ok(Map.of("path", originalName, "size", file.getSize()));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        } catch (IOException e) {
            logger.error("Upload failed", e);
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.INTERNAL_SERVER_ERROR, "UPLOAD_FAILED", "File upload failed");
        }
    }

    private static String contentDisposition(
            FileStorageService.FileContent content, MediaType mediaType) {
        boolean activeContent = mediaType.getType().equalsIgnoreCase("image")
                && mediaType.getSubtype().toLowerCase(Locale.ROOT).startsWith("svg");
        ContentDisposition.Builder builder = activeContent
                ? ContentDisposition.attachment() : ContentDisposition.inline();
        return builder.filename(content.file().filename(), StandardCharsets.UTF_8)
                .build().toString();
    }

    private static boolean matchesIfNoneMatch(String header, String sha256) {
        if (header == null || header.isBlank()) {
            return false;
        }
        String expected = "\"" + sha256 + "\"";
        for (String candidate : header.split(",")) {
            String value = candidate.trim();
            if ("*".equals(value)) {
                return true;
            }
            if (value.startsWith("W/")) {
                value = value.substring(2).trim();
            }
            if (expected.equals(value)) {
                return true;
            }
        }
        return false;
    }
}
