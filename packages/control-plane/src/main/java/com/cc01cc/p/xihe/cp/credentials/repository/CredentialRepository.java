package com.cc01cc.p.xihe.cp.credentials.repository;

import com.cc01cc.p.xihe.cp.credentials.entity.Credential;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface CredentialRepository extends JpaRepository<Credential, UUID> {

    Optional<Credential> findByIdAndDeletedAtIsNull(UUID id);

    List<Credential> findByOwnerTypeAndOwnerIdAndDeletedAtIsNullOrderByCreatedAtDesc(
            String ownerType, String ownerId);

    /**
     * INSTANCE rows have no owner id, so their read path needs an
     * {@code owner_id IS NULL} predicate. A derived query called with a null argument compiles to
     * {@code owner_id = null} (never true), which is exactly the silent-empty-list trap this method
     * exists to avoid.
     */
    List<Credential> findByOwnerTypeAndOwnerIdIsNullAndDeletedAtIsNullOrderByCreatedAtDesc(
            String ownerType);

    /** Rotation scan: rows not yet at the current key version. */
    List<Credential> findByKeyVersionNot(String keyVersion, Pageable pageable);

    /** Retirement check: number of rows still sealed under {@code keyVersion}. */
    long countByKeyVersionNot(String keyVersion);

    /**
     * Id-cursor scan for the migration job — active rows whose
     * key version, AAD version or fingerprint version is not the current target.
     * Ordered by id so the caller can resume after the last id and cross failed
     * rows instead of retrying them at the head of the queue.
     */
    @Query("select c from Credential c where c.id > :lastId and c.deletedAt is null "
            + "and (c.keyVersion <> :currentVersion or c.aadVersion <> 2 "
            + "or c.fingerprintVersion <> 'hmac-sha256-v1') order by c.id asc")
    List<Credential> findMigrationBatchAfter(@Param("lastId") UUID lastId,
            @Param("currentVersion") String currentVersion, Pageable pageable);

    /**
     * Remaining migration backlog (active rows not at the
     * current key/AAD/fingerprint versions). Internal evidence only — the
     * rotation status wire keeps its key-version-only {@code pendingTotal}.
     */
    @Query("select count(c) from Credential c where c.deletedAt is null "
            + "and (c.keyVersion <> :currentVersion or c.aadVersion <> 2 "
            + "or c.fingerprintVersion <> 'hmac-sha256-v1')")
    long countPendingMigration(@Param("currentVersion") String currentVersion);

    /** Per-version distribution for the rotation status report. */
    @Query("select c.keyVersion as keyVersion, count(c) as total from Credential c group by c.keyVersion")
    List<KeyVersionCount> countGroupedByKeyVersion();

    /**
     * Compare-and-set write-back: only
     * rewrites the row when the ciphertext the rotation read is still the stored
     * one and the row is still active (a concurrent replaceSecret/delete must
     * never be overwritten or revived). Writes the migration target versions
     * and the recomputed fingerprint in the same statement. Returns 0 on
     * conflict.
     */
    @Modifying
    @Transactional
    @Query("update Credential c set c.secretCiphertext = :newCiphertext, c.keyVersion = :newVersion, "
            + "c.aadVersion = :aadVersion, c.fingerprint = :fingerprint, "
            + "c.fingerprintVersion = :fingerprintVersion, c.rotatedAt = :now, c.updatedAt = :now "
            + "where c.id = :id and c.secretCiphertext = :expectedCiphertext "
            + "and c.deletedAt is null")
    int compareAndSetSecret(@Param("id") UUID id, @Param("expectedCiphertext") String expectedCiphertext,
            @Param("newCiphertext") String newCiphertext, @Param("newVersion") String newVersion,
            @Param("aadVersion") short aadVersion, @Param("fingerprint") String fingerprint,
            @Param("fingerprintVersion") String fingerprintVersion, @Param("now") Instant now);

    /**
     * Conditional replace — writes only the
     * replace-owned columns (never rotatedAt/deletedAt/business snapshot) and
     * only when the revision the caller read is still current. A concurrent
     * replace, delete or rotation can therefore never be clobbered by a stale
     * full-row snapshot write. The AAD/fingerprint versions are
     * written in the same statement so a v2 caller never relies on column
     * defaults. Returns 0 on fence mismatch.
     */
    @Modifying
    @Transactional
    @Query("update Credential c set c.secretCiphertext = :ciphertext, c.fingerprint = :fingerprint, "
            + "c.keyVersion = :keyVersion, c.aadVersion = :aadVersion, "
            + "c.fingerprintVersion = :fingerprintVersion, c.revision = c.revision + 1, "
            + "c.replacedAt = :now, c.updatedAt = :now "
            + "where c.id = :id and c.revision = :expectedRevision and c.deletedAt is null")
    int replaceSecretIfRevisionMatches(@Param("id") UUID id, @Param("expectedRevision") int expectedRevision,
            @Param("ciphertext") String ciphertext, @Param("fingerprint") String fingerprint,
            @Param("keyVersion") String keyVersion, @Param("aadVersion") short aadVersion,
            @Param("fingerprintVersion") String fingerprintVersion, @Param("now") Instant now);

    /**
     * Conditional soft delete — only marks the
     * row when it is still active (guards against reviving a delete and
     * against overwriting concurrent rotation/replace writes). Returns 0 when
     * the row is already soft-deleted.
     */
    @Modifying
    @Transactional
    @Query("update Credential c set c.deletedAt = :now, c.updatedAt = :now "
            + "where c.id = :id and c.deletedAt is null")
    int softDeleteIfActive(@Param("id") UUID id, @Param("now") Instant now);

    interface KeyVersionCount {
        String getKeyVersion();

        long getTotal();
    }
}
