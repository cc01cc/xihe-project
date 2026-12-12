package com.cc01cc.p.xihe.cp.instance;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.policy.PresetGovernanceService;
import com.cc01cc.p.xihe.cp.policy.PresetGovernanceViews;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/presets/governance")
public class PresetGovernanceController {
    private final PresetGovernanceService governanceService;
    public PresetGovernanceController(PresetGovernanceService governanceService) {
        this.governanceService = governanceService;
    }
    @GetMapping("/compare")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:MANAGE_ROLES")
    public ResponseEntity<?> compare(@RequestParam("subjectType") String subjectType,
                                     @RequestParam("subjectId") String subjectId,
                                     @RequestParam(value = "presetId", required = false)
                                     String presetId) {
        try {
            governanceService.requireReadAuthority();
            String type = governanceService.normalizeSubjectType(subjectType);
            UUID id = governanceService.parseSubjectId(subjectId);
            UUID preset = presetId == null ? null : governanceService.parseSubjectId(presetId);
            governanceService.requireKnownSubject(type, id);
            return ResponseEntity.ok(governanceService.compare(type, id, preset));
        } catch (CpApiException e) {
            return problem(e);
        }
    }
    @PostMapping("/realign")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:MANAGE_ROLES")
    public ResponseEntity<?> realign(@RequestBody(required = false) Map<String, Object> body) {
        String subjectType = body == null ? null : asString(body, "subjectType");
        String subjectId = body == null ? null : asString(body, "subjectId");
        try {
            governanceService.requireReadAuthority();
            String type = governanceService.normalizeSubjectType(subjectType);
            UUID id = governanceService.parseSubjectId(subjectId);
            governanceService.requireRealignAuthority(type, id);
            governanceService.requireKnownSubject(type, id);
            UUID actorUserId = parseActor(TenantContext.getUserId());
            PresetGovernanceViews.RealignView result = governanceService.realign(
                    type, id, actorUserId, TenantContext.getWorkspaceId());
            return ResponseEntity.ok(result);
        } catch (CpApiException e) {
            return problem(e);
        }
    }
    private static UUID parseActor(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
    private static ResponseEntity<?> problem(CpApiException e) {
        return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
    }
    private static String asString(Map<String, Object> body, String key) {
        Object value = body == null ? null : body.get(key);
        return value == null ? null : String.valueOf(value);
    }
}
