package com.cc01cc.p.xihe.cp.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

/**
 * task-1676: one installed version of an MCP server package.
 *
 * <p>The package row is the immutable install record; {@code mcp_instance_servers.package_id +
 * package_version} is the binding. The install directory is stored relative to
 * {@code cp.mcp.package-root} so a database backup stays portable across hosts.</p>
 */
@Entity
@Table(name = "mcp_packages")
public class McpPackage {

    @Id
    @Column(columnDefinition = "uuid")
    private UUID id;

    @Column(name = "package_id", nullable = false, length = 128)
    private String packageId;

    @Column(nullable = false, length = 64)
    private String version;

    @Column(nullable = false, length = 64)
    private String digest;

    @Column(name = "source_kind", nullable = false, length = 16)
    private String sourceKind;

    @Column(name = "source_ref", nullable = false, length = 1024)
    private String sourceRef;

    @Column(name = "install_path", nullable = false, length = 1024)
    private String installPath;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, columnDefinition = "jsonb")
    private JsonNode manifest;

    @Column(name = "size_bytes", nullable = false)
    private long sizeBytes;

    @Column(name = "installed_at", nullable = false, updatable = false)
    private Instant installedAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public McpPackage() {}

    public McpPackage(String packageId, String version, String digest, String sourceKind,
                      String sourceRef, String installPath, JsonNode manifest, long sizeBytes) {
        this.packageId = packageId;
        this.version = version;
        this.digest = digest;
        this.sourceKind = sourceKind;
        this.sourceRef = sourceRef;
        this.installPath = installPath;
        this.manifest = manifest;
        this.sizeBytes = sizeBytes;
    }

    @PrePersist
    protected void onCreate() {
        if (id == null) {
            id = UUID.randomUUID();
        }
        Instant now = Instant.now();
        installedAt = now;
        updatedAt = now;
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = Instant.now();
    }

    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }

    public String getPackageId() { return packageId; }
    public void setPackageId(String packageId) { this.packageId = packageId; }

    public String getVersion() { return version; }
    public void setVersion(String version) { this.version = version; }

    public String getDigest() { return digest; }
    public void setDigest(String digest) { this.digest = digest; }

    public String getSourceKind() { return sourceKind; }
    public void setSourceKind(String sourceKind) { this.sourceKind = sourceKind; }

    public String getSourceRef() { return sourceRef; }
    public void setSourceRef(String sourceRef) { this.sourceRef = sourceRef; }

    public String getInstallPath() { return installPath; }
    public void setInstallPath(String installPath) { this.installPath = installPath; }

    public JsonNode getManifest() { return manifest; }
    public void setManifest(JsonNode manifest) { this.manifest = manifest; }

    public long getSizeBytes() { return sizeBytes; }
    public void setSizeBytes(long sizeBytes) { this.sizeBytes = sizeBytes; }

    public Instant getInstalledAt() { return installedAt; }
    public void setInstalledAt(Instant installedAt) { this.installedAt = installedAt; }

    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
