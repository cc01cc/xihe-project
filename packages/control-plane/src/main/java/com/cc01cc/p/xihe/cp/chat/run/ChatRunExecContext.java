package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.entity.Session;
import com.cc01cc.p.xihe.cp.files.dto.AttachmentInfo;
import com.cc01cc.p.xihe.cp.service.SessionParticipantService;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** task-1265: per-run state handed to the ChatRunExecution phases (one worker thread owns it). */
final class ChatRunExecContext {
    final String sessionId;
    final String content;
    final String provider;
    final String model;
    final String toolMode;
    final Map<String, Integer> toolTimeouts;
    final List<AttachmentInfo> attachments;
    final String userId;
    final String workspaceId;
    final String requestId;
    final String runId;
    final SessionParticipantService.Responder effectiveResponder;
    final com.cc01cc.p.xihe.cp.chat.ChatProviderLeasePort.Admission admission;
    final ChatRunContinuation continuationContext;
    AtomicBoolean terminalSent;
    AtomicBoolean approvalInFlight;
    java.util.concurrent.atomic.AtomicReference<String> terminalStatus;
    java.util.concurrent.atomic.AtomicReference<String> terminalErrorCode;
    ChatRunReadService.ExecutionRun persistedRun;
    boolean refreshRootAgentsMd;
    String effectiveProvider;
    String effectiveModel;
    com.cc01cc.p.xihe.cp.chat.ChatProviderLeasePort.IssuedLease credentialLease;
    Map<String, Object> agentRequest;
    Session boundSession;
    List<Map<String, Object>> imageReferences;
    Map<String, Object> componentSources;
    String agentInstructions;
    Map<String, Map<String, String>> userOverrides;
    Map<String, Map<String, String>> workspaceOverrides;
    ChatRunRagContextService.RagContext ragContext;
    String agentRequestBody;
    String runToken;
    boolean overflowRetried;
    boolean directApiRequest;
    ChatRunStream.StreamRelayResult relayResult;
    String assistantContent;
    String reasoningContent;
    String assistantMessageId;
    String outcome;
    String status;
    String exhaustedDimension;
    boolean terminalCommitted;
    String currentRunStatus;
    boolean durableTerminal;
    boolean cancelOwnsTerminal;

    ChatRunExecContext(String sessionId, String content, String provider, String model,
                         String toolMode, Map<String, Integer> toolTimeouts,
                         List<AttachmentInfo> attachments, String userId, String workspaceId,
                         String requestId, String runId,
                         SessionParticipantService.Responder effectiveResponder,
                         com.cc01cc.p.xihe.cp.chat.ChatProviderLeasePort.Admission admission,
                         ChatRunContinuation continuationContext) {
        this.sessionId = sessionId;
        this.content = content;
        this.provider = provider;
        this.model = model;
        this.toolMode = toolMode;
        this.toolTimeouts = toolTimeouts;
        this.attachments = attachments;
        this.userId = userId;
        this.workspaceId = workspaceId;
        this.requestId = requestId;
        this.runId = runId;
        this.effectiveResponder = effectiveResponder;
        this.admission = admission;
        this.continuationContext = continuationContext;
        this.terminalSent = new AtomicBoolean(false);
        this.approvalInFlight = new AtomicBoolean(false);
        this.terminalStatus = new java.util.concurrent.atomic.AtomicReference<>();
        this.terminalErrorCode = new java.util.concurrent.atomic.AtomicReference<>();
    }
}
