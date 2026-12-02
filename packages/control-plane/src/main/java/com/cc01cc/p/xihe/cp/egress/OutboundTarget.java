package com.cc01cc.p.xihe.cp.egress;

import java.net.InetAddress;
import java.net.URI;
import java.util.List;

/**
 * A validated outbound endpoint whose DNS answers are frozen for the connection.
 *
 * <p>The URI keeps the original host for SNI and certificate verification. The
 * address list is the result of the same lookup the policy validated, so the
 * transport never resolves the host a second time.</p>
 */
public record OutboundTarget(
        URI uri,
        String host,
        int port,
        List<InetAddress> addresses,
        boolean loopback) {

    public OutboundTarget {
        if (uri == null || host == null || host.isBlank()) {
            throw new IllegalArgumentException("outbound target requires a URI and host");
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("outbound target port is invalid");
        }
        addresses = List.copyOf(addresses == null ? List.of() : addresses);
    }

    public boolean hasAddresses() {
        return !addresses.isEmpty();
    }
}
