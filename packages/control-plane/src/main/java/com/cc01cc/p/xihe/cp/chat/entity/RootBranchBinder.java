package com.cc01cc.p.xihe.cp.chat.entity;

import java.util.function.Function;

public final class RootBranchBinder {
    private static volatile Function<String, String> rootBranchResolver;
    private RootBranchBinder() {
    }
    public static void register(Function<String, String> resolver) {
        rootBranchResolver = resolver;
    }
    public static String ensureRootBranchId(String sessionId) {
        Function<String, String> resolver = rootBranchResolver;
        if (resolver == null) {
            throw new IllegalStateException(
                    "RootBranchBinder is not initialized: BranchPathService is missing");
        }
        return resolver.apply(sessionId);
    }
}
