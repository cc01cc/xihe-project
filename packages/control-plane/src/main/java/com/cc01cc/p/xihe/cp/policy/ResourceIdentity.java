package com.cc01cc.p.xihe.cp.policy;

import java.util.function.Function;
import java.util.regex.Pattern;

public final class ResourceIdentity {
    public static final String DECLARATION_PREFIX = ResourceNamespaces.FS_PREFIX;
    public static final String PHYSICAL_PREFIX = ResourceNamespaces.PHYS_PREFIX;
    private static final Pattern DRIVE_SEGMENT = Pattern.compile("^[A-Za-z]:(/.*)?$");
    public enum ScopeKind { INSTANCE, WORKSPACE }
    public record FsKey(String rootScopeId, String relativePath) {}
    public record RootScope(ScopeKind kind, String absoluteRootPath) {}
    private ResourceIdentity() {}
    public static FsKey parseDeclaration(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        if (!value.startsWith(DECLARATION_PREFIX)) {
            return null;
        }
        String rest = value.substring(DECLARATION_PREFIX.length());
        int slash = rest.indexOf('/');
        String rootScopeId = slash < 0 ? rest : rest.substring(0, slash);
        String relative = slash < 0 ? "" : rest.substring(slash + 1);
        if (rootScopeId.isBlank()) {
            return null;
        }
        if (relative.indexOf('*') >= 0 || relative.indexOf('\\') >= 0) {
            return null;
        }
        if (relative.startsWith("/") || PathKey.isUncOrExtended(relative)
                || PathKey.hasDotSegments(relative)) {
            return null;
        }
        while (relative.endsWith("/")) {
            relative = relative.substring(0, relative.length() - 1);
        }
        return new FsKey(rootScopeId, relative);
    }
    public static String physicalKey(String absolutePath) {
        return PathKey.phys(absolutePath);
    }
    public static String physicalKeyOf(FsKey key, RootScope scope) {
        if (key == null || scope == null) {
            return null;
        }
        String root = scope.absoluteRootPath();
        if (root == null || root.isBlank()) {
            return null;
        }
        String relative = key.relativePath() == null ? "" : key.relativePath();
        boolean driveInRelative = DRIVE_SEGMENT.matcher(relative).matches();
        if (scope.kind() == ScopeKind.INSTANCE) {
            return driveInRelative ? physicalKey(relative) : null;
        }
        if (driveInRelative) {
            return null;
        }
        String absolute = relative.isEmpty() ? root : root + "/" + relative;
        return physicalKey(absolute);
    }
    public static Boolean matchesDeclaration(String grantResource, String requestResource,
            Function<String, RootScope> scopes) {
        FsKey grantKey = parseDeclaration(grantResource);
        FsKey requestKey = parseDeclaration(requestResource);
        if (grantKey == null && requestKey == null) {
            return null;
        }
        if (grantKey == null) {
            return "*".equals(grantResource) ? null : Boolean.FALSE;
        }
        if (requestKey == null || scopes == null) {
            return Boolean.FALSE;
        }
        String grantPhysical = strip(physicalKeyOf(grantKey, scopes.apply(grantKey.rootScopeId())));
        String requestPhysical = strip(physicalKeyOf(requestKey, scopes.apply(requestKey.rootScopeId())));
        if (grantPhysical == null || requestPhysical == null) {
            return Boolean.FALSE;
        }
        return PathKey.withinLexical(requestPhysical, grantPhysical);
    }
    private static String strip(String physicalKey) {
        if (physicalKey == null) {
            return null;
        }
        return physicalKey.startsWith(PHYSICAL_PREFIX)
                ? physicalKey.substring(PHYSICAL_PREFIX.length())
                : physicalKey;
    }
}
