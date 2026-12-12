package com.cc01cc.p.xihe.cp.policy;

import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;

@Component
public class PolicyVersion {
    private final AtomicLong version = new AtomicLong();
    public long current() {
        return version.get();
    }
    public void bump() {
        version.incrementAndGet();
    }
}
