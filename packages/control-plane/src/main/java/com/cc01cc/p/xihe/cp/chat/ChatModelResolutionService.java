package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

/**
 * PLAN-0642 T2.1 (D42-03): the runtime model resolution chain for an unbound Session.
 *
 * <p>Steps 2-5 of the frozen six-step chain (step 1, the public {@code ChatRequest.provider/model}
 * legacy hint, is intentionally ignored in this MVP: B-3 — "does the public wire hint apply to an
 * unbound Session" — is still pending user ruling, so the conservative default keeps today's
 * behaviour, i.e. the hint never decides anything and no wire/OpenAPI semantics change):</p>
 * <ol>
 *   <li>Session explicit binding (four columns complete; admission already validated the revision);</li>
 *   <li>the first enabled default-TO Agent principal {@code default_model_*};</li>
 *   <li>effective {@code model-config.profile} (workspace → user → instance via ConfigService);</li>
 *   <li>nothing resolved ⇒ 409 {@code LLM_NOT_CONFIGURED} (code reused per B-2 — no new code).</li>
 * </ol>
 *
 * <p>The result is written to {@code chat_runs} only; the Session's model columns are never written
 * back (D42-08 stop-write). Ambiguous multi-candidate connection resolution fails closed with the
 * same reused code instead of silently picking one.</p>
 */
@Service
public class ChatModelResolutionService {

    private static final Logger logger = LoggerFactory.getLogger(ChatModelResolutionService.class);

    /** The resolved model identity + connection pinned onto the Run. */
    public record Resolution(String provider, String model, String providerConnectionId,
                             Long connectionRevision, String source) {}

    private final AgentPrincipalService agentPrincipals;
    private final ConfigService configService;
    private final ApiRequestTemplateService apiRequestTemplates;

    public ChatModelResolutionService(AgentPrincipalService agentPrincipals,
                                      ConfigService configService,
                                      ApiRequestTemplateService apiRequestTemplates) {
        this.agentPrincipals = agentPrincipals;
        this.configService = configService;
        this.apiRequestTemplates = apiRequestTemplates;
    }

    /**
     * Resolve the model identity for one Run.
     *
     * <p>This is the single effective chain shared by Session creation, Chat readiness and the
     * durable Run admission: Session binding → default-TO Agent intent → workspace/user/instance
     * {@code model-config.profile}. It intentionally does not consult the Agent's instance-only
     * health cache.</p>
     *
     * @param session                 the locked Session row
     * @param primaryAgentPrincipalId the first enabled default-TO Agent's principal (may be null)
     */
    public Resolution resolve(Session session, String primaryAgentPrincipalId) {
        Resolution resolved = resolveOrNull(session, primaryAgentPrincipalId);
        if (resolved != null) {
            requireTargetConnection(resolved, primaryAgentPrincipalId);
            return resolved;
        }
        // Nothing resolvable — the reused code (B-2), no new error code.
        throw new CpApiException(HttpStatus.CONFLICT, "LLM_NOT_CONFIGURED",
                "No model resolved: set a default-TO agent default model or an effective model-config profile");
    }

    /**
     * Same chain as {@link #resolve(Session, String)}, but "no model configured anywhere" is
     * returned as {@code null} so the pre-submit readiness gate can answer 503 (the established
     * readiness contract) instead of flattening it into the admission-time 409. A malformed or
     * unusable configuration still throws its existing {@link CpApiException}; absence and bad
     * configuration are deliberately not conflated.
     */
    public Resolution resolveOrNull(Session session, String primaryAgentPrincipalId) {
        // Step 2: the Session's explicit override wins when complete (admission validated it).
        if (ApiRequestTemplateService.isModelBindingComplete(session)) {
            return new Resolution(session.getModelProvider(), session.getModelName(),
                    session.getProviderConnectionId(), session.getConnectionRevision(), "session");
        }
        // task-2197: a half-written Session bundle (provider/model without a connection) must not
        // refuse the send. Continue down the chain; the missing connection is an admission fact of
        // the target Run and lands there as a durable, target-scoped failure.

        // Step 3: the Agent principal's declared model intent.
        Resolution intent = resolveAgentIntentOrNull(session, primaryAgentPrincipalId);
        if (intent != null) {
            return intent;
        }

        // Step 4/5: effective model-config profile (workspace → user → instance).
        ConfigService.ResolvedLlmProfile profile =
                configService.resolveLlmProfile(UUID.fromString(session.getUserId()),
                        UUID.fromString(session.getWorkspaceId()));
        if (profile != null) {
            return new Resolution(profile.providerId(), profile.model(), profile.providerConnectionId(),
                    profile.connectionRevision(), "llm-profile");
        }

        return null;
    }

    /**
     * task-2197: per-target resolution for a multi-Agent TO round. The target's own declared model
     * wins over the Session-wide binding, so two Agents can answer through different connections;
     * a target with no resolvable model still falls through to the Session/profile chain. A failure
     * here belongs to that target only.
     */
    public Resolution resolveForTarget(Session session, String agentPrincipalId) {
        Resolution intent = resolveAgentIntentOrNull(session, agentPrincipalId);
        if (intent != null) {
            requireTargetConnection(intent, agentPrincipalId);
            return intent;
        }
        Resolution fallback = resolveOrNull(session, agentPrincipalId);
        if (fallback != null) {
            requireTargetConnection(fallback, agentPrincipalId);
        }
        return fallback;
    }

    /** Step 3 as a value: no usable principal intent means "this step does not apply". */
    private Resolution resolveAgentIntentOrNull(Session session, String agentPrincipalId) {
        if (agentPrincipalId == null || agentPrincipalId.isBlank()
                || !hasText(session.getWorkspaceId())) {
            return null;
        }
        AgentPrincipalService.DefaultModel intent = null;
        try {
            intent = agentPrincipals.defaultModel(UUID.fromString(agentPrincipalId),
                    UUID.fromString(session.getWorkspaceId()));
        } catch (CpApiException notBound) {
            // An Agent without an active workspace binding has no intent; the chain falls through to
            // the profile layer instead of failing here.
            logger.debug("[LIFECYCLE] service=cp event=model_resolution_principal_skipped "
                    + "principalId={} code={}", agentPrincipalId, notBound.getCode());
        }
        if (intent != null && hasText(intent.provider()) && hasText(intent.model())) {
            List<ProviderConnection> candidates = apiRequestTemplates.effectiveConnections(
                    session.getUserId(), session.getWorkspaceId(), intent.provider().trim());
            ProviderConnection connection = candidates != null && candidates.size() == 1
                    ? candidates.getFirst() : null;
            // task-2209: the source names WHY the connection half is empty, so admission can fail
            // this target with a readable code instead of a connection-less Run.
            String source = connection != null
                    ? "agent-principal"
                    : candidates == null || candidates.isEmpty()
                            ? "agent-principal-no-connection"
                            : "agent-principal-ambiguous";
            return new Resolution(intent.provider().trim(), intent.model().trim(),
                    connection == null ? null : connection.getId().toString(),
                    connection == null ? null : connection.getRevision(), source);
        }
        return null;
    }

    /**
     * task-2209: an Agent intent that names (provider, model) but has no unique usable connection
     * belongs to that target, not to the Session. Admission runs AFTER the user message has been
     * persisted, so this refusal is both durable and target-scoped; readiness
     * ({@link #resolveOrNull}) still returns the unresolved value so the message reaches admission.
     */
    private void requireTargetConnection(Resolution resolved, String agentPrincipalId) {
        if (hasText(resolved.providerConnectionId())) {
            return;
        }
        boolean missing = "agent-principal-no-connection".equals(resolved.source());
        boolean ambiguous = "agent-principal-ambiguous".equals(resolved.source());
        if (!missing && !ambiguous) {
            return;
        }
        String target = targetLabel(agentPrincipalId);
        if (ambiguous) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "PROVIDER_CONNECTION_AMBIGUOUS",
                    "TO target " + target + " matches multiple usable chat connections for provider '"
                            + resolved.provider() + "'; select one connection before sending");
        }
        throw new CpApiException(HttpStatus.BAD_REQUEST, "PROVIDER_REQUIRED",
                "TO target " + target + " has no usable chat connection for provider '"
                        + resolved.provider()
                        + "'; add or verify a connection for that Agent before sending");
    }

    /** The user-facing target identity: Agent name when known, id otherwise. */
    private String targetLabel(String agentPrincipalId) {
        if (!hasText(agentPrincipalId)) {
            return "unknown";
        }
        String name = agentPrincipals.readPrincipalName(agentPrincipalId);
        if (hasText(name)) {
            return "'" + name.trim() + "' (" + agentPrincipalId + ")";
        }
        return agentPrincipalId;
    }

    private static CpApiException rebindRequired(String message) {
        return new CpApiException(HttpStatus.CONFLICT, "API_TYPE_REBIND_REQUIRED", message)
                .withExtra(java.util.Map.of("reason", "partial_binding"));
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
