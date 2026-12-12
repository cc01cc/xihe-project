package com.cc01cc.p.xihe.cp.provider.service;

import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.config.entity.ConfigAuditEntity;
import com.cc01cc.p.xihe.cp.config.entity.ConfigEntity;
import com.cc01cc.p.xihe.cp.config.repository.ConfigAuditRepository;
import com.cc01cc.p.xihe.cp.config.repository.ConfigJpaRepository;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;

/** Layer access checks and layer-scoped config reads. */
final class ApiRequestTemplateAccessSupport {
    private static final Logger logger = LoggerFactory.getLogger(ApiRequestTemplateService.class);
    private final ApiRequestTemplateService owner;
    private final ConfigJpaRepository configs;
    private final ConfigAuditRepository audits;
    private final EntityManager em;
    private final ObjectMapper json;
    private final org.springframework.beans.factory.ObjectProvider<WorkspaceService> workspaces;
    private final RequesterAuthority requesterAuthority;

    ApiRequestTemplateAccessSupport(ApiRequestTemplateService owner, ConfigJpaRepository configs,
                                    ConfigAuditRepository audits, EntityManager em, ObjectMapper json,
                                    org.springframework.beans.factory.ObjectProvider<WorkspaceService> workspaces,
                                    RequesterAuthority requesterAuthority) {
        this.owner = owner;
        this.configs = configs;
        this.audits = audits;
        this.em = em;
        this.json = json;
        this.workspaces = workspaces;
        this.requesterAuthority = requesterAuthority;
    }
    boolean canReadInstanceContent() {
        return holdsInstanceAtom(ToolFaceRegistry.ACTION_READ_INSTANCE_CONTENT);
    }
    boolean canWriteInstanceContent() {
        return holdsInstanceAtom(ToolFaceRegistry.ACTION_WRITE_INSTANCE_CONTENT);
    }
    boolean canManageAnyTemplateLayer() {
        return canReadInstanceContent() || canWriteInstanceContent();
    }
    boolean holdsInstanceAtom(String actionClass) {
        String actor = TenantContext.getUserId();
        if (actor == null) {
            return false;
        }
        try {
            return requesterAuthority.holdsActionAtom(UUID.fromString(actor), actionClass, null);
        } catch (IllegalArgumentException invalidActor) {
            return false;
        }
    }
    void access(String layer, UUID user, UUID workspace, boolean write) {
        String actor = TenantContext.getUserId();
        if (actor == null) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED", "Authentication required");
        }
        switch (layer) {
            case "instance" -> {
                if (write && !canWriteInstanceContent()) {
                    throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Instance writes require admin");
                }
            }
            case "user" -> {
                if (user == null || (!actor.equals(user.toString())
                        && !(write ? canWriteInstanceContent() : canReadInstanceContent()))) {
                    throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "User scope is not accessible");
                }
            }
            case "workspace" -> {
                if (workspace == null) {
                    throw ApiRequestTemplateService.invalid("workspaceId is required");
                }
                workspaces.getObject().requireAccessibleWorkspace(workspace.toString(), actor);
                if (write) {
                    String role = TenantContext.getWorkspaceRole();
                    if (!canManageAnyTemplateLayer() && !(workspace.toString().equals(TenantContext.getWorkspaceId())
                            && WorkspaceRole.canWrite(role))) {
                        throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Workspace editor permission required");
                    }
                }
            }
            case "workspace-default" -> {
                if (write && !holdsInstanceAtom(
                        ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_DEFAULT_CONFIG)) {
                    throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                            "Workspace default writes require MANAGE_WORKSPACE_DEFAULT_CONFIG");
                }
            }
            default -> throw ApiRequestTemplateService.invalid("Unknown config layer");
        }
    }
    public Map<String, String> readLayer(String layer, UUID user, UUID workspace) {
        access(layer, user, workspace, false);
        Map<String, String> result = raw(layer, user, workspace);
        ArrayNode templates = this.owner.builtinSupport.array(result.getOrDefault("templates", "[]"));
        if (layer.equals("instance")) {
            if (!canReadInstanceContent()) {
                result.clear();
                ArrayNode visible = json.createArrayNode();
                for (JsonNode template : templates) {
                    if (template.path("status").asText().equals("published")) {
                        visible.add(template);
                    }
                }
                templates = visible;
            }
            for (JsonNode builtin : owner.builtins()) {
                int kept = -1;
                for (int i = 0; i < templates.size(); i++) {
                    JsonNode item = templates.get(i);
                    if (item.path("id").equals(builtin.path("id"))
                            && item.path("version").asInt() == builtin.path("version").asInt()) {
                        kept = i;
                        break;
                    }
                }
                if (kept >= 0) {
                    templates.set(kept, builtin);
                } else {
                    templates.add(builtin);
                }
            }
        }
        result.put("templates", this.owner.builtinSupport.write(templates));
        return result;
    }
    List<ConfigEntity> rows(String layer, UUID user, UUID workspace) {
        return switch (layer) {
            case "instance" -> configs.findByLayerAndDomain(layer, ApiRequestTemplateService.DOMAIN);
            case "workspace-default" -> configs.findByLayerAndDomain(layer, ApiRequestTemplateService.DOMAIN);
            case "user" -> configs.findByUserIdAndDomain(user, ApiRequestTemplateService.DOMAIN);
            case "workspace" -> configs.findByWorkspaceIdAndDomain(workspace, ApiRequestTemplateService.DOMAIN);
            default -> throw ApiRequestTemplateService.invalid("Unknown config layer");
        };
    }
    Map<String, String> raw(String layer, UUID user, UUID workspace) {
        Map<String, String> result = new LinkedHashMap<>();
        for (ConfigEntity row : rows(layer, user, workspace)) {
            result.put(row.getConfigKey(), row.getConfigValue());
        }
        return result;
    }
    Set<String> connectionIds(Map<String, String> entries) {
        Set<String> ids = new TreeSet<>();
        for (String key : List.of("connectionDefaultTemplates", "providerModelBindings")) {
            this.owner.builtinSupport.object(entries.getOrDefault(key, "{}")).propertyNames().forEach(id -> {
                ApiRequestTemplateBuiltinSupport.uuid(id);
                ids.add(id);
            });
        }
        return ids;
    }
    static UUID requireConnectionId(String id) {
        if (id == null || id.isBlank()) {
            throw ApiRequestTemplateService.invalid("providerConnectionId must be a UUID");
        }
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException notAUuid) {
            throw ApiRequestTemplateService.invalid("providerConnectionId must be a UUID");
        }
    }
    void lockScope(String layer, UUID user, UUID workspace) {
        String owner = layer + ":" + (layer.equals("user") ? user : layer.equals("workspace") ? workspace : "instance") + ":" + ApiRequestTemplateService.DOMAIN;
        if (em.getEntityManagerFactory().getProperties().getOrDefault("hibernate.dialect", "").toString().contains("PostgreSQL")
                || em.getEntityManagerFactory().unwrap(org.hibernate.engine.spi.SessionFactoryImplementor.class).getJdbcServices().getDialect()
                instanceof org.hibernate.dialect.PostgreSQLDialect) {
            em.createNativeQuery("SELECT pg_advisory_xact_lock(hashtextextended(:owner, 0))")
                    .setParameter("owner", owner).getSingleResult();
        }
        for (ConfigEntity row : rows(layer, user, workspace).stream()
                .sorted(Comparator.comparing(ConfigEntity::getConfigKey)).toList()) {
            em.lock(row, LockModeType.PESSIMISTIC_WRITE);
            em.refresh(row);
        }
    }
    void save(String layer, UUID user, UUID workspace, String key, String value, String actor) {
        save(layer, user, workspace, key, value, actor, null);
    }
    void save(String layer, UUID user, UUID workspace, String key, String value, String actor,
            String atomSource) {
        ConfigEntity row = rows(layer, user, workspace).stream().filter(r -> r.getConfigKey().equals(key))
                .findFirst().orElseGet(() -> {
                    ConfigEntity created = new ConfigEntity();
                    created.setLayer(layer);
                    created.setUserId(layer.equals("user") ? user : null);
                    created.setWorkspaceId(layer.equals("workspace") ? workspace : null);
                    created.setDomain(ApiRequestTemplateService.DOMAIN);
                    created.setConfigKey(key);
                    return created;
                });
        String previous = row.getConfigValue();
        row.setConfigValue(value);
        row.setUpdatedBy(actor == null ? "internal-service" : actor);
        configs.saveAndFlush(row);
        ConfigAuditEntity audit = new ConfigAuditEntity();
        audit.setConfigId(row.getId().toString());
        audit.setLayer(layer);
        audit.setDomain(ApiRequestTemplateService.DOMAIN);
        audit.setConfigKey(key);
        audit.setOldValue(ApiRequestTemplateBuiltinSupport.auditHash(previous));
        audit.setNewValue(ApiRequestTemplateBuiltinSupport.auditHash(value));
        audit.setChangedBy(actor == null ? "internal-service" : actor);
        audit.setAtomSource(atomSource);
        audits.save(audit);
    }
}
