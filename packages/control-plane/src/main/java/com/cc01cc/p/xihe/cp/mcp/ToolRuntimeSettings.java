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

/**
 * task-2207: makes the tool descriptor's {@code enabled} and {@code effectiveValues} runtime facts.
 *
 * <p>Before this class the instance→workspace→session parameter resolution only reached a
 * Controller/UI. Two consequences are closed here:</p>
 * <ul>
 *   <li>{@code enabled = false} removes the tool from {@code tools/list};</li>
 *   <li>a parameter the model omitted is filled from the resolved effective value, so the three
 *       layers change the actual MCP call rather than a screen.</li>
 * </ul>
 *
 * <p>Only CP-known Runtime tools receive defaults. A remote/stdio MCP schema is never mutated —
 * those servers may reject unknown keys, which is the same rule the job-timeout injection already
 * follows.</p>
 */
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

    /** Ids of Runtime tools the operator disabled. MCP-discovered descriptors are always enabled. */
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

    /**
     * Fills only arguments the caller omitted. A model-supplied value always wins: these are
     * defaults, not an override of the call.
     */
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
