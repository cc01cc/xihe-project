package com.cc01cc.p.xihe.cp.egress;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;

/**
 * Test-only builders for {@link OutboundUrlPolicy}.
 *
 * <p>Provider connection tests exercise the service, not DNS classification. On a machine whose
 * resolver maps public fixture hosts into 198.18.0.0/15 (a proxy benchmark range the policy
 * blocks unconditionally), the real resolver turns every fixture into an unrelated failure.
 * Returning a fixed public address keeps the service assertions independent of the host network;
 * {@code OutboundUrlPolicyTest} still pins the real classification rules.</p>
 */
public final class TestOutboundUrlPolicies {

    private static final InetAddress PUBLIC_V4;

    static {
        try {
            PUBLIC_V4 = InetAddress.getByAddress(new byte[]{93, (byte) 184, (byte) 216, 34});
        } catch (UnknownHostException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private TestOutboundUrlPolicies() {}

    /**
     * Loopback hosts keep their real address (local HttpServer fixtures must stay reachable);
     * every other host answers a fixed public address.
     */
    public static OutboundUrlPolicy publicResolver(String allowedHosts, boolean allowLoopback) {
        return publicResolver(allowedHosts, allowLoopback, "");
    }

    /** Same deterministic answer, preserving the web-fetch allowlist under test. */
    public static OutboundUrlPolicy publicResolver(
            String allowedHosts, boolean allowLoopback, String webFetchAllowedHosts) {
        return new OutboundUrlPolicy(allowedHosts, allowLoopback, false, "", host -> {
            if ("localhost".equals(host) || host.startsWith("127.")) {
                return List.of(InetAddress.getLoopbackAddress());
            }
            // Literal RFC1918 addresses must keep their real value so the private-network
            // rejection stays testable; only hostname fixtures get the fixed public address.
            if (host.startsWith("10.") || host.startsWith("192.168.") || host.startsWith("172.")) {
                return List.of(InetAddress.getByName(host));
            }
            return List.of(PUBLIC_V4);
        });
    }
}
