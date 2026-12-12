package com.cc01cc.p.xihe.cp.policy.guard;

import java.util.List;

final class ConstructorAutowireWhitelist {
    record Entry(String file, String reason, String owner, String reviewDate) {
    }
    static final List<Entry> ENTRIES = List.of();
    private ConstructorAutowireWhitelist() {
    }
}
