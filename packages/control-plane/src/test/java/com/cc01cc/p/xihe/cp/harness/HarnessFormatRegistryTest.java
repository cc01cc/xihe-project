package com.cc01cc.p.xihe.cp.harness;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HarnessFormatRegistryTest {

    private final HarnessFormatRegistry registry =
            HarnessFormatRegistry.of(List.of(HarnessImportFixture.single()));

    @Test
    void matrixComesFromAdapterDeclaration() {
        HarnessFormatRegistry.AdapterFormat format =
                registry.matrix().getFirst();

        assertEquals("fixture", format.harnessKind());
        assertEquals("fixture.session", format.family());
        assertEquals(1, format.version());
        assertTrue(format.supportedVersions().contains(1));
    }

    @Test
    void declaredMajorResolvesToProjectionDomain() {
        HarnessFormatRegistry.Resolution resolution = registry.resolve(
                new HarnessFormatRegistry.Detection(
                        "fixture", "fixture.session", 1,
                        HarnessFormatRegistry.Confidence.HIGH, "header"));

        assertEquals(HarnessFormatRegistry.Status.SUPPORTED, resolution.status());
        assertEquals("harness_fixture_v1", resolution.projectionDomain());
        assertEquals(HarnessFormatRegistry.Completeness.FULL, resolution.completeness());
        assertNotNull(resolution.adapterVersion());
    }

    @Test
    void unknownMajorFailsClosed() {
        HarnessFormatRegistry.Resolution resolution = registry.resolve(
                new HarnessFormatRegistry.Detection(
                        "fixture", "fixture.session", 2,
                        HarnessFormatRegistry.Confidence.HIGH, "header"));

        assertEquals(HarnessFormatRegistry.Status.UNSUPPORTED, resolution.status());
        assertEquals("HARNESS_FORMAT_UNSUPPORTED", resolution.errorCode());
        assertEquals(HarnessFormatRegistry.Completeness.METADATA_ONLY,
                resolution.completeness());
    }

    @Test
    void lowConfidenceIsMetadataOnly() {
        HarnessFormatRegistry.Resolution resolution = registry.resolve(
                new HarnessFormatRegistry.Detection(
                        "fixture", "fixture.session", 1,
                        HarnessFormatRegistry.Confidence.LOW, "ambiguous header"));

        assertEquals(HarnessFormatRegistry.Status.UNVERIFIED, resolution.status());
        assertEquals("HARNESS_FORMAT_UNVERIFIED", resolution.errorCode());
        assertEquals(HarnessFormatRegistry.Completeness.METADATA_ONLY,
                resolution.completeness());
    }

    @Test
    void undeclaredKindOrFamilyIsUnsupported() {
        assertEquals(HarnessFormatRegistry.Status.UNSUPPORTED, registry.resolve(
                new HarnessFormatRegistry.Detection(
                        "other", "other.session", 1,
                        HarnessFormatRegistry.Confidence.HIGH, "header")).status());
        assertEquals(HarnessFormatRegistry.Status.UNSUPPORTED, registry.resolve(
                new HarnessFormatRegistry.Detection(
                        "fixture", "other.session", 1,
                        HarnessFormatRegistry.Confidence.HIGH, "header")).status());
    }
}
