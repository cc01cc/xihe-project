package com.cc01cc.p.xihe.cp.mcp;

import java.time.Instant;
import java.util.List;

public final class InstanceMcpRegistryTypes {
    private InstanceMcpRegistryTypes() {}
    public record InstanceMcpServerView(
            String id,
            String name,
            String transport,
            String url,
            String command,
            List<String> args,
            String cwd,
            boolean enabled,
            List<String> toolAllowlist,
            String credentialId,
            String credentialScope,
            String packageId,
            String packageVersion,
            String packageDigest,
            String catalogId,
            Instant createdAt,
            Instant updatedAt) {
    }
    public record UpsertRequest(
            String name,
            String transport,
            String url,
            String command,
            List<String> args,
            String cwd,
            Boolean enabled,
            List<String> toolAllowlist,
            String credentialId,
            String credentialScope,
            String packageId,
            String packageVersion,
            String packageDigest,
            String catalogId) {
        public List<String> stdioOnlyFields() {
            List<String> found = new java.util.ArrayList<>();
            if (command != null) {
                found.add("command");
            }
            if (args != null) {
                found.add("args");
            }
            if (cwd != null) {
                found.add("cwd");
            }
            if (packageId != null) {
                found.add("packageId");
            }
            if (packageVersion != null) {
                found.add("packageVersion");
            }
            if (packageDigest != null) {
                found.add("packageDigest");
            }
            return List.copyOf(found);
        }
    }
}
