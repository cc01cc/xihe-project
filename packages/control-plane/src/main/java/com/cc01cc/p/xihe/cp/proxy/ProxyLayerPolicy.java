package com.cc01cc.p.xihe.cp.proxy;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * One layer's proxy policy as read from the database.
 *
 * <p>Instance row: {@code selection} is the default and {@code approvedKeys} is the hard boundary.
 * Workspace row: {@code selection} may be null (inherit) and it has no boundary of its own; the
 * constructor carries the instance boundary along so the resolver never needs two shapes.
 * Session row: {@code selection} is the final value and there is no boundary.</p>
 *
 * <p>Only the boundary itself is validated here ({@code direct} allowed, at least one approved key
 * when direct is not). Whether a layer's selection is a member of the set is
 * {@link ProxyPolicyResolver}'s job, so each widening attempt can be reported with the code its
 * layer owns (workspace vs session) instead of one generic constructor failure.</p>
 */
public record ProxyLayerPolicy(boolean directAllowed, Set<String> approvedKeys, ProxySelection selection) {

    public ProxyLayerPolicy {
        approvedKeys = approvedKeys == null ? Set.of() : Set.copyOf(new LinkedHashSet<>(approvedKeys));
        if (!directAllowed && approvedKeys.isEmpty()) {
            throw new IllegalArgumentException(
                    "a proxy boundary must approve at least one proxy when direct is disallowed");
        }
        if (selection != null && (selection.direct() || selection.system()) && !directAllowed) {
            throw new IllegalArgumentException("direct is not allowed by this boundary");
        }
    }

    /** Instance policy: a default plus the approved set it must be a member of. */
    public static ProxyLayerPolicy instance(ProxySelection defaultSelection,
                                            boolean allowDirect,
                                            List<String> approvedKeys) {
        return new ProxyLayerPolicy(allowDirect, keySet(approvedKeys), defaultSelection);
    }

    /** Workspace or session policy: selection only; the caller passes the instance boundary in. */
    public static ProxyLayerPolicy narrowing(ProxyLayerPolicy instance, ProxySelection selection) {
        if (instance == null) {
            throw new IllegalArgumentException("the instance boundary must be resolved first");
        }
        return new ProxyLayerPolicy(instance.directAllowed(), instance.approvedKeys(), selection);
    }

    public boolean hasSelection() {
        return selection != null;
    }

    private static Set<String> keySet(List<String> keys) {
        if (keys == null) {
            return Set.of();
        }
        return new LinkedHashSet<>(keys);
    }
}
