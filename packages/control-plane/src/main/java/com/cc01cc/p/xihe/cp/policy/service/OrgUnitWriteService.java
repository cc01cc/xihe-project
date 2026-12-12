package com.cc01cc.p.xihe.cp.policy.service;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.instance.OrgUnitWireView;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitReadRepository;
import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitKind;
import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitWriteRepository;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class OrgUnitWriteService {
    public static final String MANAGE_ATOM = ToolFaceRegistry.ACTION_MANAGE_ORG_UNITS;
    public static final String DELETE_AUDIT_EVENT = "org_unit_deleted";
    private static final Logger logger = LoggerFactory.getLogger(OrgUnitWriteService.class);
    private static final String CYCLE_SQLSTATE = "XH001";
    private static final String UNIQUE_VIOLATION_SQLSTATE = "23505";
    private static final String FOREIGN_KEY_VIOLATION_SQLSTATE = "23503";
    private final OrgUnitReadRepository units;
    private final OrgUnitWriteRepository writer;
    private final OrgUnitAccess access;
    private final AuditLogger audit;
    private final ObjectMapper objectMapper;
    public OrgUnitWriteService(OrgUnitReadRepository units, OrgUnitWriteRepository writer,
                               OrgUnitAccess access, AuditLogger audit, ObjectMapper objectMapper) {
        this.units = units;
        this.writer = writer;
        this.access = access;
        this.audit = audit;
        this.objectMapper = objectMapper;
    }
    @Transactional
    public OrgUnitWireView.Created create(String nameValue, String parentIdValue) {
        OrgUnitAccess.Scope scope = access.resolve(MANAGE_ATOM);
        String name = requireName(nameValue);
        UUID parentId = OrgUnitAccess.parseUuid(parentIdValue, "INVALID_ORG_UNIT_ID");
        String parentPath = null;
        int parentDepth = -1;
        if (parentId != null) {
            OrgUnitReadRepository.UnitRow parent = units.findUnit(parentId)
                    .orElseThrow(OrgUnitAccess::notFound);
            scope.requireWithin(parent.path());
            parentPath = parent.path();
            parentDepth = parent.depth();
        } else {
            requireRootScope(scope);
        }
        UUID id = UUID.randomUUID();
        String path = parentPath == null ? label(id) : parentPath + "." + label(id);
        try {
            writer.insert(id, parentId, name, path, parentDepth + 1);
        } catch (DataAccessException e) {
            throw translate(e);
        }
        return new OrgUnitWireView.Created(id, path);
    }
    @Transactional
    public OrgUnitWireView.Node rename(String unitIdValue, String nameValue) {
        OrgUnitAccess.Scope scope = access.resolve(MANAGE_ATOM);
        String name = requireName(nameValue);
        OrgUnitReadRepository.UnitRow unit = require(unitIdValue, scope);
        try {
            writer.rename(unit.id(), name);
        } catch (DataAccessException e) {
            throw translate(e);
        }
        return node(unit.id(), name, unit.parentId(), unit.depth(), unit.kind());
    }
    @Transactional
    public OrgUnitWireView.Node move(String unitIdValue, String parentIdValue) {
        OrgUnitAccess.Scope scope = access.resolve(MANAGE_ATOM);
        OrgUnitReadRepository.UnitRow unit = require(unitIdValue, scope);
        requireNotCentral(unit, "move");
        UUID parentId = OrgUnitAccess.parseUuid(parentIdValue, "INVALID_ORG_UNIT_ID");
        String parentPath = null;
        int newDepth = 0;
        if (parentId != null) {
            OrgUnitReadRepository.UnitRow parent = units.findUnit(parentId)
                    .orElseThrow(OrgUnitAccess::notFound);
            scope.requireWithin(parent.path());
            parentPath = parent.path();
            newDepth = parent.depth() + 1;
            if (OrgUnitAccess.within(parent.path(), unit.path())) {
                throw new CpApiException(HttpStatus.UNPROCESSABLE_ENTITY, "ORG_UNIT_CYCLE",
                        "an org unit cannot become a child of itself or of its own descendant");
            }
        } else {
            requireRootScope(scope);
        }
        String newSelfPath = parentPath == null ? label(unit.id()) : parentPath + "." + label(unit.id());
        try {
            writer.move(unit.id(), parentId, newSelfPath, newDepth, unit.path(), newDepth - unit.depth());
        } catch (DataAccessException e) {
            throw translate(e);
        }
        return node(unit.id(), unit.name(), parentId, newDepth, unit.kind());
    }
    @Transactional
    public void delete(String unitIdValue) {
        OrgUnitAccess.Scope scope = access.resolve(MANAGE_ATOM);
        OrgUnitReadRepository.UnitRow unit = require(unitIdValue, scope);
        requireNotCentral(unit, "delete");
        int childCount = writer.countChildren(unit.id());
        int memberCount = writer.countMembers(unit.id());
        if (childCount > 0 || memberCount > 0) {
            String code = childCount > 0 ? "ORG_UNIT_HAS_CHILDREN" : "ORG_UNIT_HAS_MEMBERS";
            String detail = "org unit still has " + childCount + " direct child unit(s) and "
                    + memberCount + " member(s); move or delete them first";
            throw new CpApiException(HttpStatus.CONFLICT, code, detail)
                    .withExtra(Map.of("childCount", childCount, "memberCount", memberCount));
        }
        List<UUID> presetIds = writer.presetBindingIds(unit.id());
        try {
            writer.delete(unit.id());
        } catch (DataAccessException e) {
            SQLException sql = findSqlException(e);
            if (sql != null && FOREIGN_KEY_VIOLATION_SQLSTATE.equals(sql.getSQLState())) {
                throw new CpApiException(HttpStatus.CONFLICT, "ORG_UNIT_NOT_EMPTY",
                        "another request added a child unit or member to this unit; retry the read"
                                + " and decide again");
            }
            throw e;
        }
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("name", unit.name());
        detail.put("parentId", unit.parentId() == null ? null : unit.parentId().toString());
        detail.put("depth", unit.depth());
        var presetNode = detail.putArray("presetBindingIds");
        presetIds.forEach(id -> presetNode.add(id.toString()));
        audit.recordInstanceDurableChange(access.currentActorId(), DELETE_AUDIT_EVENT, "org_unit",
                unit.id().toString(), detail.toString());
    }
    private OrgUnitReadRepository.UnitRow require(String unitIdValue, OrgUnitAccess.Scope scope) {
        UUID unitId = OrgUnitAccess.parseUuid(unitIdValue, "INVALID_ORG_UNIT_ID");
        if (unitId == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ORG_UNIT_ID",
                    "unitId must be a UUID");
        }
        OrgUnitReadRepository.UnitRow unit = units.findUnit(unitId)
                .orElseThrow(OrgUnitAccess::notFound);
        scope.requireWithin(unit.path());
        return unit;
    }
    private static OrgUnitWireView.Node node(UUID id, String name, UUID parentId, int depth,
                                             String kind) {
        return new OrgUnitWireView.Node(id, name, parentId, depth, false, kind);
    }
    private static void requireRootScope(OrgUnitAccess.Scope scope) {
        if (!scope.wholeTree()) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "only an instance-level holder may create or promote a root unit");
        }
    }
    private static void requireNotCentral(OrgUnitReadRepository.UnitRow unit, String operation) {
        if (unit.kind() != null && OrgUnitKind.parse(unit.kind()).stopsGrantInheritance()) {
            throw new CpApiException(HttpStatus.CONFLICT, "ORG_UNIT_CENTRAL_IMMUTABLE",
                    "the central org unit cannot be " + operation + "d; only its name may change");
        }
    }
    private static String requireName(String value) {
        if (value == null || value.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ORG_UNIT_NAME",
                    "name is required and must not be blank");
        }
        String trimmed = value.trim();
        if (trimmed.length() > 120) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ORG_UNIT_NAME",
                    "name must be at most 120 characters");
        }
        return trimmed;
    }
    private static String label(UUID id) {
        return id.toString().replace("-", "");
    }
    private CpApiException translate(DataAccessException exception) {
        SQLException sql = findSqlException(exception);
        if (sql != null && CYCLE_SQLSTATE.equals(sql.getSQLState())) {
            logger.info("[ORG-UNIT] event=cycle_refused sqlstate={} detail={}",
                    sql.getSQLState(), sql.getMessage());
            return new CpApiException(HttpStatus.UNPROCESSABLE_ENTITY, "ORG_UNIT_CYCLE",
                    "an org unit cannot become a child of itself or of its own descendant");
        }
        if (sql != null && UNIQUE_VIOLATION_SQLSTATE.equals(sql.getSQLState())) {
            return new CpApiException(HttpStatus.CONFLICT, "ORG_UNIT_NAME_CONFLICT",
                    "a sibling unit already uses this name");
        }
        throw exception;
    }
    private static SQLException findSqlException(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof SQLException sql) {
                return sql;
            }
            current = current.getCause();
        }
        return null;
    }
}
