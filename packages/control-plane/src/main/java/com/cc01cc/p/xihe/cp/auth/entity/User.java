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

    /**
     * The user-facing email is optional. Self-registration may omit it (a blank value is
     * normalized to null), and the account stays reachable through its unique username. The
     * column is still unique: PostgreSQL treats NULLs as distinct, so any number of accounts
     * without an email coexist under the plain unique index without a partial index.
     * Admin-created accounts still require an email (UserCreateRequest).
     */
    @Column(unique = true, length = 255)
    private String email;

    /**
     * Unique account handle. Character rule is the shared
     * name-format rule ({@code NameFormat.PATTERN_SOURCE}: letters any case / Chinese
     * characters / digits, no leading digit, no spaces or symbols), capped at this column's
     * width (32). Generated from the email local part when not supplied at
     * registration; generated handles stay inside the rule (lowercase alphanumerics).
     */
    @Column(nullable = false, unique = true, length = 32)
    private String username;

    @Column(name = "password_hash", nullable = false, length = 255)
    private String passwordHash;

    @Column(length = 100)
    private String name;

    @Column(length = 512)
    private String avatar;

    /**
     * Access-token epoch. Bumped in the same transaction as any
     * role change so already-issued access tokens stop authenticating on their
     * next request (the {@code tv} claim must match this column). Primitive
     * {@code int} is deliberate: a nullable wrapper would write NULL and trip
     * the NOT NULL constraint.
     */
    @Column(name = "token_version", nullable = false)
    private int tokenVersion;

    /**
     * Account lifecycle state. A non-{@code ACTIVE} row cannot
     * log in or refresh. The field is initialized to {@code ACTIVE} in Java
     * (matching the column default) so an in-memory user is never null.
     */
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private UserStatus status = UserStatus.ACTIVE;

    /**
     * Soft-delete marker. Non-null implies {@code status = DISABLED}
     * (the {@code ck_users_deleted_status} CHECK); soft deletion is irreversible.
     */
    @Column(name = "deleted_at")
    private Instant deletedAt;

    /**
     * Refresh-token epoch, carried as the {@code sv} claim. Disable,
     * soft-delete and administrator password reset bump it together with
     * {@link #tokenVersion} so <b>both</b> channels die in one transaction, while
     * a role change bumps only the access epoch and keeps refresh alive.
     *
     * <p>Primitive {@code int} is deliberate — a wrapper would write NULL and trip
     * the NOT NULL constraint.
     */
    @Column(name = "session_version", nullable = false)
    private int sessionVersion;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public User() {}

    /**
     * The instance tier lives in {@code grant_preset_bindings}, not in a
     * {@code users.role} column: account creation does not take a role, and
     * {@code GrantDefaultService.ensureUserDefault} writes the USER binding in the same transaction.
     */
    public User(String email, String passwordHash, String name) {
        this(email, passwordHash, name, defaultUsernameFromEmail(email));
    }

    public User(String email, String passwordHash, String name, String username) {
        this.email = email;
        this.username = username;
        this.passwordHash = passwordHash;
        this.name = name;
    }

    /**
     * Deterministic username fallback derived from the email local
     * part — lowercase, non-alphanumerics stripped, truncated to 32; an empty
     * or digit-leading result gets the {@code user} prefix.
     * Only caller-supplied usernames accept the wider {@link NameFormat} character set; the
     * derived value stays lowercase ASCII, which is a strict subset of that rule, so it
     * needs no extra validation here.
     * Uniqueness is ensured by callers (the registration loop).
     */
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

    /** Observed by {@code JwtAuthenticationFilter} against the token {@code tv} claim. */
    public int getTokenVersion() { return tokenVersion; }
    public void setTokenVersion(int tokenVersion) { this.tokenVersion = tokenVersion; }

    /** Every role change bumps the epoch exactly once. */
    public void bumpTokenVersion() { this.tokenVersion = this.tokenVersion + 1; }

    /** The refresh epoch, observed by {@code AuthService.verifyRefresh} against the {@code sv} claim. */
    public int getSessionVersion() { return sessionVersion; }
    public void setSessionVersion(int sessionVersion) { this.sessionVersion = sessionVersion; }

    /** Only a disable/soft-delete/password-reset bumps the refresh epoch. */
    public void bumpSessionVersion() { this.sessionVersion = this.sessionVersion + 1; }

    public UserStatus getStatus() { return status; }
    public void setStatus(UserStatus status) { this.status = status; }

    public Instant getDeletedAt() { return deletedAt; }
    public void setDeletedAt(Instant deletedAt) { this.deletedAt = deletedAt; }

    /**
     * The single "may this account still be used" predicate. Login,
     * refresh and every admin write read it from the same row — no cached copy.
     */
    public boolean isUsable() {
        return status == UserStatus.ACTIVE && deletedAt == null;
    }
}
