package com.cc01cc.p.xihe.cp.policy.guard;

import java.util.List;

final class OutwardRoleVocabularyWhitelist {
    record Entry(String file, String pattern, int allowed, String reason, String owner,
            String reviewDate) {
    }
    static final List<Entry> ENTRIES = List.of();
    private OutwardRoleVocabularyWhitelist() {
    }
}
