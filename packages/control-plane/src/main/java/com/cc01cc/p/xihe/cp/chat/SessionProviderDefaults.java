package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * 2026-11-04 P0（task-24）：新会话的 provider 绑定默认值解析，唯一权威点。
 *
 * <p>背景：UI 建会话只发 {@code {agentPrincipalId, title}}，而 CP 以前对"三件套全空"的创建
 * 请求不补默认值，于是落一条"裸会话"（provider/model/connection/template 全 NULL），首次发消息
 * 被 {@code ApiRequestTemplateService.admissionSnapshot} 以 409 {@code API_TYPE_REBIND_REQUIRED}
 * 拦下。会话本身允许以“未绑定连接”状态存在；本类的 {@link #resolve} 仍给
 * {@code bind-defaults} 等显式补绑路径提供 fail-closed 语义，创建路径使用
 * {@link #resolveOrNull} 并把连接缺失延迟到目标 Agent 的发送/运行 admission。</p>
 *
 * <p>解析顺序（显式传值优先，只有三件套全空时才走到这里）：</p>
 * <ol>
 *   <li><b>agent 主体默认</b>：{@code AgentPrincipal.defaultModelProvider/defaultModelName}
 *       —— 落实 2026-11-04 裁定「模型由 agent 主体 / 连接配置决定」；这里返回的是<b>目标意图</b>，
 *       不是会话级连接绑定。连接由目标 Run 的准入链解析，模板由创建路径单独钉住；</li>
 *   <li><b>生效 model-config profile</b>：{@code ConfigService.resolveLlmProfile}
 *       （workspace → user → instance 整层解析，并解析到具体 ready 连接 + revision）；</li>
 *   <li>两者都没有 ⇒ {@link #resolveOrNull} 返回 {@code null}；显式补绑路径再转换 400
 *       {@code PROVIDER_REQUIRED}。</li>
 * </ol>
 *
 * <p>profile 存在但解析不到可用连接时，沿用 {@code ConfigService} 既有的 409
 * {@code LLM_PROFILE_CONFLICT} —— 那是"配置错"而不是"没配置"，不该被压平成 400。</p>
 */
@Service
public class SessionProviderDefaults {

    /** Resolved default binding. {@code providerConnectionId} is null for an agent-intent default. */
    public record Defaults(String modelProvider, String modelName, String providerConnectionId,
                           String source) {}

    private final AgentPrincipalService agentPrincipalService;
    private final ConfigService configService;

    public SessionProviderDefaults(AgentPrincipalService agentPrincipalService,
                                   ConfigService configService) {
        this.agentPrincipalService = agentPrincipalService;
        this.configService = configService;
    }

    @Transactional(readOnly = true)
    public Defaults resolve(String userId, String workspaceId, String agentPrincipalId) {
        Defaults resolved = resolveOrNull(userId, workspaceId, agentPrincipalId);
        if (resolved != null) {
            return resolved;
        }
        throw new CpApiException(HttpStatus.BAD_REQUEST, "PROVIDER_REQUIRED",
                "No provider binding: set an agent default model or an effective model-config profile"
                        + " before binding a session");
    }

    /**
     * Creation-safe variant: “no default configured” is a legal unbound Session, not a failed create.
     * A malformed profile still propagates its conflict because that is a configuration fault, not
     * the absence of a binding.
     */
    @Transactional(readOnly = true)
    public Defaults resolveOrNull(String userId, String workspaceId, String agentPrincipalId) {
        // D-687 (workspaceless sessions): the agent-default source is a WORKSPACE-layer default
        // (AgentPrincipalService.defaultModel requires an active workspace binding, D-49). With no
        // workspace it is explicitly not applicable — skip it instead of relaxing that binding gate;
        // the user -> instance model-config profile below remains the only default source.
        //
        // task-1412: the SAME "not applicable" verdict holds for a MISSING agent principal. The old
        // ternary only asked the workspace half, so a workspace-bound Session without a default-TO Agent
        // participant carried a null id into defaultModel -> requireActivePrincipal -> JPA
        // findById(null). Spring Data rejects that with an IllegalArgumentException that the controller
        // does not catch (it only catches CpApiException), so the endpoint answered 500 — the exact
        // opposite of the documented "null means no agent default, so the chain falls through to the
        // effective model-config profile and then fails closed with PROVIDER_REQUIRED". A blank id is a
        // property of the caller, never a value to pass on: both ids are checked here, and the strict
        // parser below makes it impossible for a null to reach a JPA lookup even if a future caller
        // forgets the guard.
        AgentPrincipalService.DefaultModel agentDefault = hasText(workspaceId) && hasText(agentPrincipalId)
                ? agentPrincipalService.defaultModel(
                        requireUuid(agentPrincipalId, "agentPrincipalId"),
                        requireUuid(workspaceId, "workspaceId"))
                : null;
        if (agentDefault != null && hasText(agentDefault.provider()) && hasText(agentDefault.model())) {
            // task-2209: the agent default is a target intent, not a Session binding. A Session-wide
            // connection here would override every other TO target in the same conversation.
            return new Defaults(agentDefault.provider().trim(), agentDefault.model().trim(), null,
                    "agent-principal");
        }
        ConfigService.ResolvedLlmProfile profile =
                configService.resolveLlmProfile(optionalUuid(userId), optionalUuid(workspaceId));
        if (profile != null) {
            return new Defaults(profile.providerId(), profile.model(), profile.providerConnectionId(),
                    "llm-profile");
        }
        return null;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    /**
     * For an id that is ABOUT TO BE LOOKED UP (JPA {@code findById}). A missing id is a caller bug, so
     * it answers 400 {@code INVALID_REQUEST} in place instead of returning null and letting Spring Data
     * turn it into an unhandled 500 (task-1412). Callers that legitimately have "no such layer" use
     * {@link #optionalUuid(String)} instead.
     */
    private static UUID requireUuid(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    field + " is required");
        }
        return parse(value);
    }

    /**
     * For an id whose absence is a meaningful "this layer does not apply" (D-687 workspaceless Sessions,
     * the user -> instance profile chain). Null here is consumed by {@code ConfigService}, which tests
     * the id before querying — it never becomes a JPA lookup key.
     */
    private static UUID optionalUuid(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return parse(value);
    }

    private static UUID parse(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Malformed id: " + value);
        }
    }
}
