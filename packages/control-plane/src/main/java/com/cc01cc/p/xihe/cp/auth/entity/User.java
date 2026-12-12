package com.cc01cc.p.xihe.cp.auth.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "users")
public class User {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;
    @Column(unique = true, length = 255)
    private String email;
    @Column(nullable = false, unique = true, length = 32)
    private String username;
    @Column(name = "password_hash", nullable = false, length = 255)
    private String passwordHash;
    @Column(length = 100)
    private String name;
    @Column(length = 512)
    private String avatar;
    @Column(name = "token_version", nullable = false)
    private int tokenVersion;
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private UserStatus status = UserStatus.ACTIVE;
    @Column(name = "deleted_at")
    private Instant deletedAt;
    @Column(name = "session_version", nullable = false)
    private int sessionVersion;
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;
    public User() {}
    public User(String email, String passwordHash, String name) {
        this(email, passwordHash, name, defaultUsernameFromEmail(email));
    }
    public User(String email, String passwordHash, String name, String username) {
        this.email = email;
        this.username = username;
        this.passwordHash = passwordHash;
        this.name = name;
    }
    public static String defaultUsernameFromEmail(String email) {
        String cleaned = email == null ? ""
                : email.toLowerCase().split("@", 2)[0].replaceAll("[^a-z0-9]", "");
        if (cleaned.length() > 32) {
            cleaned = cleaned.substring(0, 32);
        }
        if (cleaned.isEmpty() || !cleaned.matches("[a-z].*")) {
            cleaned = ("user" + cleaned);
            if (cleaned.length() > 32) {
                cleaned = cleaned.substring(0, 32);
            }
        }
        return cleaned;
    }
    @PrePersist
    protected void onCreate() {
        createdAt = Instant.now();
        updatedAt = Instant.now();
    }
    @PreUpdate
    protected void onUpdate() {
        updatedAt = Instant.now();
    }
    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }
    public String getEmail() { return email; }
    public void setEmail(String email) { this.email = email; }
    public String getUsername() { return username; }
    public void setUsername(String username) { this.username = username; }
    public String getPasswordHash() { return passwordHash; }
    public void setPasswordHash(String passwordHash) { this.passwordHash = passwordHash; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getAvatar() { return avatar; }
    public void setAvatar(String avatar) { this.avatar = avatar; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
    public int getTokenVersion() { return tokenVersion; }
    public void setTokenVersion(int tokenVersion) { this.tokenVersion = tokenVersion; }
    public void bumpTokenVersion() { this.tokenVersion = this.tokenVersion + 1; }
    public int getSessionVersion() { return sessionVersion; }
    public void setSessionVersion(int sessionVersion) { this.sessionVersion = sessionVersion; }
    public void bumpSessionVersion() { this.sessionVersion = this.sessionVersion + 1; }
    public UserStatus getStatus() { return status; }
    public void setStatus(UserStatus status) { this.status = status; }
    public Instant getDeletedAt() { return deletedAt; }
    public void setDeletedAt(Instant deletedAt) { this.deletedAt = deletedAt; }
    public boolean isUsable() {
        return status == UserStatus.ACTIVE && deletedAt == null;
    }
}
