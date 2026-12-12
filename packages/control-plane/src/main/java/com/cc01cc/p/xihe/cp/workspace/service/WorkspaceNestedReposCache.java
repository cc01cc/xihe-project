package com.cc01cc.p.xihe.cp.workspace.service;

import com.cc01cc.p.xihe.cp.runtime.RuntimeCheckpointClient;
import org.springframework.stereotype.Component;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class WorkspaceNestedReposCache {
    static final Duration TTL = Duration.ofSeconds(30);
    public record Entry(Instant cachedAt, List<RuntimeCheckpointClient.NestedRepoItem> items) {}
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    public Optional<Entry> getFresh(String workspaceId) {
        Entry entry = entries.get(workspaceId);
        if (entry == null || entry.cachedAt().plus(TTL).isBefore(Instant.now())) {
            return Optional.empty();
        }
        return Optional.of(entry);
    }
    public void put(String workspaceId, List<RuntimeCheckpointClient.NestedRepoItem> items) {
        putAt(workspaceId, items, Instant.now());
    }
    void putAt(String workspaceId, List<RuntimeCheckpointClient.NestedRepoItem> items, Instant cachedAt) {
        entries.put(workspaceId, new Entry(cachedAt, List.copyOf(items)));
    }
    public void evict(String workspaceId) {
        entries.remove(workspaceId);
    }
}
