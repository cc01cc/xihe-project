package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
public class PluginBindingGrantWriter {
    private static final Logger log = LoggerFactory.getLogger(PluginBindingGrantWriter.class);
    public static final String GRANTER_TYPE = GrantSources.PLUGIN_BINDING;
    private static final String READ_STATE_READ = "read";
    private static final String SELECT_BY_BINDING = "select g from AuthorizationGrant g "
            + "where g.source = :source and g.granterType = :granterType "
            + "and g.granterId = :granterId";
    private static final String SELECT_BY_BINDING_AND_SUBJECT = SELECT_BY_BINDING
            + " and g.subjectType = :subjectType and g.subjectId = :subjectId";
    private final EntityManager entityManager;
    private final AuthzContext authzContext;
    private final ObjectMapper objectMapper;
    public PluginBindingGrantWriter(EntityManager entityManager, AuthzContext authzContext,
            ObjectMapper objectMapper) {
        this.entityManager = entityManager;
        this.authzContext = authzContext;
        this.objectMapper = objectMapper;
    }
    @Transactional
    public int materialize(String subjectType, UUID subjectId, UUID workspaceId, UUID bindingId) {
        if (subjectType == null || subjectId == null || workspaceId == null || bindingId == null) {
            throw new IllegalArgumentException(
                    "subjectType, subjectId, workspaceId and bindingId are required");
        }
        String atom = PluginBindingAuthorization
                .requiredAtom(PluginBindingAuthorization.Op.BIND_TO_WORKSPACE);
        AccessScope scope = AccessScope.workspace(workspaceId);
        List<AuthorizationGrant> existing = rows(SELECT_BY_BINDING_AND_SUBJECT, bindingId,
                subjectType, subjectId);
        int written = 0;
        AuthorizationGrant keep = null;
        for (AuthorizationGrant row : existing) {
            if (keep == null) {
                keep = row;
                if (align(row, scope, atom)) {
                    written++;
                    log.info("plugin binding grant repaired binding={} subject={} workspace={}",
                            bindingId, subjectId, workspaceId);
                }
            } else {
                entityManager.remove(row);
                written++;
            }
        }
        if (keep == null) {
            entityManager.persist(newGrant(subjectType, subjectId, scope, atom, bindingId));
            written++;
            log.info("plugin binding grant issued binding={} subject={} workspace={} atom={}",
                    bindingId, subjectId, workspaceId, atom);
        }
        invalidateNowAndAfterCompletion(subjectType, subjectId);
        return written;
    }
    @Transactional
    public int refresh(UUID workspaceId, UUID bindingId, String subjectType, UUID subjectId) {
        if (workspaceId == null || bindingId == null) {
            throw new IllegalArgumentException("workspaceId and bindingId are required");
        }
        List<AuthorizationGrant> existing = rows(SELECT_BY_BINDING, bindingId, null, null);
        if (existing.isEmpty()) {
            return materialize(subjectType, subjectId, workspaceId, bindingId);
        }
        String atom = PluginBindingAuthorization
                .requiredAtom(PluginBindingAuthorization.Op.BIND_TO_WORKSPACE);
        AccessScope scope = AccessScope.workspace(workspaceId);
        int written = 0;
        for (AuthorizationGrant row : existing) {
            if (align(row, scope, atom)) {
                written++;
            }
            invalidateNowAndAfterCompletion(row.getSubjectType(), row.getSubjectId());
        }
        if (written > 0) {
            log.info("plugin binding grants refreshed binding={} workspace={} rows={}", bindingId,
                    workspaceId, written);
        }
        return written;
    }
    @Transactional
    public int revoke(UUID bindingId) {
        if (bindingId == null) {
            throw new IllegalArgumentException("bindingId is required");
        }
        List<AuthorizationGrant> rows = rows(SELECT_BY_BINDING, bindingId, null, null);
        for (AuthorizationGrant row : rows) {
            entityManager.remove(row);
            invalidateNowAndAfterCompletion(row.getSubjectType(), row.getSubjectId());
        }
        if (!rows.isEmpty()) {
            log.info("plugin binding grants revoked binding={} rows={}", bindingId, rows.size());
        }
        return rows.size();
    }
    private boolean align(AuthorizationGrant row, AccessScope scope, String atom) {
        boolean changed = false;
        if (!scope.type().equals(row.getScopeType()) || !scope.id().equals(row.getScopeId())) {
            row.setScopeType(scope.type());
            row.setScopeId(scope.id());
            changed = true;
        }
        if (!carriesOnly(row, atom)) {
            row.setPermissions(atomArray(atom));
            changed = true;
        }
        if (changed) {
            row.setReadState(READ_STATE_READ);
        }
        return changed;
    }
    private static boolean carriesOnly(AuthorizationGrant row, String atom) {
        if (row.getPermissions() == null || !row.getPermissions().isArray()
                || row.getPermissions().size() != 1) {
            return false;
        }
        return atom.equals(row.getPermissions().get(0).path("actionClass").asText(null));
    }
    private AuthorizationGrant newGrant(String subjectType, UUID subjectId, AccessScope scope,
            String atom, UUID bindingId) {
        AuthorizationGrant grant = new AuthorizationGrant();
        grant.setId(UUID.randomUUID());
        grant.setGranterType(GRANTER_TYPE);
        grant.setGranterId(bindingId);
        grant.setSubjectType(subjectType);
        grant.setSubjectId(subjectId);
        grant.setSource(GrantSources.PLUGIN_BINDING);
        grant.setScopeType(scope.type());
        grant.setScopeId(scope.id());
        grant.setReadState(READ_STATE_READ);
        grant.setPermissions(atomArray(atom));
        return grant;
    }
    private ArrayNode atomArray(String atom) {
        ArrayNode permissions = objectMapper.createArrayNode();
        ObjectNode node = objectMapper.createObjectNode();
        node.put("actionClass", atom);
        permissions.add(node);
        return permissions;
    }
    private List<AuthorizationGrant> rows(String jpql, UUID bindingId, String subjectType,
            UUID subjectId) {
        TypedQuery<AuthorizationGrant> query = entityManager.createQuery(jpql,
                        AuthorizationGrant.class)
                .setParameter("source", GrantSources.PLUGIN_BINDING)
                .setParameter("granterType", GRANTER_TYPE)
                .setParameter("granterId", bindingId);
        if (subjectType != null) {
            query.setParameter("subjectType", subjectType)
                    .setParameter("subjectId", subjectId);
        }
        return new ArrayList<>(query.getResultList());
    }
    private void invalidateNowAndAfterCompletion(String subjectType, UUID subjectId) {
        if (!AuthzContext.SUBJECT_USER.equals(subjectType) || subjectId == null) {
            return;
        }
        authzContext.invalidate(subjectId);
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                authzContext.invalidate(subjectId);
            }
        });
    }
}
