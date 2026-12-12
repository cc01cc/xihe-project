package com.cc01cc.p.xihe.cp.instance;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.OrgUnitNameKeys;
import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.policy.service.OrgUnitMemberService;
import com.cc01cc.p.xihe.cp.policy.service.OrgUnitReadService;
import com.cc01cc.p.xihe.cp.policy.service.OrgUnitPresetBindingService;
import com.cc01cc.p.xihe.cp.policy.service.OrgUnitWriteService;
import tools.jackson.databind.JsonNode;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/org-units")
public class OrgUnitController {
    public record CreateBody(String name, String parentId) {}
    public record RenameBody(String name) {}
    public record MoveBody(String parentId) {}
    public record MemberMoveBody(Boolean confirmAffected) {}
    private final OrgUnitReadService readService;
    private final OrgUnitWriteService writeService;
    private final OrgUnitMemberService memberService;
    private final OrgUnitPresetBindingService roleBindingService;
    public OrgUnitController(OrgUnitReadService readService, OrgUnitWriteService writeService,
                             OrgUnitMemberService memberService,
                             OrgUnitPresetBindingService roleBindingService) {
        this.readService = readService;
        this.writeService = writeService;
        this.memberService = memberService;
        this.roleBindingService = roleBindingService;
    }
    @PreAuthorize("isAuthenticated()")
    @GetMapping
    public OrgUnitWireView.NodeList list(
            @RequestParam(required = false) String parentId,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String locale,
            @RequestHeader(name = "Accept-Language", required = false) String acceptLanguage) {
        return readService.list(parentId, q,
                OrgUnitNameKeys.normalize(locale != null ? locale : acceptLanguage));
    }
    @PreAuthorize("isAuthenticated()")
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public OrgUnitWireView.Created create(@RequestBody CreateBody body) {
        return writeService.create(body.name(), body.parentId());
    }
    @PreAuthorize("isAuthenticated()")
    @PatchMapping("/{unitId}")
    public OrgUnitWireView.Node rename(@PathVariable String unitId, @RequestBody RenameBody body) {
        return writeService.rename(unitId, body.name());
    }
    @PreAuthorize("isAuthenticated()")
    @PutMapping("/{unitId}/parent")
    public OrgUnitWireView.Node move(@PathVariable String unitId, @RequestBody MoveBody body) {
        return writeService.move(unitId, body.parentId());
    }
    @PreAuthorize("isAuthenticated()")
    @DeleteMapping("/{unitId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PolicyChecked(atom = "action:MANAGE_ORG_UNITS")
    public void delete(@PathVariable String unitId) {
        writeService.delete(unitId);
    }
    @PreAuthorize("isAuthenticated()")
    @PutMapping("/{unitId}/members/{memberId}")
    public ResponseEntity<OrgUnitWireView.MemberMoved> moveMember(
            @PathVariable String unitId,
            @PathVariable String memberId,
            @RequestParam String memberKind,
            @RequestBody(required = false) MemberMoveBody body) {
        boolean confirmAffected = body != null && Boolean.TRUE.equals(body.confirmAffected());
        return ResponseEntity.ok(memberService.move(unitId, memberId, memberKind, confirmAffected));
    }
    @PreAuthorize("isAuthenticated()")
    @DeleteMapping("/{unitId}/members/{memberId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeMember(@PathVariable String unitId, @PathVariable String memberId,
                             @RequestParam String memberKind) {
        memberService.remove(unitId, memberId, memberKind);
    }
    @PreAuthorize("isAuthenticated()")
    @PutMapping("/{unitId}/preset-bindings")
    public OrgUnitWireView.PresetBindings replacePresetBindings(
            @PathVariable String unitId, @RequestBody JsonNode body) {
        if (body == null || !body.isObject() || body.size() != 1 || !body.has("presetIds")
                || !body.get("presetIds").isArray()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Body must contain only presetIds (an array of preset ids)");
        }
        java.util.List<String> presetIds = new java.util.ArrayList<>();
        for (JsonNode element : body.get("presetIds")) {
            if (!element.isTextual() || element.asText().isBlank()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "presetIds must be an array of preset ids");
            }
            presetIds.add(element.asText());
        }
        return roleBindingService.replace(unitId, presetIds);
    }
    @PreAuthorize("isAuthenticated()")
    @GetMapping("/{unitId}/members")
    public OrgUnitWireView.MemberList members(
            @PathVariable String unitId,
            @RequestParam(defaultValue = "false") boolean includeDescendants) {
        return readService.members(unitId, includeDescendants);
    }
    @PreAuthorize("isAuthenticated()")
    @GetMapping("/{unitId}/member-candidates")
    @PolicyChecked(atom = "action:READ_ORG_UNIT_MEMBERS")
    public OrgUnitWireView.MemberCandidateList memberCandidates(
            @PathVariable String unitId,
            @RequestParam String memberKind,
            @RequestParam(required = false) String q) {
        return memberService.candidates(unitId, memberKind, q);
    }
}
