package com.cc01cc.p.xihe.cp.chat;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

@Component
@Order(20)
public class AutoReviewAnswerer implements ApprovalAnswerer {
    public static final String ID = "auto_review";
    public enum Tier {
        OFF
    }
    public static final Tier TIER = Tier.OFF;
    @Override
    public String id() {
        return ID;
    }
    @Override
    public Answer answer(Ask ask) {
        return Answer.unavailable("auto_review tier is off");
    }
}
