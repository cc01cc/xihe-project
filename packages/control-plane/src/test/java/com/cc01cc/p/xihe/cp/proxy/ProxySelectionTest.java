package com.cc01cc.p.xihe.cp.proxy;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** D-2034: system/direct are the MVP modes; the registry form stays strict for post-MVP. */
class ProxySelectionTest {

    @Test
    void system_roundTripsThroughTheWireForm() {
        ProxySelection selection = ProxySelection.parse("system");

        assertTrue(selection.system());
        assertFalse(selection.direct());
        assertNull(selection.referencedKey());
        assertEquals("system", selection.wireValue());
    }

    @Test
    void direct_roundTripsThroughTheWireForm() {
        ProxySelection selection = ProxySelection.parse("direct");

        assertTrue(selection.direct());
        assertNull(selection.referencedKey());
        assertEquals("direct", selection.wireValue());
    }

    @Test
    void proxyKey_roundTripsAndAcceptsDotsDashesUnderscores() {
        ProxySelection selection = ProxySelection.parse("proxy:corp-egress.v2_primary");

        assertFalse(selection.direct());
        assertEquals("corp-egress.v2_primary", selection.referencedKey());
        assertEquals("proxy:corp-egress.v2_primary", selection.wireValue());
    }

    @Test
    void blankOrUnknownFormsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> ProxySelection.parse(null));
        assertThrows(IllegalArgumentException.class, () -> ProxySelection.parse(""));
        assertThrows(IllegalArgumentException.class, () -> ProxySelection.parse("DIRECT"));
        assertThrows(IllegalArgumentException.class, () -> ProxySelection.parse("corp-egress"));
        assertThrows(IllegalArgumentException.class, () -> ProxySelection.parse("proxy:"));
    }

    @Test
    void keysStartingWithPunctuationOrContainingSlashesAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> ProxySelection.parse("proxy:-leading"));
        assertThrows(IllegalArgumentException.class, () -> ProxySelection.parse("proxy:with space"));
        assertThrows(IllegalArgumentException.class, () -> ProxySelection.parse("proxy:a/b"));
    }

    @Test
    void directCannotCarryAKeyAndProxyRequiresOne() {
        assertThrows(IllegalArgumentException.class,
                () -> new ProxySelection(ProxySelection.Mode.DIRECT, "corp"));
        assertThrows(IllegalArgumentException.class,
                () -> new ProxySelection(ProxySelection.Mode.REGISTRY, null));
        assertThrows(IllegalArgumentException.class,
                () -> new ProxySelection(null, null));
    }
}
