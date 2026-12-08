package com.cc01cc.p.xihe.cp.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * task-1927: the two thresholds of automatic candidate promotion, declared once.
 *
 * <p>D-1927 keeps promotion <b>off by default</b>: a candidate becomes active only through an
 * explicit user/admin action, or through the low-risk rule below. The rule is deliberately
 * claimable by configuration rather than hard-coded: a deployment that wants "high-confidence
 * candidates become active" sets the threshold, and a deployment that does not leaves the switch
 * off. Both the switch and the threshold are deploy-time settings ({@code cp.memory.promotion.*}),
 * so a test or a product decision can move them without a code change.</p>
 *
 * <p>The rule has a second half that is not a number: only a candidate that carries provenance
 * refs and is not sensitive is eligible. That is enforced in the service, not here, because it is a
 * safety property rather than a tuning knob.</p>
 */
@Component
@ConfigurationProperties(prefix = "cp.memory.promotion")
public class AgentMemoryPromotionProperties {

    /** Off by default: no candidate promotes itself without an explicit human action. */
    private boolean lowRiskEnabled = false;

    /** A candidate must reach this confidence for the low-risk rule to consider it. */
    private float minimumConfidence = 0.95f;

    /** A confidence outside 0..1 is a configuration error, not a silently clamped value. */
    public boolean isLowRiskEnabled() {
        return lowRiskEnabled;
    }

    public void setLowRiskEnabled(boolean lowRiskEnabled) {
        this.lowRiskEnabled = lowRiskEnabled;
    }

    public float getMinimumConfidence() {
        return minimumConfidence;
    }

    public void setMinimumConfidence(float minimumConfidence) {
        if (Float.isNaN(minimumConfidence) || minimumConfidence < 0f || minimumConfidence > 1f) {
            throw new IllegalArgumentException(
                    "cp.memory.promotion.minimum-confidence must be within 0..1");
        }
        this.minimumConfidence = minimumConfidence;
    }
}
