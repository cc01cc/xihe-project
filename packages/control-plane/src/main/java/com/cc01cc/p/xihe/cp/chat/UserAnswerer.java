package com.cc01cc.p.xihe.cp.chat;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

@Component
@Order(10)
public class UserAnswerer implements ApprovalAnswerer {
    public static final String ID = "user";
    @Override
    public String id() {
        return ID;
    }
    @Override
    public Answer answer(Ask ask) {
        return Answer.defer("user decision required");
    }
}
