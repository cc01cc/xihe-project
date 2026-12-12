package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetAtom;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.auth.entity.InstanceOwner;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetAtomRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.auth.repository.InstanceOwnerRepository;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
public class GrantPresetAdminService {
    private static final Logger logger = LoggerFactory.getLogger(GrantPresetAdminService.class);
    private static final Pattern ROLE_NAME = Pattern.compile("^[A-Z][A-Z0-9_]{1,63}$");
    private static final String RESOURCE_TYPE = "role";
    private final GrantPresetRepository roles;
    private final GrantPresetAtomRepository permissions;
    private final GrantPresetBindingRepository bindings;
    private final InstanceOwnerRepository owners;
    private final PresetGrantMaterializer materializer;
    private final AuditLogger audit;
    private final DbLockTimeout dbLockTimeout;
    private final GrantabilityGuard grantability;
    private final AgentBindingAtomPolicy agentAtomPolicy;
    private final AgentPrincipalRepository principals;
    private final GrantResourcePattern grantResources;
    public GrantPresetAdminService(GrantPresetRepository roles,
                            GrantPresetAtomRepository permissions,
                            GrantPresetBindingRepository bindings,
                            InstanceOwnerRepository owners,
                            PresetGrantMaterializer materializer,
                            AuditLogger audit,
                            DbLockTimeout dbLockTimeout,
                            GrantabilityGuard grantability,
                            AgentBindingAtomPolicy agentAtomPolicy,
                            AgentPrincipalRepository principals,
                            GrantResourcePattern grantResources) {
        this.roles = roles;
        this.permissions = permissions;
        this.bindings = bindings;
        this.owners = owners;
        this.materializer = materializer;
        this.audit = audit;
        this.dbLockTimeout = dbLockTimeout;
        this.grantability = grantability;
        this.agentAtomPolicy = agentAtomPolicy;
        this.principals = principals;
        this.grantResources = grantResources;
    }
    @Transactional(readOnly = true)
    public GrantPresetAdminViews.CatalogView catalog() {
        return catalog(null);
    }
    @Transactional(readOnly = true)
    public GrantPresetAdminViews.CatalogView catalog(String locale) {
        List<GrantPresetAdminViews.AtomView> atoms = new ArrayList<>();
        for (String name : PermissionAtomCatalog.actionAtoms()) {
            atoms.add(GrantPresetAdminViews.AtomView.of(PermissionAtomCatalog.atom(name), locale));
        }
        for (String name : PermissionAtomCatalog.capabilityAtoms()) {
            atoms.add(GrantPresetAdminViews.AtomView.of(PermissionAtomCatalog.atom(name), locale));
        }
        List<GrantPresetAdminViews.DefaultGrantView> defaultGrants = new ArrayList<>();
        for (SystemGrantPresetCatalog.PresetSeed seed : SystemGrantPresetCatalog.presetSeeds()) {
            defaultGrants.add(new GrantPresetAdminViews.DefaultGrantView(seed.name(), seed.displayName(),
                    seed.description(), seed.atoms().stream()
                            .map(SystemGrantPresetCatalog.AtomRef::actionClass).distinct().toList()));
        }
        return new GrantPresetAdminViews.CatalogView(atoms,
                List.of(AccessScope.INSTANCE, AccessScope.WORKSPACE), defaultGrants);
    }
    @Transactional(readOnly = true)
    public List<GrantPresetAdminViews.RoleView> list() {
        Map<UUID, List<GrantPresetAtom>> permissionsByRole = permissionsByRole();
        List<GrantPreset> all = roles.findAll();
        Map<UUID, Long> bindingCounts = new LinkedHashMap<>();
        for (GrantPreset role : all) {
            bindingCounts.put(role.getId(), bindings.countByRoleId(role.getId()));
        }
        return all.stream()
                .sorted(Comparator.comparing(GrantPreset::isSystem).reversed()
                        .thenComparing(GrantPreset::getName))
                .map(role -> toView(role,
                        specsOf(permissionsByRole.getOrDefault(role.getId(), List.of())),
                        bindingCounts.getOrDefault(role.getId(), 0L)))
                .toList();
    }
    @Transactional(readOnly = true)
    public List<GrantPresetAdminViews.RoleView> listAgentBindable() {
        Map<UUID, List<GrantPresetAtom>> permissionsByRole = permissionsByRole();
        List<GrantPreset> all = roles.findAll();
        Map<UUID, Long> bindingCounts = new LinkedHashMap<>();
        for (GrantPreset role : all) {
            bindingCounts.put(role.getId(), bindings.countByRoleId(role.getId()));
        }
        return all.stream()
                .filter(role -> agentAtomPolicy.canBindToAgentPrincipal(
                        permissionsByRole.getOrDefault(role.getId(), List.of())))
                .sorted(Comparator.comparing(GrantPreset::isSystem).reversed()
                        .thenComparing(GrantPreset::getName))
                .map(role -> toView(role,
                        specsOf(permissionsByRole.getOrDefault(role.getId(), List.of())),
                        bindingCounts.getOrDefault(role.getId(), 0L)))
                .toList();
    }
    @Transactional
    public GrantPresetAdminViews.RoleView create(GrantPresetAdminViews.RoleCreate request) {
        dbLockTimeout.apply();
        lockInstanceMutex();
        String name = requireName(request == null ? null : request.name());
        if (roles.existsByName(name)) {
            throw new CpApiException(HttpStatus.CONFLICT, "ROLE_NAME_EXISTS",
                    "A role with this name already exists");
        }
        List<AtomSpec> atoms = requireAtoms(request.atoms());
        grantability.assertGrantable(new LinkedHashSet<>(actionClasses(atoms)), null);
        String displayName = requireDisplayName(request.displayName(), name);
        GrantPreset role = new GrantPreset(UUID.randomUUID(), name, displayName,
                trimToNull(request.description()), false);
        GrantPreset saved = roles.save(role);
        for (AtomSpec atom : atoms) {
            permissions.save(new GrantPresetAtom(saved.getId(), atom.actionClass(),
                    atom.resourcePattern()));
        }
        audit.recordInstanceDurableChange(actorId(), "access_role_created", RESOURCE_TYPE,
                saved.getId().toString(), "name=" + name + " atoms=" + describe(atoms));
        logger.info("[POLICY] event=access_role_created role={} name={} atoms={}", saved.getId(), name,
                atoms.size());
        return toView(saved, atoms, 0L);
    }
    @Transactional
    public GrantPresetAdminViews.RoleView update(UUID roleId, GrantPresetAdminViews.PresetUpdate request) {
        if (request == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "A role update body is required");
        }
        dbLockTimeout.apply();
        lockInstanceMutex();
        GrantPreset role = roles.findByIdForUpdate(roleId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "ROLE_NOT_FOUND",
                        "Role not found"));
        List<AtomSpec> currentAtoms = specsOf(permissions.findByIdRoleId(role.getId()));
        boolean atomsRequested = request.atoms() != null;
        boolean nameRequested = request.name() != null;
        boolean descriptionRequested = request.description() != null;
        if (role.isSystem()) {
            if (atomsRequested || nameRequested || descriptionRequested) {
                throw new CpApiException(HttpStatus.CONFLICT, "SYSTEM_ROLE_IMMUTABLE",
                        "A system role can only change its display name");
            }
            String displayName = requireDisplayName(request.displayName(), role.getName());
            role.setDisplayName(displayName);
            GrantPreset saved = roles.save(role);
            audit.recordInstanceDurableChange(actorId(), "access_role_updated", RESOURCE_TYPE,
                    saved.getId().toString(), "name=" + saved.getName() + " displayName-only");
            return toView(saved, currentAtoms, bindings.countByRoleId(saved.getId()));
        }
        if (nameRequested) {
            String name = requireName(request.name());
            if (!name.equals(role.getName()) && roles.existsByName(name)) {
                throw new CpApiException(HttpStatus.CONFLICT, "ROLE_NAME_EXISTS",
                        "A role with this name already exists");
            }
            role.setName(name);
        }
        if (request.displayName() != null) {
            role.setDisplayName(requireDisplayName(request.displayName(), role.getName()));
        }
        if (descriptionRequested) {
            role.setDescription(trimToNull(request.description()));
        }
        List<AtomSpec> effectiveAtoms = currentAtoms;
        if (atomsRequested) {
            effectiveAtoms = requireAtoms(request.atoms());
            Set<String> added = new LinkedHashSet<>();
            for (AtomSpec atom : effectiveAtoms) {
                added.add(atom.key());
            }
            for (AtomSpec atom : currentAtoms) {
                added.remove(atom.key());
            }
            List<GrantPresetBinding> roleBindings = bindings.findByRoleId(roleId);
            List<AccessScope> targetScopes = roleBindings.stream()
                    .map(binding -> AccessScope.WORKSPACE.equals(binding.getScopeType())
                            ? AccessScope.workspace(binding.getScopeId()) : AccessScope.instance())
                    .distinct().toList();
            List<GrantPresetAtom> prospective = effectiveAtoms.stream()
                    .map(atom -> new GrantPresetAtom(roleId, atom.actionClass(),
                            atom.resourcePattern()))
                    .toList();
            List<GrantPresetAtom> addedRows = prospective.stream()
                    .filter(row -> added.contains(row.actionClass() + "@" + row.resourcePattern()))
                    .toList();
            if (!addedRows.isEmpty()) {
                agentAtomPolicy.assertAddedRowsGrantableInEveryBindingScope(addedRows, targetScopes);
            }
            boolean boundToAgent = roleBindings.stream().anyMatch(binding ->
                    GrantPrincipalPathResolver.AGENT_PRINCIPAL.equals(binding.getSubjectType()));
            if (boundToAgent) {
                agentAtomPolicy.assertAgentBindable(prospective);
            }
            for (GrantPresetBinding binding : roleBindings) {
                if (!GrantPrincipalPathResolver.AGENT_PRINCIPAL.equals(binding.getSubjectType())) {
                    continue;
                }
                AgentPrincipal principal = principals.findByIdForUpdate(binding.getSubjectId())
                        .orElseThrow(() -> new CpApiException(HttpStatus.CONFLICT,
                                "AGENT_PRINCIPAL_NOT_FOUND", "Bound agent principal no longer exists"));
                agentAtomPolicy.assertWithinCap(principal.getId(), prospective,
                        AccessScope.WORKSPACE.equals(binding.getScopeType()) ? binding.getScopeId() : null);
            }
            GrantPreset saved = roles.save(role);
            replaceAtoms(saved.getId(), effectiveAtoms);
        } else {
            roles.save(role);
        }
        GrantPreset saved = role;
        long holders = bindings.countByRoleId(saved.getId());
        audit.recordInstanceDurableChange(actorId(), "access_role_updated", RESOURCE_TYPE,
                saved.getId().toString(), "name=" + saved.getName() + " atoms="
                        + describe(effectiveAtoms) + " holders=" + holders);
        logger.info("[POLICY] event=access_role_updated role={} atoms={} holders={} reconciled=false",
                saved.getId(), effectiveAtoms.size(), holders);
        return toView(saved, effectiveAtoms, bindings.countByRoleId(saved.getId()));
    }
    @Transactional
    public void delete(UUID roleId) {
        dbLockTimeout.apply();
        lockInstanceMutex();
        GrantPreset role = roles.findByIdForUpdate(roleId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "ROLE_NOT_FOUND",
                        "Role not found"));
        if (role.isSystem()) {
            throw new CpApiException(HttpStatus.CONFLICT, "SYSTEM_ROLE_IMMUTABLE",
                    "A system role cannot be deleted");
        }
        long bound = bindings.countByRoleId(role.getId());
        if (bound > 0) {
            throw new CpApiException(HttpStatus.CONFLICT, "ROLE_IN_USE",
                    "The role is still bound to " + bound + " subject(s)");
        }
        permissions.deleteByIdRoleId(role.getId());
        roles.delete(role);
        audit.recordInstanceDurableChange(actorId(), "access_role_deleted", RESOURCE_TYPE,
                roleId.toString(), "name=" + role.getName());
        logger.info("[POLICY] event=access_role_deleted role={} name={}", roleId, role.getName());
    }
    private Map<UUID, List<GrantPresetAtom>> permissionsByRole() {
        Map<UUID, List<GrantPresetAtom>> byRole = new LinkedHashMap<>();
        for (GrantPresetAtom permission : permissions.findAll()) {
            byRole.computeIfAbsent(permission.roleId(), ignored -> new ArrayList<>())
                    .add(permission);
        }
        return byRole;
    }
    private record AtomSpec(String actionClass, String resourcePattern) {
        String key() {
            return actionClass + "@" + resourcePattern;
        }
    }
    private static List<AtomSpec> specsOf(List<GrantPresetAtom> rows) {
        return rows.stream()
                .map(row -> new AtomSpec(row.actionClass(), row.resourcePattern()))
                .sorted(Comparator.comparing(AtomSpec::actionClass)
                        .thenComparing(AtomSpec::resourcePattern))
                .toList();
    }
    private static List<String> actionClasses(List<AtomSpec> atoms) {
        return atoms.stream().map(AtomSpec::actionClass).toList();
    }
    private static String describe(List<AtomSpec> atoms) {
        return String.join(",", atoms.stream().map(AtomSpec::key).toList());
    }
    private void replaceAtoms(UUID roleId, List<AtomSpec> atoms) {
        permissions.deleteByIdRoleId(roleId);
        for (AtomSpec atom : atoms) {
            permissions.save(new GrantPresetAtom(roleId, atom.actionClass(),
                    atom.resourcePattern()));
        }
    }
    private GrantPresetAdminViews.RoleView toView(GrantPreset role, List<AtomSpec> atoms,
                                           long bindingCount) {
        List<GrantPresetAdminViews.AtomView> views = atoms.stream()
                .sorted(Comparator.comparing(AtomSpec::actionClass)
                        .thenComparing(AtomSpec::resourcePattern))
                .map(atom -> GrantPresetAdminViews.AtomView.of(PermissionAtomCatalog.atom(atom.actionClass()),
                        atom.resourcePattern(), PermissionAtomLabels.DEFAULT_LOCALE))
                .toList();
        return new GrantPresetAdminViews.RoleView(role.getId(), role.getName(), role.getDisplayName(),
                role.getDescription(), role.isSystem(), views, bindingCount);
    }
    private void lockInstanceMutex() {
        owners.lockSingleton().orElseGet(() -> {
            logger.warn("instance_owner singleton row missing; role writes proceed without the"
                    + " instance mutex (H2 profile)");
            return owners.save(new InstanceOwner());
        });
    }
    private static String requireName(String raw) {
        String name = raw == null ? null : raw.trim();
        if (name == null || !ROLE_NAME.matcher(name).matches()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ROLE_NAME",
                    "name must match " + ROLE_NAME.pattern()
                            + " (V87 ck_roles_name_format)");
        }
        return name;
    }
    private static String requireDisplayName(String raw, String fallback) {
        String displayName = raw == null ? fallback : raw.trim();
        if (displayName.isEmpty() || displayName.length() > 200) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ROLE_NAME",
                    "displayName must be 1..200 characters");
        }
        return displayName;
    }
    private List<AtomSpec> requireAtoms(List<GrantPresetAdminViews.AtomInput> raw) {
        if (raw == null || raw.isEmpty()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ROLE_ATOMS",
                    "at least one permission atom is required");
        }
        LinkedHashMap<String, AtomSpec> atoms = new LinkedHashMap<>();
        for (GrantPresetAdminViews.AtomInput input : raw) {
            if (input == null) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ROLE_ATOMS",
                        "atom entries must not be null");
            }
            PermissionAtomCatalog.Atom atom = PermissionAtomCatalog.atom(
                    input.actionClass() == null ? null : input.actionClass().trim());
            String pattern = grantResources.resolve(atom, input.resource());
            AtomSpec previous = atoms.putIfAbsent(atom.name(), new AtomSpec(atom.name(), pattern));
            if (previous != null && !previous.resourcePattern().equals(pattern)) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, GrantResourcePattern.CODE_INVALID,
                        "atom " + atom.name() + " appears twice with different resource patterns ("
                                + previous.resourcePattern() + " vs " + pattern
                                + "); one role holds one resource pattern per atom");
            }
        }
        return List.copyOf(atoms.values());
    }
    private static String trimToNull(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
    private static String actorId() {
        return com.cc01cc.p.xihe.cp.config.TenantContext.getUserId();
    }
    private static UUID actorUuid() {
        String actor = actorId();
        return actor == null ? null : UUID.fromString(actor);
    }
}
