package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * task-1524 (DEV-018 §2.1/§2.4): canonical root -> leaf session path carried by every budget
 * entry. Nodes are session ids, not names; a repeated node is a malformed tree and is rejected.
 */
public final class McpBudgetSessionPath {

    private static final int MAX_NODES = 64;

    private final List<UUID> nodes;
    private final String text;

    private McpBudgetSessionPath(List<UUID> nodes) {
        this.nodes = List.copyOf(nodes);
        this.text = nodes.isEmpty() ? null : join(nodes);
    }

    public static McpBudgetSessionPath parse(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) {
            return new McpBudgetSessionPath(List.of());
        }
        String[] parts = value.split("/", -1);
        if (parts.length > MAX_NODES) {
            throw invalid("sessionPath must contain at most " + MAX_NODES + " nodes");
        }
        List<UUID> nodes = new ArrayList<>(parts.length);
        Set<UUID> seen = new HashSet<>();
        for (String part : parts) {
            UUID node = parseNode(part);
            if (!seen.add(node)) {
                throw invalid("sessionPath must not repeat a session id");
            }
            nodes.add(node);
        }
        return new McpBudgetSessionPath(nodes);
    }

    private static UUID parseNode(String raw) {
        if (raw == null || raw.isBlank()) {
            throw invalid("sessionPath contains an empty node");
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException notUuid) {
            throw invalid("sessionPath nodes must be UUIDs");
        }
    }

    private static String join(List<UUID> nodes) {
        StringBuilder builder = new StringBuilder();
        for (UUID node : nodes) {
            if (builder.length() > 0) {
                builder.append('/');
            }
            builder.append(node);
        }
        return builder.toString();
    }

    public List<UUID> nodes() {
        return nodes;
    }

    public UUID leaf() {
        return nodes.isEmpty() ? null : nodes.get(nodes.size() - 1);
    }

    public int depth() {
        return nodes.size();
    }

    public String text() {
        return text;
    }

    private static CpApiException invalid(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_SESSION_PATH", detail);
    }
}
