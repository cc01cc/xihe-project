package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.policy.entity.PolicyRevisionEntity;
import com.cc01cc.p.xihe.cp.policy.repository.PolicyRevisionRepository;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.stereotype.Component;

@Component
public class PolicyRevision {
    public static final long ABSENT = Long.MIN_VALUE;
    private final PolicyRevisionRepository counter;
    private final PolicyVersion version;
    private final AtomicReference<Cached> cache = new AtomicReference<>();
    public PolicyRevision(PolicyRevisionRepository counter, PolicyVersion version) {
        this.counter = counter;
        this.version = version;
    }
    public long current() {
        long currentVersion = version.current();
        Cached cached = cache.get();
        if (cached != null && cached.version() == currentVersion) {
            return cached.revision();
        }
        long revision = load();
        cache.set(new Cached(currentVersion, revision));
        return revision;
    }
    public void bump() {
        int updated = counter.bump(PolicyRevisionEntity.SINGLETON_ID, Instant.now());
        if (updated != 1) {
            throw new IllegalStateException("policy_revision counter row is missing; mutation aborted");
        }
        version.bump();
    }
    private long load() {
        return counter.currentSeq(PolicyRevisionEntity.SINGLETON_ID).orElse(ABSENT);
    }
    private record Cached(long version, long revision) {}
}
