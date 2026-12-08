package com.cc01cc.p.xihe.cp.proxy;

/**
 * D-2004 §2: the three-layer proxy resolution, expressed as a pure function.
 *
 * <p>Semantics, in order:
 * <ol>
 *   <li>Instance decides the boundary: which proxies exist, whether {@code direct} is a member,
 *       and the default selection. A default is validated against its own boundary, so an
 *       instance that defaults to a proxy it did not approve cannot be stored.</li>
 *   <li>Workspace may only narrow: pick an approved proxy or keep the instance default. It may
 *       not add a proxy, and it may not turn {@code direct} on when the instance disallowed it.
 *       A null workspace selection means "inherit the instance default".</li>
 *   <li>Session stores the final value only. It has no boundary and cannot widen one; a session
 *       selection outside the instance boundary is rejected, and so is a session that tries to
 *       override a hard-boundary (non-overridable) instance decision.</li>
 * </ol>
 *
 * <p>The result always names which layer supplied the value, so a later UI can show "why this
 * proxy" without a second resolution pass. Nothing here reads a clock, a database or a
 * configuration client: every input is passed in by the caller.</p>
 */
public final class ProxyPolicyResolver {

    /** Which layer produced the effective value. {@code INSTANCE_DEFAULT} covers inheritance. */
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

    /**
     * Resolves one exit kind.
     *
     * @param instance the instance policy; never null
     * @param workspace workspace narrowing or null when the workspace has no row
     * @param session   session selection or null when the session has no row
     * @param sessionMayOverride whether the instance lets a session choose at all
     */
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

    /**
     * Freeze step for an admitted Run. Once frozen, the value is final for that Run and a later
     * registry/default edit must not change it. This function never re-resolves; it only snapshots
     * what resolution already produced.
     */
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
