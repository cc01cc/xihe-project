package com.cc01cc.p.xihe.cp.trigger;

/** Result contract shared by consumer-owned trigger action ports. */
public record TriggerActionPortResult(Status status, String resultRef, String code, String detail) {

    public enum Status {
        SUCCEEDED,
        TARGET_GONE,
        RETRYABLE,
        DEAD_LETTER
    }

    public static TriggerActionPortResult succeeded(String resultRef) {
        return new TriggerActionPortResult(Status.SUCCEEDED, resultRef, null, null);
    }

    public static TriggerActionPortResult targetGone(String detail) {
        return new TriggerActionPortResult(Status.TARGET_GONE, null, null, detail);
    }

    public static TriggerActionPortResult retryable(String code, String detail) {
        return new TriggerActionPortResult(Status.RETRYABLE, null, code, detail);
    }

    public static TriggerActionPortResult deadLetter(String code, String detail) {
        return new TriggerActionPortResult(Status.DEAD_LETTER, null, code, detail);
    }

    public static TriggerActionPortResult from(Status status, String resultRef,
                                               String code, String detail) {
        return new TriggerActionPortResult(status, resultRef, code, detail);
    }
}
