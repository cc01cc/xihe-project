package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.auth.service.InstanceOwnershipService;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.skill.FirstRunSkillSeeder;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Group journal, retry gating and status-file persistence. */
final class FirstRunSeedJournal {
    private static final Logger logger = LoggerFactory.getLogger(FirstRunContentSeeder.class);
    private final FirstRunContentSeeder owner;
    private final WorkspaceRepository workspaces;
    private final ProviderConnectionRepository providerConnections;
    private final AgentPrincipalRepository agentPrincipals;
    private final InstanceOwnershipService instanceOwnership;
    private final Environment environment;
    private final FirstRunSkillSeeder skillSeeder;
    private final String seedWorkspaceRoot;

    FirstRunSeedJournal(FirstRunContentSeeder owner, WorkspaceRepository workspaces,
                        ProviderConnectionRepository providerConnections,
                        AgentPrincipalRepository agentPrincipals, InstanceOwnershipService instanceOwnership,
                        Environment environment, FirstRunSkillSeeder skillSeeder, String seedWorkspaceRoot) {
        this.owner = owner;
        this.workspaces = workspaces;
        this.providerConnections = providerConnections;
        this.agentPrincipals = agentPrincipals;
        this.instanceOwnership = instanceOwnership;
        this.environment = environment;
        this.skillSeeder = skillSeeder;
        this.seedWorkspaceRoot = seedWorkspaceRoot;
    }
    public List<String> lastRunWarnings() {
        return List.copyOf(owner.lastRunWarnings);
    }
    public boolean lastModelIntentPending() {
        return owner.lastModelIntentPending;
    }
    public synchronized Map<String, Object> statusSnapshot() {
        loadStatus();
        Map<String, Object> groups = new LinkedHashMap<>();
        for (String group : FirstRunContentSeeder.SEED_GROUPS) {
            FirstRunContentSeeder.GroupStatus status = owner.groupStatuses.getOrDefault(group, FirstRunContentSeeder.GroupStatus.pending());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("status", status.state());
            row.put("lastError", status.lastError());
            row.put("finishedAt", status.finishedAt() == null ? null : status.finishedAt().toString());
            groups.put(group, row);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        Map<String, Object> db = dbTruthSnapshot();
        result.put("initialized", owner.seedInitialized);
        result.put("pending", needsRetry() || !"none".equals(db.get("journalRepair")));
        result.put("groups", groups);
        result.put("db", db);
        result.put("warnings", List.copyOf(owner.lastRunWarnings));
        return result;
    }
    Map<String, Object> dbTruthSnapshot() {
        Map<String, Object> db = new LinkedHashMap<>();
        try {
            UUID owner = instanceOwnership.current().ownerUserId();
            if (owner == null) {
                db.put("checked", false);
                db.put("reason", "no instance owner");
                db.put("journalRepair", "none");
                return db;
            }
            FirstRunContentSeeder.DbTruth truth = readDbTruth(owner.toString());
            db.put("checked", true);
            db.put("anyContent", truth.anyContent());
            db.put("subjectsPresent", truth.subjectsPresent());
            db.put("starterSkillsPresent", truth.starterSkillsPresent());
            db.put("journalRepair", truth.repair().name().toLowerCase(Locale.ROOT));
        } catch (RuntimeException failure) {
            db.put("checked", false);
            db.put("reason", failure.getClass().getSimpleName());
            db.put("journalRepair", "none");
        }
        return db;
    }
    public synchronized boolean needsRetry() {
        loadStatus();
        return FirstRunContentSeeder.SEED_GROUPS.stream()
                .map(group -> owner.groupStatuses.getOrDefault(group, FirstRunContentSeeder.GroupStatus.pending()))
                .anyMatch(status -> !status.terminal());
    }
    public synchronized boolean needsRepair() {
        loadStatus();
        if (needsRetry()) {
            return true;
        }
        try {
            UUID owner = instanceOwnership.current().ownerUserId();
            return owner != null && readDbTruth(owner.toString()).repair() != FirstRunContentSeeder.JournalRepair.NONE;
        } catch (RuntimeException failure) {
            logger.warn("seed-content: could not compare the journal with the database ({})",
                    failure.getClass().getSimpleName());
            return false;
        }
    }
    String normalizeMode(String value) {
        if (value == null || value.isBlank()) {
            return FirstRunContentSeeder.MODE_AUTO;
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if ("true".equals(normalized) || "yes".equals(normalized) || "1".equals(normalized)) {
            return FirstRunContentSeeder.MODE_TRUE;
        }
        if ("false".equals(normalized) || "no".equals(normalized) || "0".equals(normalized) || "off".equals(normalized)) {
            return FirstRunContentSeeder.MODE_FALSE;
        }
        if (!FirstRunContentSeeder.MODE_AUTO.equals(normalized)) {
            owner.warn("seed-content: unknown cp.bootstrap.seed-content value '" + value + "', treated as auto");
        }
        return FirstRunContentSeeder.MODE_AUTO;
    }
    boolean hasSeededContent() {
        return workspaces.count() > 0 || providerConnections.count() > 0 || agentPrincipals.count() > 0;
    }
    FirstRunContentSeeder.DbTruth readDbTruth(String creatorUserId) {
        boolean anyContent = hasSeededContent();
        boolean subjectsPresent = seededSubjectsPresent(creatorUserId);
        boolean starterSkillsPresent = skillSeeder == null || skillSeeder.starterSetPresent(creatorUserId);
        return new FirstRunContentSeeder.DbTruth(anyContent, subjectsPresent, starterSkillsPresent,
                FirstRunContentSeeder.journalRepair(anyContent, subjectsPresent, starterSkillsPresent));
    }
    boolean seededSubjectsPresent(String creatorUserId) {
        Set<String> names = agentPrincipals.findByCreatedByUserId(creatorUserId).stream()
                .filter(principal -> principal.getDisabledAt() == null)
                .map(AgentPrincipal::getName)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        return names.containsAll(FirstRunSeedContentWriter.seedSubjectNames());
    }
    boolean shouldRun(String group) {
        return !owner.groupStatuses.getOrDefault(group, FirstRunContentSeeder.GroupStatus.pending()).terminal();
    }
    void record(String group, String state, String lastError) {
        owner.groupStatuses.put(group, new FirstRunContentSeeder.GroupStatus(state, trimToNull(lastError), Instant.now()));
    }
    void markAll(String state, String lastError) {
        for (String group : FirstRunContentSeeder.SEED_GROUPS) {
            record(group, state, lastError);
        }
    }
    String warningSince(int index) {
        if (owner.lastRunWarnings.size() <= index) {
            return null;
        }
        return String.join(" | ", owner.lastRunWarnings.subList(index, owner.lastRunWarnings.size()));
    }
    void loadStatus() {
        if (owner.statusLoaded) {
            return;
        }
        owner.statusLoaded = true;
        owner.groupStatuses.clear();
        Path file = statusFile();
        if (!Files.isRegularFile(file)) {
            FirstRunContentSeeder.SEED_GROUPS.forEach(group -> owner.groupStatuses.put(group, FirstRunContentSeeder.GroupStatus.pending()));
            return;
        }
        Properties properties = new Properties();
        try (InputStream input = Files.newInputStream(file)) {
            properties.load(input);
        } catch (IOException | SecurityException failure) {
            logger.warn("seed-content: could not read grouped seed status {} ({})",
                    file, failure.getClass().getSimpleName());
            FirstRunContentSeeder.SEED_GROUPS.forEach(group -> owner.groupStatuses.put(group, FirstRunContentSeeder.GroupStatus.pending()));
            return;
        }
        owner.seedInitialized = Boolean.parseBoolean(properties.getProperty("initialized", "false"));
        for (String group : FirstRunContentSeeder.SEED_GROUPS) {
            String prefix = "group." + group + ".";
            String state = properties.getProperty(prefix + "state", FirstRunContentSeeder.STATUS_PENDING);
            String error = trimToNull(properties.getProperty(prefix + "error"));
            String finishedAt = trimToNull(properties.getProperty(prefix + "finishedAt"));
            Instant instant = null;
            if (finishedAt != null) {
                try {
                    instant = Instant.parse(finishedAt);
                } catch (java.time.format.DateTimeParseException ignored) {
                    instant = null;
                }
            }
            owner.groupStatuses.put(group, new FirstRunContentSeeder.GroupStatus(state, error, instant));
        }
        int warningCount = 0;
        try {
            warningCount = Integer.parseInt(properties.getProperty("warnings.count", "0"));
        } catch (NumberFormatException ignored) {
            warningCount = 0;
        }
        owner.lastRunWarnings.clear();
        for (int i = 0; i < warningCount; i++) {
            String warning = properties.getProperty("warnings." + i);
            if (warning != null) {
                owner.lastRunWarnings.add(warning);
            }
        }
    }
    void persistAfterTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            if (!owner.persistRegistered) {
                owner.persistRegistered = true;
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        owner.persistRegistered = false;
                        persistStatus();
                    }
                    @Override
                    public void afterCompletion(int status) {
                        owner.persistRegistered = false;
                    }
                });
            }
            return;
        }
        persistStatus();
    }
    void persistStatus() {
        Path file = statusFile();
        Path directory = file.getParent();
        Properties properties = new Properties();
        properties.setProperty("initialized", Boolean.toString(owner.seedInitialized));
        for (String group : FirstRunContentSeeder.SEED_GROUPS) {
            FirstRunContentSeeder.GroupStatus status = owner.groupStatuses.getOrDefault(group, FirstRunContentSeeder.GroupStatus.pending());
            String prefix = "group." + group + ".";
            properties.setProperty(prefix + "state", status.state());
            if (status.lastError() != null) {
                properties.setProperty(prefix + "error", status.lastError());
            }
            if (status.finishedAt() != null) {
                properties.setProperty(prefix + "finishedAt", status.finishedAt().toString());
            }
        }
        properties.setProperty("warnings.count", Integer.toString(owner.lastRunWarnings.size()));
        for (int i = 0; i < owner.lastRunWarnings.size(); i++) {
            properties.setProperty("warnings." + i, owner.lastRunWarnings.get(i));
        }
        try {
            if (directory != null) {
                Files.createDirectories(directory);
            }
            Path temporary = Files.createTempFile(directory, "seed-status-", ".properties");
            try (OutputStream output = Files.newOutputStream(temporary)) {
                properties.store(output, "Xihe first-run seed group status");
            }
            try {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException notAtomic) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | InvalidPathException | SecurityException failure) {
            logger.warn("seed-content: could not persist grouped seed status {} ({})",
                    file, failure.getClass().getSimpleName());
        }
    }
    Path statusFile() {
        return Path.of(resolveWorkspaceRoot()).resolve(FirstRunContentSeeder.STATUS_FILE);
    }
    String resolveWorkspaceRoot() {
        String fromEnv = trimToNull(environment.getProperty("XIHE_SEED_WORKSPACE_ROOT"));
        if (fromEnv != null) {
            return fromEnv;
        }
        String fromProperty = trimToNull(seedWorkspaceRoot);
        if (fromProperty != null) {
            return fromProperty;
        }
        String hostRoot = trimToNull(environment.getProperty("XIHE_WORKSPACE_HOST_ROOT"));
        if (hostRoot != null) {
            return Path.of(hostRoot, "default").toString();
        }
        String dataDir = trimToNull(environment.getProperty("XIHE_DATA_DIR"));
        if (dataDir != null) {
            return Path.of(dataDir, "workspaces", "default").toString();
        }
        return Path.of(System.getProperty("user.home", "."), ".xihe", "workspaces", "default").toString();
    }
    static String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
