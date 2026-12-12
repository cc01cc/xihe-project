package com.cc01cc.p.xihe.cp.audit;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import java.util.UUID;

@RestController
@RequestMapping("/internal/v1/audit/entries")
public class InternalAuditController {
    private static final Logger logger = LoggerFactory.getLogger(InternalAuditController.class);
    private final AuditReadService auditReadService;
    public InternalAuditController(AuditReadService auditReadService) {
        this.auditReadService = auditReadService;
    }
    @GetMapping("/{type}/{id}")
    public ResponseEntity<?> detail(@PathVariable String type, @PathVariable String id) {
        try {
            AuditReadService.AuditDetail detail =
                    auditReadService.detail(type, entryId(id), null);
            return ResponseEntity.ok(AuditViews.envelope(detail));
        } catch (CpApiException e) {
            logger.warn("Internal audit detail rejected: type={} code={}", type, e.getCode());
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        } catch (IllegalArgumentException e) {
            logger.warn("Internal audit detail rejected: malformed entry id");
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "id must be a UUID");
        }
    }
    private static UUID entryId(String id) {
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "id must be a UUID");
        }
    }
}
