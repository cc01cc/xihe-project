package com.cc01cc.p.xihe.cp.provider;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelDiscoveryProfileTest {

    @Test
    void autoIsRemoteFirstWithManualFallback() {
        ModelDiscoveryProfile profile = ModelDiscoveryProfile.parse("auto");

        assertEquals("auto", profile.wireValue());
        assertTrue(profile.remoteFirst());
        assertTrue(profile.usesDiscoveryUrl());
        assertTrue(profile.manualFallback());
    }

    @Test
    void manualDoesNotUseTheNetwork() {
        ModelDiscoveryProfile profile = ModelDiscoveryProfile.parse("manual");

        assertFalse(profile.remoteFirst());
        assertFalse(profile.usesDiscoveryUrl());
    }

    @Test
    void legacyValuesRemainExplicit() {
        assertEquals(ModelDiscoveryProfile.REMOTE, ModelDiscoveryProfile.parse("remote-models"));
        assertEquals(ModelDiscoveryProfile.CURATED, ModelDiscoveryProfile.parse("curated"));
        assertThrows(IllegalArgumentException.class,
                () -> ModelDiscoveryProfile.parse("latest"));
    }
}
