package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import java.util.UUID;

@Component
public class GrantResourcePattern {
    public static final String CODE_INVALID = "INVALID_GRANT_RESOURCE";
    static final int MAX_LENGTH = 255;
    private final WorkspaceRepository workspaces;
    private final RequesterAuthority requester;
    public GrantResourcePattern(WorkspaceRepository workspaces, RequesterAuthority requester) {
        this.workspaces = workspaces;
        this.requester = requester;
    }
    public String resolve(PermissionAtomCatalog.Atom atom, String requested) {
        String canonical = atom.canonicalResource();
        String raw = requested == null ? null : requested.trim();
        if (ResourceNamespaces.isRequestResource(canonical)) {
            if (raw == null || raw.isEmpty() || PermissionAtomCatalog.WILDCARD.equals(raw)
                    || ResourceNamespaces.isRequestResource(raw)) {
                throw invalid(atom.name(), raw,
                        "approve is scoped to the resource of the request; a blank or '*' pattern"
                                + " would approve every resource");
            }
        } else if (raw == null || raw.isEmpty()) {
            return canonical;
        }
        if (raw.equals(canonical)) {
            return canonical;
        }
        if (atom.capability()) {
            throw invalid(atom.name(), raw,
                    "a capability atom never carries a resource pattern");
        }
        if (ToolFaceRegistry.isCredentialActionClass(atom.name())) {
            if (!ToolFaceRegistry.isCanonicalCredentialResource(raw)) {
                throw invalid(atom.name(), raw,
                        "credential atoms only accept credential:* or credential:<uuid> (lowercase)");
            }
            return raw;
        }
        if (PermissionAtomCatalog.WILDCARD.equals(raw)) {
            return canonical;
        }
        if (atom.instanceOnly()) {
            throw invalid(atom.name(), raw, "the atom is instance-scoped, so no workspace path can"
                    + " narrow it");
        }
        rejectUnwritableNamespace(atom.name(), raw);
        if (ResourceNamespaces.MCP.equals(ResourceNamespaces.namespaceOf(raw))) {
            return canonicalMcpPattern(atom.name(), raw);
        }
        return requireWorkspacePrefix(atom.name(), raw);
    }
    private String canonicalMcpPattern(String atomName, String raw) {
        if (raw.length() > MAX_LENGTH) {
            throw invalid(atomName, raw, "the pattern must be at most " + MAX_LENGTH
                    + " characters (V87 grant_preset_atoms.resource_pattern)");
        }
        String value = ResourceNamespaces.valueOf(raw);
        if (ResourceNamespaces.WILDCARD.equals(value)) {
            return ResourceNamespaces.MCP_WILDCARD;
        }
        String canonical = ResourceNamespaces.canonicalMcpServerId(value);
        if (canonical == null) {
            throw invalid(atomName, raw, "mcp: needs a server id or '*'");
        }
        if (!canonical.equals(value)) {
            throw invalid(atomName, raw, "the server id is not canonical; write "
                    + ResourceNamespaces.MCP_PREFIX + canonical);
        }
        if (ResourceNamespaces.isBuiltinMcpServerId(canonical)) {
            throw invalid(atomName, raw, canonical + " is a built-in gateway id, not an MCP server");
        }
        return ResourceNamespaces.MCP_PREFIX + canonical;
    }
    private void rejectUnwritableNamespace(String atomName, String raw) {
        switch (ResourceNamespaces.grantabilityOf(raw)) {
            case EVALUATION_ONLY -> throw invalid(atomName, raw,
                    "phys: is an evaluation-time key expanded from a declared fs: key; it is never"
                            + " stored in a grant");
            case CONTEXT_RESERVED -> throw invalid(atomName, raw,
                    "workspace:/session: are visibility context, not grant resources"
                            + " (workspace:admin is a capability atom with the same spelling)");
            case UNKNOWN -> throw invalid(atomName, raw,
                    "unknown resource namespace; registered namespaces are "
                            + ResourceNamespaces.registeredNames());
            case GRANTABLE -> {
            }
        }
    }
    private String requireWorkspacePrefix(String atomName, String raw) {
        if (raw.length() > MAX_LENGTH) {
            throw invalid(atomName, raw, "the pattern must be at most " + MAX_LENGTH
                    + " characters (V87 grant_preset_atoms.resource_pattern)");
        }
        ResourceIdentity.FsKey key = ResourceIdentity.parseDeclaration(raw);
        if (key == null) {
            throw invalid(atomName, raw, "path patterns must be fs:<workspaceId>[/<relative path>]"
                    + " without dot segments, wildcards, backslashes or a leading slash");
        }
        UUID workspaceId;
        try {
            workspaceId = UUID.fromString(key.rootScopeId());
        } catch (IllegalArgumentException notUuid) {
            throw invalid(atomName, raw, "the fs: root scope must be a workspace UUID");
        }
        if (workspaces.findByIdAndDeletedAtIsNull(workspaceId).isEmpty()) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "WORKSPACE_NOT_FOUND",
                    "Workspace not found: " + workspaceId);
        }
        String relative = key.relativePath();
        if (!relative.isEmpty()) {
            for (String segment : relative.split("/", -1)) {
                if (segment.isEmpty() || segment.indexOf(':') >= 0) {
                    throw invalid(atomName, raw, "the relative path must not contain empty"
                            + " segments or colons");
                }
            }
        }
        requester.requireWorkspaceBindingAuthority(workspaceId);
        String normalized = PathKey.lexical(raw);
        return normalized == null ? raw : normalized;
    }
    private static CpApiException invalid(String atomName, String requested, String why) {
        return new CpApiException(HttpStatus.BAD_REQUEST, CODE_INVALID,
                "resource pattern '" + requested + "' is not valid for atom " + atomName + ": " + why);
    }
}
