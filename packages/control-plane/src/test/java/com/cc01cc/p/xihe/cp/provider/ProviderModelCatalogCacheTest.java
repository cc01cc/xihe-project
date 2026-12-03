package com.cc01cc.p.xihe.cp.provider;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ProviderModelCatalogCacheTest {

    @Test
    void cachesUntilTtlAndInvalidatesByConnection() {
        AtomicLong now = new AtomicLong(1_000);
        ProviderModelCatalogCache cache = new ProviderModelCatalogCache(now::get);
        UUID connectionId = UUID.randomUUID();
        var key = new ProviderModelCatalogCache.Key(connectionId, 1, "fingerprint");
        var models = List.of(ProviderModelDescriptor.manual("m1"));

        cache.put(key, models);
        assertEquals(models, cache.get(key));

        now.addAndGet(60_001);
        assertNull(cache.get(key));

        cache.put(key, models);
        cache.invalidate(connectionId);
        assertNull(cache.get(key));
        assertEquals(0, cache.size());
    }
}
