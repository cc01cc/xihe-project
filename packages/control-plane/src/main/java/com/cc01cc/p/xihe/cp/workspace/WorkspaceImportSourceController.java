package com.cc01cc.p.xihe.cp.workspace;

import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/workspaces")
public class WorkspaceImportSourceController {

    private final WorkspaceImportSourceService importSourceService;

    @Autowired
    public WorkspaceImportSourceController(WorkspaceImportSourceService importSourceService) {
        this.importSourceService = importSourceService;
    }

    /** task-2198 / WUI-028: create one host directory before a workspace exists. */
    @PostMapping("/import-sources")
    @PreAuthorize("@requesterAuthority.holdsActionAtom('WRITE_INSTANCE_CONTENT')")
    @PolicyChecked(atom = "action:WRITE_INSTANCE_CONTENT")
    public ResponseEntity<?> createImportSourceDirectory(@RequestBody Map<String, String> body) {
        String userId = TenantContext.getUserId();
        if (userId == null) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        String path = importSourceService.createDirectory(
                userId, body.get("parentPath"), body.get("name"));
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("path", path));
    }
}
