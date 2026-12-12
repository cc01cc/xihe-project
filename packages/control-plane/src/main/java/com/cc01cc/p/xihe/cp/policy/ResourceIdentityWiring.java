package com.cc01cc.p.xihe.cp.policy;

import org.springframework.stereotype.Component;

@Component
public class ResourceIdentityWiring {
    public ResourceIdentityWiring(GrantIntersectionEvaluator evaluator, FsResourceKeys keys) {
        evaluator.useScopeResolver(keys::scopeFor);
    }
}
