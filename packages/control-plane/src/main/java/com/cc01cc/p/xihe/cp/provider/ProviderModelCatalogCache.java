package com.cc01cc.p.xihe.cp.provider;

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

@Component
public class ProviderModelCatalogCache {

    private static final long TTL_MILLIS = Duration.ofSeconds(60).toMillis();

    private final ConcurrentHashMap<Key, Entry> entries = new ConcurrentHashMap<>();
    private final LongSupplier clock;

    public ProviderModelCatalogCache() {
        this(System::currentTimeMillis);
    }

    ProviderModelCatalogCache(LongSupplier clock) {
        this.clock = clock;
    }

    public List<ProviderModelDescriptor> get(Key key) {
        Entry entry = entries.get(key);
        if (entry == null) {
            return null;
        }
        if (entry.expiresAtMillis() <= clock.getAsLong()) {
            entries.remove(key, entry);
            return null;
        }
        return entry.models();
    }

    public void put(Key key, List<ProviderModelDescriptor> models) {
        entries.put(key, new Entry(
                clock.getAsLong() + TTL_MILLIS, List.copyOf(models)));
    }

    public void invalidate(UUID connectionId) {
        entries.keySet().removeIf(key -> key.connectionId().equals(connectionId));
    }

    int size() {
        return entries.size();
    }

    public record Key(UUID connectionId, long revision, String fingerprint) {
    }

    private record Entry(long expiresAtMillis, List<ProviderModelDescriptor> models) {
    }
}
