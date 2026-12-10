package com.cc01cc.p.xihe.cp.mcp;

import java.time.Instant;
import java.util.List;

/** task-1676: wire types shared by the registry, installer and controllers. */
public final class InstanceMcpRegistryTypes {

    private InstanceMcpRegistryTypes() {}

    /** Wire row. {@code url} is the database {@code endpoint} column, matching the MCP config wire. */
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

    /**
     * Create/replace input. Absent keys keep the stored value on update; a blank
     * {@code credentialId} clears the binding; an empty {@code toolAllowlist} clears the allowlist
     * (= every tool).
     */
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

        /**
         * task-2245: a remote transport must not carry stdio-only keys at all. Returning the
         * offending names lets the client point at the field instead of a generic sentence.
         */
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
