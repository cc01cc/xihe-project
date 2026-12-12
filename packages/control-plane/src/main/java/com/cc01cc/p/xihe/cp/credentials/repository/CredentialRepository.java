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
    List<Credential> findByOwnerTypeAndOwnerIdIsNullAndDeletedAtIsNullOrderByCreatedAtDesc(
            String ownerType);
    List<Credential> findByKeyVersionNot(String keyVersion, Pageable pageable);
    long countByKeyVersionNot(String keyVersion);
    @Query("select c from Credential c where c.id > :lastId and c.deletedAt is null "
            + "and (c.keyVersion <> :currentVersion or c.aadVersion <> 2 "
            + "or c.fingerprintVersion <> 'hmac-sha256-v1') order by c.id asc")
    List<Credential> findMigrationBatchAfter(@Param("lastId") UUID lastId,
            @Param("currentVersion") String currentVersion, Pageable pageable);
    @Query("select count(c) from Credential c where c.deletedAt is null "
            + "and (c.keyVersion <> :currentVersion or c.aadVersion <> 2 "
            + "or c.fingerprintVersion <> 'hmac-sha256-v1')")
    long countPendingMigration(@Param("currentVersion") String currentVersion);
    @Query("select c.keyVersion as keyVersion, count(c) as total from Credential c group by c.keyVersion")
    List<KeyVersionCount> countGroupedByKeyVersion();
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
