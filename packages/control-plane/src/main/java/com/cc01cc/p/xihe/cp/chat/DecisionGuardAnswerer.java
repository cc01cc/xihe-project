package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.trigger.DecisionGuardAsk;
import com.cc01cc.p.xihe.cp.trigger.DecisionGuardGrant;
import com.cc01cc.p.xihe.cp.trigger.DecisionGuardGrantReader;
import com.cc01cc.p.xihe.cp.trigger.DecisionGuardPolicy;
import com.cc01cc.p.xihe.cp.trigger.DecisionGuardProfileStore;
import com.cc01cc.p.xihe.cp.trigger.DecisionGuardRecord;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * task-1913: the decision-guard answerer on the existing approval ask seam.
 *
 * <p>It answers an already-evaluated {@code ask}, never widens upstream policy, and may only
 * ALLOW/DENY on behalf of a user who explicitly granted {@code DECIDE_ON_BEHALF}. Every other
 * case defers: no grant, no enabled profile, out of scope, irreversible, credential / permission
 * / delete / cross-user, below confidence, or any failure. The rule lives once in
 * {@link DecisionGuardPolicy}; this class only supplies the server-derived facts.</p>
 *
 * <p>Per {@link ApprovalAnswerer}'s contract this class is side-effect free: the decision-record row is
 * written by the caller that applies the outcome. It also sits after {@link UserAnswerer}, so
 * the human stays first and the guard only speaks when the human answerer deferred.</p>
 */
@Component
@Order(30)
public class DecisionGuardAnswerer implements ApprovalAnswerer {

    /** Audit id and chain position identifier of the decision guard. */
    public static final String ID = "decision_guard";

    private final DecisionGuardGrantReader grants;
    private final DecisionGuardProfileStore profiles;

    public DecisionGuardAnswerer(DecisionGuardGrantReader grants,
                                 DecisionGuardProfileStore profiles) {
        this.grants = grants;
        this.profiles = profiles;
    }

    @Override
    public String id() {
        return ID;
    }

    /**
     * {@link Ask} deliberately carries no identity (raw arguments never travel to answerers),
     * so this seam cannot name the represented user. The guard abstains here; the delegated path
     * runs through {@link #evaluate(DecisionGuardAsk)}, which owns the server-derived identity.
     */
    @Override
    public Answer answer(Ask ask) {
        return Answer.defer("no server-derived represented user on this ask");
    }

    /**
     * The identity-carrying evaluation of the decision path. Pure: no audit and no decision-record write
     * here — the caller applies the outcome and records it (see {@code ApprovalAnswerer}).
     */
    public DecisionGuardRecord.Decision evaluate(DecisionGuardAsk ask) {
        if (ask == null || ask.representedUserId() == null || ask.guardPrincipalId() == null) {
            throw new IllegalArgumentException("server-derived represented user is required");
        }
        UUID represented = ask.representedUserId();
        DecisionGuardGrant grant = grants
                .grantFor(ask.guardPrincipalId(), ask.eventType(), ask.workspaceId(), represented)
                .orElse(null);
        DecisionGuardProfileStore.ProfileRow profile = profiles
                .enabledProfileFor(ask.guardPrincipalId(), represented);
        List<String> basis = new ArrayList<>();
        if (grant != null) {
            basis.add(grant.basisRef());
        }
        if (profile != null) {
            basis.add("profile:" + profile.id());
        }
        basis.add("policy:decision_guard.v1");
        DecisionGuardPolicy.Facts facts = new DecisionGuardPolicy.Facts(
                represented.toString(),
                ask.subjectUserId(),
                ask.actionClass(),
                ask.tool(),
                grant != null,
                profile != null,
                profile == null ? 0.0 : profile.confidenceValue(),
                DecisionGuardPolicy.DEFAULT_MIN_CONFIDENCE,
                profile == null ? List.of()
                        : profile.allowedActionClasses().stream().toList(),
                preferenceList(profile, "denyActionClasses"),
                basis);
        return DecisionGuardPolicy.evaluate(facts).decision();
    }

    /** A user deny preference; an absent profile denies nothing. */
    private static List<String> preferenceList(DecisionGuardProfileStore.ProfileRow profile,
                                               String key) {
        if (profile == null || profile.preferencesJson() == null) {
            return List.of();
        }
        var node = com.cc01cc.p.xihe.cp.event.TriggerJson
                .readObject(profile.preferencesJson());
        if (!node.has(key) || !node.path(key).isArray()) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        node.path(key).forEach(item -> values.add(item.asText()));
        return values;
    }
}
