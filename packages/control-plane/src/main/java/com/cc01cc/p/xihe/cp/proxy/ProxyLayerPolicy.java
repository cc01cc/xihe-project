package com.cc01cc.p.xihe.cp.proxy;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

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
    public static ProxyLayerPolicy instance(ProxySelection defaultSelection,
                                            boolean allowDirect,
                                            List<String> approvedKeys) {
        return new ProxyLayerPolicy(allowDirect, keySet(approvedKeys), defaultSelection);
    }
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
