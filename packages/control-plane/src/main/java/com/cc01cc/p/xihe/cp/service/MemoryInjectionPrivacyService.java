package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.entity.AgentMemory;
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

    public static final String DOMAIN = "user-preference";
    public static final String KEY = "memoryInjectionOptOut";

    /** Textual values, because the config store is a flat string map at every layer. */
    public static final String OPT_OUT_ON = "true";
    public static final String OPT_OUT_OFF = "false";

    private final ConfigService configService;

    public MemoryInjectionPrivacyService(ConfigService configService) {
        this.configService = configService;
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
     * Sensitive rows are admitted only when the row itself says {@code injectable=true}. The
     * repository predicate already applies that flag, so a sensitive row that reached here is
     * explicitly injectable; this method keeps the rule in one place for callers that read rows
     * through another path.
     */
    public static boolean mayInjectKind(AgentMemory memory) {
        if (memory == null) {
            return false;
        }
        return !isSensitiveKind(memory) || memory.isInjectable();
    }
}
