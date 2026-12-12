package com.cc01cc.p.xihe.cp.policy;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/v1/queries")
public class TieredQueryController {
    private final TieredQueryService tieredQueryService;
    public TieredQueryController(TieredQueryService tieredQueryService) {
        this.tieredQueryService = tieredQueryService;
    }
    @GetMapping("/tier1/status")
    public TieredQueryService.Tier1Status tier1Status(
            @RequestParam String requesterSessionId,
            @RequestParam String targetSessionId) {
        return tieredQueryService.tier1Status(requesterSessionId, targetSessionId);
    }
    @GetMapping("/tier2/access")
    public TieredQueryService.Tier2Access tier2Access(
            @RequestParam String requesterSessionId,
            @RequestParam String targetSessionId) {
        return tieredQueryService.tier2Access(requesterSessionId, targetSessionId);
    }
}
