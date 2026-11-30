package com.cc01cc.p.xihe.cp.config;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Instance browser-tools settings.
 *
 * <pre>
 * GET /api/v1/browser-tools/allowlist  read for every authenticated member
 * PUT /api/v1/browser-tools/allowlist  requires WRITE_INSTANCE_CONTENT
 * </pre>
 *
 * <p>The read face intentionally does not expose secrets; it returns only normalized origins,
 * the effective source, and whether a restart is required (currently false).</p>
 */
@RestController
@RequestMapping("/api/v1/browser-tools/allowlist")
public class BrowserAllowlistController {

    public record AllowlistRequest(List<String> origins) {}

    private final BrowserAllowlistService service;

    public BrowserAllowlistController(BrowserAllowlistService service) {
        this.service = service;
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping
    public ResponseEntity<?> get() {
        try {
            return ResponseEntity.ok(service.current());
        } catch (CpApiException error) {
            return ProblemDetailsHandler.problemResponse(
                    error.getStatus(), error.getCode(), error.getMessage());
        }
    }

    @PreAuthorize("@requesterAuthority.holdsActionAtom('WRITE_INSTANCE_CONTENT')")
    @PutMapping
    public ResponseEntity<?> update(@RequestBody(required = false) AllowlistRequest request) {
        if (request == null) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_BROWSER_ALLOWLIST",
                    "origins is required");
        }
        try {
            return ResponseEntity.ok(service.save(request.origins()));
        } catch (CpApiException error) {
            return ProblemDetailsHandler.problemResponse(
                    error.getStatus(), error.getCode(), error.getMessage());
        } catch (IllegalArgumentException error) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_BROWSER_ORIGIN",
                    error.getMessage());
        }
    }
}
