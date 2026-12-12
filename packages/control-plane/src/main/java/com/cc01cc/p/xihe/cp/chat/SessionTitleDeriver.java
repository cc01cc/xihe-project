package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class SessionTitleDeriver {
    private static final Logger logger = LoggerFactory.getLogger(SessionTitleDeriver.class);
    public boolean applyToFirstMessage(Session session, String content) {
        if (session == null || !SessionTitleRule.isDefaultTitle(session.getTitle())) {
            return false;
        }
        String derived = SessionTitleRule.derive(content);
        if (derived.isEmpty()) {
            return false;
        }
        session.setTitle(derived);
        logger.info("[LIFECYCLE] service=cp event=session_title_derived sessionId={} source=rule units={}",
                session.getId(), derived.codePointCount(0, derived.length()));
        return true;
    }
}
