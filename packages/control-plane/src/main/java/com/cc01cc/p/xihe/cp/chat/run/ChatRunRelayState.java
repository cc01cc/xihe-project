package com.cc01cc.p.xihe.cp.chat;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** task-1265: accumulator for one SSE relay (single reader thread). */
final class ChatRunRelayState {
    final StringBuilder assistantContent = new StringBuilder();
    final StringBuilder reasoningContent = new StringBuilder();
    final List<ChatRunApproval.RelayedTerminalEvent> terminalEvents = new ArrayList<>();
    final Map<String, Integer> eventCounts = new LinkedHashMap<>();
    Map<?, ?> usageData;
    Map<?, ?> usageEnvelope;
    boolean doneSeen;
    boolean streamingMarked;
    boolean awaitingApprovalSeen;
    String outcome = "success";
    String errorCode;
    String budgetDimension;
    JsonNode contextTruncation;
    int eventIndex;
    com.cc01cc.p.xihe.cp.mcp.McpRelayToolRecorder.RunState runState;
}
