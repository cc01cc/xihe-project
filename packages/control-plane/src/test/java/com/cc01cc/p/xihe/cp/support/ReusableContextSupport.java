package com.cc01cc.p.xihe.cp.support;

public final class ReusableContextSupport {
    private static final ThreadLocal<String> THREAD_KEY = new ThreadLocal<>();
    private static final String REQUEST_ATTRIBUTE = "xh.test.database.key";
    private static volatile String activeKey;
    private ReusableContextSupport() {
    }
    public static void bind(String key) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("test database key must not be blank");
        }
        activeKey = key;
        THREAD_KEY.set(key);
    }
    public static void unbind() {
        THREAD_KEY.remove();
        activeKey = null;
    }
    public static String activeKey() {
        return activeKey;
    }
    public static String resolveKey() {
        String threadKey = THREAD_KEY.get();
        if (threadKey != null && !threadKey.isBlank()) {
            return threadKey;
        }
        String current = activeKey;
        return current != null && !current.isBlank() ? current : null;
    }
    public static String requestAttributeName() {
        return REQUEST_ATTRIBUTE;
    }
}
