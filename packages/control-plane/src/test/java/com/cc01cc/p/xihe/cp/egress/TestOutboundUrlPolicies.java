package com.cc01cc.p.xihe.cp.egress;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;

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
    public static OutboundUrlPolicy publicResolver(String allowedHosts, boolean allowLoopback) {
        return publicResolver(allowedHosts, allowLoopback, "");
    }
    public static OutboundUrlPolicy publicResolver(
            String allowedHosts, boolean allowLoopback, String webFetchAllowedHosts) {
        return new OutboundUrlPolicy(allowedHosts, allowLoopback, false, "", host -> {
            if ("localhost".equals(host) || host.startsWith("127.")) {
                return List.of(InetAddress.getLoopbackAddress());
            }
            if (host.startsWith("10.") || host.startsWith("192.168.") || host.startsWith("172.")) {
                return List.of(InetAddress.getByName(host));
            }
            return List.of(PUBLIC_V4);
        });
    }
}
