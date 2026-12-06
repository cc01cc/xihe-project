package com.cc01cc.p.xihe.cp.proxy;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** D-2004 §1: the first three product egresses only; web_fetch stays direct-by-design. */
class ProxyExitKindTest {

    @Test
    void wireNamesMatchTheMigrationCheckConstraint() {
        assertEquals("provider_connection",
                ProxyExitKind.PROVIDER_CONNECTION.wireName());
        assertEquals("remote_mcp", ProxyExitKind.REMOTE_MCP.wireName());
        assertEquals("node_download", ProxyExitKind.NODE_DOWNLOAD.wireName());
    }

    @Test
    void parseIsStrictOnUnknownValues() {
        assertEquals(ProxyExitKind.NODE_DOWNLOAD, ProxyExitKind.parse(" NODE_DOWNLOAD "));
        assertThrows(IllegalArgumentException.class, () -> ProxyExitKind.parse("web_fetch"));
        assertThrows(IllegalArgumentException.class, () -> ProxyExitKind.parse(null));
    }
}
