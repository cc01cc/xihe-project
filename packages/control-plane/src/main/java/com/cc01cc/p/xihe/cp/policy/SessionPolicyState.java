package com.cc01cc.p.xihe.cp.policy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

@Component
public class SessionPolicyState {
    public static final Set<String> MODES = Set.of(
            LayeredPolicyResolver.MODE_MANUAL,
            LayeredPolicyResolver.MODE_AUTO);
    static final Duration TTL = Duration.ofHours(12);
    static final int MAX_GRANTS_PER_SESSION = 64;
    private static final long SWEEP_INTERVAL = 64;
    public record Grant(String argumentsHash, String tool, String modeAtGrant, long policyRevision,
                        int sandboxGeneration, Instant grantedAt) {}
    public record Entry(List<PolicyRule> rules, List<Grant> grants, Instant updatedAt) {
        public Entry {
            rules = rules == null ? List.of() : List.copyOf(rules);
            grants = grants == null ? List.of() : List.copyOf(grants);
        }
    }
    private final Map<String, Entry> sessions = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong seq = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong accesses = new java.util.concurrent.atomic.AtomicLong();
    private final Duration ttl;
    public SessionPolicyState() {
        this(TTL);
    }
    SessionPolicyState(Duration ttl) {
        this.ttl = ttl;
    }
    public List<PolicyRule> rulesOf(String sessionId) {
        return snapshot(sessionId).map(Entry::rules).orElse(List.of());
    }
    public Optional<Entry> snapshot(String sessionId) {
        return Optional.ofNullable(live(sessionId));
    }
    public void addRule(String sessionId, PolicyRule rule) {
        if (sessionId == null || sessionId.isBlank() || rule == null) {
            return;
        }
        sessions.compute(sessionId, (key, existing) -> {
            List<PolicyRule> rules = new java.util.ArrayList<>(existing == null ? List.of() : existing.rules());
            rules.add(new PolicyRule(rule.actionClass(), rule.resource(), rule.effect(),
                    rule.priority(), rule.locked(), seq.getAndIncrement()));
            return new Entry(List.copyOf(rules),
                    existing == null ? List.of() : existing.grants(), Instant.now());
        });
    }
    public void addGrant(String sessionId, Grant grant) {
        if (sessionId == null || sessionId.isBlank() || grant == null
                || grant.argumentsHash() == null || grant.argumentsHash().isBlank()
                || grant.tool() == null || grant.tool().isBlank()
                || grant.grantedAt() == null) {
            return;
        }
        sessions.compute(sessionId, (key, existing) -> {
            List<Grant> grants = new java.util.ArrayList<>(existing == null ? List.of() : existing.grants());
            grants.removeIf(item -> grant.tool().equals(item.tool())
                    && grant.argumentsHash().equals(item.argumentsHash()));
            grants.add(grant);
            if (grants.size() > MAX_GRANTS_PER_SESSION) {
                grants = new java.util.ArrayList<>(
                        grants.subList(grants.size() - MAX_GRANTS_PER_SESSION, grants.size()));
            }
            return new Entry(existing == null ? List.of() : existing.rules(), grants, Instant.now());
        });
    }
    public Optional<Grant> grantOf(String sessionId, String tool, String argumentsHash) {
        if (tool == null || argumentsHash == null) {
            return Optional.empty();
        }
        Entry entry = live(sessionId);
        if (entry == null) {
            return Optional.empty();
        }
        List<Grant> grants = entry.grants();
        for (int i = grants.size() - 1; i >= 0; i--) {
            Grant grant = grants.get(i);
            if (tool.equals(grant.tool()) && argumentsHash.equals(grant.argumentsHash())) {
                return Optional.of(grant);
            }
        }
        return Optional.empty();
    }
    public void clear(String sessionId) {
        if (sessionId != null) {
            sessions.remove(sessionId);
        }
    }
    int size() {
        return sessions.size();
    }
    private Entry live(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        if (accesses.incrementAndGet() % SWEEP_INTERVAL == 0) {
            sweepExpired();
        }
        Entry entry = sessions.get(sessionId);
        if (entry == null) {
            return null;
        }
        if (entry.updatedAt().isBefore(Instant.now().minus(ttl))) {
            sessions.remove(sessionId, entry);
            return null;
        }
        return entry;
    }
    private void sweepExpired() {
        Instant cutoff = Instant.now().minus(ttl);
        sessions.entrySet().removeIf(entry -> entry.getValue().updatedAt().isBefore(cutoff));
    }
}
