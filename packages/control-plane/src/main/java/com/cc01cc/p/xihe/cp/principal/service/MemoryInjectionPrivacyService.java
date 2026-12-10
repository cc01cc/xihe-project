package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.principal.repository.MemoryRefRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Locale;
import java.util.UUID;

/**
 * task-1931: the per-user memory injection opt-out.
 *
 * <p>The setting is stored in the existing {@code user-preference} config domain, at the user
 * layer. No table is invented and no consent row is reinterpreted: the consent table grants
 * per-resource body reads, while this switch is the data subject's own blanket decision about
 * automatic injection.</p>
 *
 * <p>Fail-closed read: an unreadable config chain (or a caller without a user id) is treated as
 * "opted out" for the user partitions. Agent-private memory is unaffected.</p>
 */
@Service
public class MemoryInjectionPrivacyService {

    private static final Logger logger = LoggerFactory.getLogger(MemoryInjectionPrivacyService.class);

    public static final String DOMAIN = "user-preference";
    public static final String KEY = "memoryInjectionOptOut";

    /** Textual values, because the config store is a flat string map at every layer. */
    public static final String OPT_OUT_ON = "true";
    public static final String OPT_OUT_OFF = "false";

    private final ConfigService configService;
    private final MemoryRefRepository refs;

    public MemoryInjectionPrivacyService(ConfigService configService, MemoryRefRepository refs) {
        this.configService = configService;
        this.refs = refs;
    }

    /**
     * Is automatic injection of this user's {@code user}/{@code agent_user} memory switched off?
     *
     * <p>A missing value means the default: opt-in is not invented here, but the current product
     * has no user-facing opt-out writer yet, so absence must keep the historical
     * "agent-private-only injection" behaviour. The user partition is additionally gated by a
     * verified acting-user context, which is what keeps this switch from being the only boundary.</p>
     */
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

    /** Agent-private memory is never governed by the user's opt-out. */
    public boolean allowsAgentPrivate() {
        return true;
    }

    /** task-1931 requirement 3: sensitive kinds need an explicit per-row injectable marker. */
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

    /**
     * Rows are admitted only when the row itself says {@code injectable=true}. A sensitive row
     * additionally needs at least one provenance ref: the kind alone is not consent to inject it.
     * The repository predicate already applies {@code injectable=true}; keeping the check here as
     * well makes the rule visible to callers that read rows through another path.
     */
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
