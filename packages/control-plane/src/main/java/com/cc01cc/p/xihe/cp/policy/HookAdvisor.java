package com.cc01cc.p.xihe.cp.policy;

public interface HookAdvisor {
    String kind();
    HookVerdict advise(HookInvocation invocation);
}
