package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.egress.OutboundTarget;
import com.cc01cc.p.xihe.cp.egress.OutboundUrlPolicy;

import java.net.InetAddress;
import java.util.List;
import java.util.Objects;

/**
 * A resolved provider endpoint. Resolution applies the operator's explicit
 * loopback/private grants, scheme rules, host:port allowlist and DNS pinning.
 * Redirects are deliberately never followed for provider traffic.
 */
public record ProviderEndpointProfile(
        OutboundTarget target,
        OutboundUrlPolicy.EndpointClass endpointClass,
        RedirectPolicy redirectPolicy) {

    public enum RedirectPolicy {
        DENY
    }

    public ProviderEndpointProfile {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(endpointClass, "endpointClass");
        Objects.requireNonNull(redirectPolicy, "redirectPolicy");
    }

    public static ProviderEndpointProfile resolve(
            OutboundUrlPolicy policy, String value, String field) {
        OutboundUrlPolicy.EndpointResolution resolution =
                policy.resolveForEndpoint(value, field);
        return new ProviderEndpointProfile(
                resolution.target(), resolution.endpointClass(), RedirectPolicy.DENY);
    }

    public boolean tls() {
        return "https".equalsIgnoreCase(target.uri().getScheme());
    }

    public boolean local() {
        return endpointClass == OutboundUrlPolicy.EndpointClass.LOOPBACK;
    }

    public boolean privateNetwork() {
        return endpointClass == OutboundUrlPolicy.EndpointClass.PRIVATE;
    }

    public List<InetAddress> pinnedAddresses() {
        return target.addresses();
    }
}
