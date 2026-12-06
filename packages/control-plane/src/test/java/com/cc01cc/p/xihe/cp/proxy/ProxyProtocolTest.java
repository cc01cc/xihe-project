package com.cc01cc.p.xihe.cp.proxy;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** D-2004 §3: socks5h is rejected, never silently coerced to socks5. */
class ProxyProtocolTest {

    @Test
    void socks5hIsRejectedWithAReason() {
        IllegalArgumentException failure =
                assertThrows(IllegalArgumentException.class, () -> ProxyProtocol.parse("socks5h"));

        assertTrue(failure.getMessage().contains("socks5h"));
    }

    @Test
    void socks5IsAcceptedAndTunnelCapable() {
        assertTrue(ProxyProtocol.parse("SOCKS5").supportsTunnel());
        assertTrue(ProxyProtocol.parse("connect").supportsTunnel());
        assertTrue(ProxyProtocol.parse("https").supportsTunnel());
    }

    @Test
    void plainHttpIsAcceptedButNotTunnelCapable() {
        assertFalse(ProxyProtocol.parse("http").supportsTunnel());
    }

    @Test
    void unknownProtocolsAndBlanksAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> ProxyProtocol.parse("socks4"));
        assertThrows(IllegalArgumentException.class, () -> ProxyProtocol.parse(null));
        assertThrows(IllegalArgumentException.class, () -> ProxyProtocol.parse(""));
    }
}
