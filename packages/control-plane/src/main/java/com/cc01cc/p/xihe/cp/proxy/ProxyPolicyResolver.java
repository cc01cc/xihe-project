package com.cc01cc.p.xihe.cp.proxy;

public final class ProxyPolicyResolver {
    public enum Source {
        INSTANCE_DEFAULT,
        WORKSPACE,
        SESSION
    }
    public record Resolution(ProxySelection selection, Source source) {
        public boolean direct() {
            return selection.direct();
        }
    }
    private ProxyPolicyResolver() {}
    public static Resolution resolve(ProxyLayerPolicy instance,
                                     ProxyLayerPolicy workspace,
                                     ProxyLayerPolicy session,
                                     boolean sessionMayOverride) {
        if (instance == null) {
            throw new IllegalArgumentException("instance proxy policy is required");
        }
        ProxySelection boundaryDefault = requireDefault(instance);
        ProxySelection workspaceSelection = workspace == null ? null : workspace.selection();
        ProxySelection sessionSelection = session == null ? null : session.selection();
        if (sessionSelection != null && !sessionMayOverride) {
            throw new IllegalArgumentException(
                    "the instance hard boundary does not allow a session override");
        }
        ProxySelection effective = sessionSelection != null
                ? sessionSelection
                : workspaceSelection != null ? workspaceSelection : boundaryDefault;
        requireWithinBoundary(effective, instance);
        Source source = sessionSelection != null
                ? Source.SESSION
                : workspaceSelection != null ? Source.WORKSPACE : Source.INSTANCE_DEFAULT;
        return new Resolution(effective, source);
    }
    public static ProxySelection freeze(Resolution resolved) {
        if (resolved == null) {
            throw new IllegalArgumentException("a resolved proxy selection is required to freeze a Run");
        }
        return resolved.selection();
    }
    private static ProxySelection requireDefault(ProxyLayerPolicy instance) {
        if (instance.selection() == null) {
            throw new IllegalArgumentException(
                    "the instance policy must declare a default selection");
        }
        return instance.selection();
    }
    private static void requireWithinBoundary(ProxySelection selection, ProxyLayerPolicy instance) {
        if (selection.direct() || selection.system()) {
            if (!instance.directAllowed()) {
                throw new IllegalArgumentException(
                        "direct is not approved for this exit kind");
            }
            return;
        }
        if (!instance.approvedKeys().contains(selection.proxyKey())) {
            throw new IllegalArgumentException(
                    "proxy is not in the instance approved set: " + selection.proxyKey());
        }
    }
}
