package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetAtom;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetAtomRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Component
public class SystemGrantPresetCatalog {
    private static final Logger logger = LoggerFactory.getLogger(SystemGrantPresetCatalog.class);
    public static final UUID SUPER_ADMIN_ID = UUID.fromString("00000000-0000-4000-8000-000000000001");
    public static final UUID ADMIN_ID = UUID.fromString("00000000-0000-4000-8000-000000000002");
    public static final UUID USER_ID = UUID.fromString("00000000-0000-4000-8000-000000000003");
    public static final UUID WS_OWNER_ID = UUID.fromString("00000000-0000-4000-8000-000000000004");
    public static final UUID WS_EDITOR_ID = UUID.fromString("00000000-0000-4000-8000-000000000005");
    public static final UUID WS_VIEWER_ID = UUID.fromString("00000000-0000-4000-8000-000000000006");
    public static final UUID AGENT_DELEGATOR_ID = UUID.fromString("00000000-0000-4000-8000-000000000007");
    public static final UUID AGENT_USER_ID = UUID.fromString("00000000-0000-4000-8000-000000000008");
    public static final UUID AGENT_READER_ID = UUID.fromString("00000000-0000-4000-8000-000000000009");
    public static final UUID AGENT_WORKER_ID = UUID.fromString("00000000-0000-4000-8000-000000000010");
    public static final UUID WS_RUNNER_ID = UUID.fromString("00000000-0000-4000-8000-000000000011");
    public static final UUID ORG_LEADER_ID = UUID.fromString("00000000-0000-4000-8000-000000000012");
    public static final String SUPER_ADMIN = "SUPER_ADMIN";
    public static final String ADMIN = "ADMIN";
    public static final String USER = "USER";
    public static final String WS_OWNER = "WS_OWNER";
    public static final String WS_EDITOR = "WS_EDITOR";
    public static final String WS_VIEWER = "WS_VIEWER";
    public static final String AGENT_DELEGATOR = "AGENT_DELEGATOR";
    public static final String AGENT_USER = "AGENT_USER";
    public static final String AGENT_READER = "AGENT_READER";
    public static final String AGENT_WORKER = "AGENT_WORKER";
    public static final String WS_RUNNER = "WS_RUNNER";
    public static final String ORG_LEADER = "ORG_LEADER";
    public static final List<String> INSTANCE_TIER_PRESETS = List.of(SUPER_ADMIN, ADMIN, USER);
    public static final String DEFAULT_AGENT_WORKSPACE_PRESET = WS_EDITOR;
    public record AtomRef(String actionClass, String resourcePattern) {
        static AtomRef wildcard(String actionClass) {
            String canonical = PermissionAtomCatalog.isCapabilityAtom(actionClass)
                    ? AtomNames.capability(actionClass)
                    : AtomNames.action(actionClass);
            return new AtomRef(canonical, ResourceNamespaces.canonicalResourceFor(actionClass));
        }
    }
    public record PresetSeed(UUID id, String name, String displayName, String description, List<AtomRef> atoms) {
    }
    public static List<AtomRef> mcpCeilingAtoms() {
        return PermissionCatalogData.mcpCeilingAtoms();
    }
    private final GrantPresetRepository roleRepository;
    private final GrantPresetAtomRepository permissionRepository;
    public SystemGrantPresetCatalog(GrantPresetRepository roleRepository,
                                   GrantPresetAtomRepository permissionRepository) {
        this.roleRepository = roleRepository;
        this.permissionRepository = permissionRepository;
    }
    public static List<PresetSeed> presetSeeds() {
        return PermissionCatalogData.presetSeeds();
    }
    public Optional<UUID> roleIdByName(String name) {
        return roleRepository.findByName(name).map(GrantPreset::getId);
    }
    @Transactional
    public void ensureSeeded() {
        int insertedRoles = 0;
        int insertedAtoms = 0;
        for (PresetSeed seed : presetSeeds()) {
            GrantPreset role = roleRepository.findByName(seed.name()).orElse(null);
            if (role == null) {
                role = roleRepository.save(new GrantPreset(seed.id(), seed.name(), seed.displayName(),
                        seed.description(), true));
                insertedRoles++;
            }
            UUID roleId = role.getId();
            java.util.Set<String> existing = new java.util.HashSet<>();
            permissionRepository.findByIdRoleId(roleId).forEach(row ->
                    existing.add(row.actionClass() + "|" + row.resourcePattern()));
            for (AtomRef atom : seed.atoms()) {
                if (existing.add(atom.actionClass() + "|" + atom.resourcePattern())) {
                    permissionRepository.save(new GrantPresetAtom(roleId,
                            atom.actionClass(), atom.resourcePattern()));
                    insertedAtoms++;
                }
            }
        }
        if (insertedRoles > 0 || insertedAtoms > 0) {
            logger.info("[POLICY] event=system_access_role_catalog_seeded roles={} atoms={}",
                    insertedRoles, insertedAtoms);
        }
    }
}
