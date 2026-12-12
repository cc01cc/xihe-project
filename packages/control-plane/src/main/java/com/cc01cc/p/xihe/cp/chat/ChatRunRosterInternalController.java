package com.cc01cc.p.xihe.cp.chat;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/internal/v1/chat/runs/{runId}/participants")
public class ChatRunRosterInternalController {
    private final AgentHandoffService agentHandoffService;
    public ChatRunRosterInternalController(AgentHandoffService agentHandoffService) {
        this.agentHandoffService = agentHandoffService;
    }
    @GetMapping
    public ResponseEntity<?> roster(@PathVariable String runId) {
        List<AgentHandoffService.RosterPeer> peers = agentHandoffService.roster(runId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("runId", runId);
        body.put("participants", peers);
        return ResponseEntity.ok(body);
    }
}
