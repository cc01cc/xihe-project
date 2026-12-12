package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class DelegationChainConfig {
    @Bean
    public DelegationChainWalker delegationChainWalker(SessionRepository sessionRepository,
                                                       ChatRunRepository chatRunRepository,
                                                       SessionParticipantRepository participantRepository) {
        return new DelegationChainWalker(sessionRepository, chatRunRepository, participantRepository);
    }
}
