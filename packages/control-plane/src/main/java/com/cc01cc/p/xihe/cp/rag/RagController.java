package com.cc01cc.p.xihe.cp.rag;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;

/**
 * Public RAG surface. The old Agent proxy is intentionally retired: all
 * document/vector state lives in CP, and the Agent is only an embedding
 * provider behind {@link RagEmbeddingClient}.
 */
@RestController
@RequestMapping("/api/v1/rag")
public class RagController {

    private final RagDataService data;

    public RagController(RagDataService data) {
        this.data = data;
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/stats")
    public ResponseEntity<Map<String, Object>> stats() {
        return ResponseEntity.ok(data.stats(currentUserId(), currentWorkspaceId()));
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping(value = "/ingest", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> ingest(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "chunkSize", required = false) Integer chunkSize,
            @RequestParam(value = "chunkOverlap", required = false) Integer chunkOverlap) {
        if (file == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "file is required");
        }
        try {
            return ResponseEntity.ok(data.ingest(
                    currentUserId(),
                    currentWorkspaceId(),
                    file.getOriginalFilename(),
                    file.getBytes(),
                    chunkSize,
                    chunkOverlap));
        } catch (IOException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Uploaded file could not be read", e);
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/search")
    public ResponseEntity<Map<String, Object>> search(@RequestBody RagDataService.SearchRequest request) {
        return ResponseEntity.ok(data.search(currentUserId(), currentWorkspaceId(), request));
    }

    @PreAuthorize("isAuthenticated()")
    @DeleteMapping("/documents/{docId}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable String docId) {
        return ResponseEntity.ok(data.delete(currentUserId(), currentWorkspaceId(), docId));
    }

    private UUID currentUserId() {
        String value = TenantContext.getUserId();
        if (value == null || value.isBlank()) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "Authentication is required");
        }
        return UUID.fromString(value);
    }

    private UUID currentWorkspaceId() {
        String value = TenantContext.getWorkspaceId();
        return value == null || value.isBlank() ? null : UUID.fromString(value);
    }
}
