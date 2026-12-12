package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.policy.ToolDescriptorModel;
import com.cc01cc.p.xihe.cp.policy.ToolDescriptorRegistry;
import com.cc01cc.p.xihe.cp.policy.ToolDescriptorService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;

@Component
public class ToolRuntimeSettings {
    private final ToolDescriptorService descriptors;
    private final ObjectMapper json;
    public ToolRuntimeSettings(ToolDescriptorService descriptors, ObjectMapper json) {
        this.descriptors = descriptors;
        this.json = json;
    }
    public Optional<ToolDescriptorModel.ResolvedTool> find(String toolId, String workspaceId,
                                                           String sessionId) {
        try {
            return Optional.of(descriptors.detail(toolId, workspaceId, sessionId));
        } catch (RuntimeException unknownOrUnreadable) {
            return Optional.empty();
        }
    }
    public Set<String> disabledIds(String userId, String workspaceId, String sessionId) {
        if (userId == null || userId.isBlank()) {
            return Set.of();
        }
        Set<String> disabled = new LinkedHashSet<>();
        try {
            for (ToolDescriptorModel.ResolvedTool tool : descriptors.list(userId, workspaceId, sessionId)) {
                if (!tool.descriptor().enabled()
                        && ToolDescriptorRegistry.SOURCE_RUNTIME.equals(tool.descriptor().source())) {
                    disabled.add(tool.descriptor().id());
                }
            }
        } catch (RuntimeException unreadable) {
            return Set.of();
        }
        return disabled;
    }
    public String applyDefaults(String body, String toolId, String userId, String workspaceId,
                                String sessionId) {
        Optional<ToolDescriptorModel.ResolvedTool> tool = find(toolId, workspaceId, sessionId);
        if (tool.isEmpty()
                || !ToolDescriptorRegistry.SOURCE_RUNTIME.equals(tool.get().descriptor().source())
                || tool.get().effectiveValues().isEmpty()) {
            return body;
        }
        try {
            JsonNode root = json.readTree(body);
            JsonNode params = root.path("params");
            if (!params.isObject() || !(root instanceof ObjectNode rootObject)) {
                return body;
            }
            ObjectNode paramObject = (ObjectNode) params;
            ObjectNode arguments = paramObject.path("arguments").isObject()
                    ? (ObjectNode) paramObject.get("arguments") : paramObject.putObject("arguments");
            boolean changed = false;
            for (ToolDescriptorModel.EffectiveValue value : tool.get().effectiveValues().values()) {
                if (value.value() != null && !arguments.has(value.parameter())) {
                    arguments.set(value.parameter(), json.valueToTree(value.value()));
                    changed = true;
                }
            }
            return changed ? json.writeValueAsString(rootObject) : body;
        } catch (RuntimeException unreadable) {
            return body;
        }
    }
}
