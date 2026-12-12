package com.cc01cc.p.xihe.cp.credentials;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.crypto.EnvelopeEncryptionService;
import com.cc01cc.p.xihe.cp.credentials.entity.Credential;
import com.cc01cc.p.xihe.cp.credentials.repository.CredentialRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

@Service
public class CredentialRotationService {
    private static final Logger log = LoggerFactory.getLogger(CredentialRotationService.class);
    public static final int DEFAULT_BATCH_SIZE = 50;
    private static final int MAX_BATCH_SIZE = 500;
    static final String ROTATION_ACTOR = "system";
    private static final UUID CURSOR_START = new UUID(0L, 0L);
    private final CredentialRepository credentialRepository;
    private final EnvelopeEncryptionService credentialEncryption;
    private final CredentialEnvelope credentialEnvelope;
    private final CredentialFingerprint credentialFingerprint;
    private final AuditLogger auditLogger;
    public CredentialRotationService(CredentialRepository credentialRepository,
            @Qualifier("credentialEncryption") EnvelopeEncryptionService credentialEncryption,
            CredentialEnvelope credentialEnvelope,
            @Qualifier("credentialFingerprint") CredentialFingerprint credentialFingerprint,
            AuditLogger auditLogger) {
        this.credentialRepository = credentialRepository;
        this.credentialEncryption = credentialEncryption;
        this.credentialEnvelope = credentialEnvelope;
        this.credentialFingerprint = credentialFingerprint;
        this.auditLogger = auditLogger;
    }
    public RotationStatus status() {
        String currentVersion = credentialEncryption.currentVersion();
        Map<String, Long> countsByVersion = new TreeMap<>();
        for (CredentialRepository.KeyVersionCount row : credentialRepository.countGroupedByKeyVersion()) {
            countsByVersion.put(row.getKeyVersion(), row.getTotal());
        }
        Map<String, Long> pendingByVersion = new LinkedHashMap<>(countsByVersion);
        pendingByVersion.remove(currentVersion);
        long pendingTotal = pendingByVersion.values().stream().mapToLong(Long::longValue).sum();
        return new RotationStatus(currentVersion, List.copyOf(new TreeSet<>(credentialEncryption.keyVersions())),
                countsByVersion, pendingByVersion, pendingTotal);
    }
    public BatchResult rotateBatch(int requestedBatchSize) {
        int batchSize = requestedBatchSize <= 0
                ? DEFAULT_BATCH_SIZE
                : Math.min(requestedBatchSize, MAX_BATCH_SIZE);
        String currentVersion = credentialEncryption.currentVersion();
        int scanned = 0;
        int migrated = 0;
        int conflicts = 0;
        int failures = 0;
        List<UUID> unmigratable = new ArrayList<>();
        UUID cursor = CURSOR_START;
        while (true) {
            List<Credential> batch = credentialRepository.findMigrationBatchAfter(
                    cursor, currentVersion, PageRequest.of(0, batchSize));
            if (batch.isEmpty()) {
                break;
            }
            for (Credential row : batch) {
                scanned++;
                cursor = row.getId();
                try {
                    String plaintext = credentialEnvelope.decrypt(row);
                    String reencrypted = credentialEnvelope.encryptV2(row.getId().toString(),
                            row.getOwnerType(), row.getOwnerId(), row.getKind(), row.getRevision(),
                            currentVersion, plaintext);
                    String fingerprint = credentialFingerprint.fingerprint(
                            CredentialSecretCodec.canonical(row.getKind(), plaintext));
                    int updated = credentialRepository.compareAndSetSecret(row.getId(),
                            row.getSecretCiphertext(), reencrypted, currentVersion,
                            Credential.AAD_VERSION_V2, fingerprint,
                            Credential.FINGERPRINT_VERSION_HMAC_SHA256_V1, Instant.now());
                    if (updated == 1) {
                        migrated++;
                    } else {
                        conflicts++;
                        unmigratable.add(row.getId());
                        log.warn("[MIGRATION] credential_unmigratable id={} reason=cas_conflict",
                                row.getId());
                    }
                } catch (IllegalArgumentException e) {
                    failures++;
                    unmigratable.add(row.getId());
                    log.warn("[MIGRATION] credential_unmigratable id={} reason={}",
                            row.getId(), e.getMessage());
                }
            }
            if (batch.size() < batchSize) {
                break;
            }
        }
        long remaining = credentialRepository.countByKeyVersionNot(currentVersion);
        long pendingMigration = credentialRepository.countPendingMigration(currentVersion);
        log.info("[MIGRATION] run_complete scanned={} migrated={} conflicts={} failures={} "
                        + "unmigratable={} pendingMigration={} pendingKeyVersion={} targetVersion={}",
                scanned, migrated, conflicts, failures, unmigratable.size(), pendingMigration,
                remaining, currentVersion);
        auditLogger.recordCredentialRotation(ROTATION_ACTOR, migrated, conflicts, failures, remaining,
                currentVersion);
        return new BatchResult(scanned, migrated, conflicts, failures, remaining, currentVersion);
    }
    public record RotationStatus(
            String currentVersion,
            List<String> ringVersions,
            Map<String, Long> countsByVersion,
            Map<String, Long> pendingByVersion,
            long pendingTotal) {}
    public record BatchResult(
            int scanned,
            int migrated,
            int conflicts,
            int failures,
            long remaining,
            String targetVersion) {}
}
