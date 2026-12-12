package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.principal.repository.MemoryRefRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import java.util.Locale;
import java.util.UUID;

@Service
public class MemoryInjectionPrivacyService {
    private static final Logger logger = LoggerFactory.getLogger(MemoryInjectionPrivacyService.class);
    public static final String DOMAIN = "user-preference";
    public static final String KEY = "memoryInjectionOptOut";
    public static final String OPT_OUT_ON = "true";
    public static final String OPT_OUT_OFF = "false";
    private final ConfigService configService;
    private final MemoryRefRepository refs;
    public MemoryInjectionPrivacyService(ConfigService configService, MemoryRefRepository refs) {
        this.configService = configService;
        this.refs = refs;
    }
    public boolean optedOut(UUID userId) {
        if (userId == null) {
            return true;
        }
        try {
            String value = configService.resolve(DOMAIN, KEY, userId, null);
            return value != null && OPT_OUT_ON.equals(value.trim().toLowerCase(Locale.ROOT));
        } catch (RuntimeException unreadable) {
            logger.warn("memory injection opt-out is unreadable; failing closed for user partitions",
                    unreadable);
            return true;
        }
    }
    public boolean allowsAgentPrivate() {
        return true;
    }
    public static boolean isSensitiveKind(AgentMemory memory) {
        if (memory == null) {
            return true;
        }
        String kind = memory.getMemoryKind();
        return AgentMemory.MEMORY_KIND_CREDENTIAL.equals(kind)
                || AgentMemory.MEMORY_KIND_PERMISSION.equals(kind)
                || AgentMemory.MEMORY_KIND_IDENTITY.equals(kind)
                || AgentMemory.MEMORY_KIND_PRIVATE_NOTE.equals(kind);
    }
    public boolean mayInject(AgentMemory memory) {
        if (memory == null || !memory.isInjectable()) {
            return false;
        }
        if (!isSensitiveKind(memory)) {
            return true;
        }
        return memory.getId() != null && refs.countByMemoryId(memory.getId()) > 0;
    }
}
