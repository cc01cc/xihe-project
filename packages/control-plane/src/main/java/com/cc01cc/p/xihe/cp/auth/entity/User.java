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
     * task-1413 (1398 defect C): the user-facing email is optional. Self-registration may omit it
     * (a blank value is normalized to null), and the account stays reachable through its unique
     * username. The column is still unique: PostgreSQL treats NULLs as distinct, so any number of
     * accounts without an email coexist under the plain unique index without a partial index
     * (V194). Admin-created accounts still require an email (UserCreateRequest).
     */
    @Column(unique = true, length = 255)
    private String email;

    /**
     * PLAN-0565 ruling #7 + 决策 v29: unique account handle. Character rule is the shared
     * name-format rule ({@code NameFormat.PATTERN_SOURCE}: letters any case / Chinese
     * characters / digits, no leading digit, no spaces or symbols), capped at this column's
     * width (32). Backfilled/generated from the email local part when not supplied at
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
     * PLAN-0580: access-token epoch. Bumped in the same transaction as any
     * role change so already-issued access tokens stop authenticating on their
     * next request (the {@code tv} claim must match this column). Primitive
     * {@code int} is deliberate: a nullable wrapper would write NULL and trip
     * the NOT NULL constraint (spec/migration-v85.md §5).
     */
    @Column(name = "token_version", nullable = false)
    private int tokenVersion;

    /**
     * PLAN-0581: account lifecycle state (V86). A non-{@code ACTIVE} row cannot
     * log in or refresh. The field is initialized to {@code ACTIVE} in Java
     * (matching the column default) so an in-memory user is never null.
     */
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private UserStatus status = UserStatus.ACTIVE;

    /**
     * PLAN-0581: soft-delete marker. Non-null implies {@code status = DISABLED}
     * (V86 CHECK {@code ck_users_deleted_status}); v1 deletion is irreversible
     * (decision #3).
     */
    @Column(name = "deleted_at")
    private Instant deletedAt;

    /**
     * PLAN-0581: refresh-token epoch, carried as the {@code sv} claim. Disable,
     * soft-delete and administrator password reset bump it together with
     * {@link #tokenVersion} so <b>both</b> channels die in one transaction, while
     * a role change bumps only the access epoch (0580) and keeps refresh alive.
     *
     * <p>Primitive {@code int} is deliberate — a wrapper would write NULL and trip
     * the NOT NULL constraint (spec {@code migration-v86.md} §4).
     */
    @Column(name = "session_version", nullable = false)
    private int sessionVersion;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public User() {}

    /**
     * PLAN-0610 W4a: {@code users.role} is no longer mapped. The instance tier lives in
     * {@code grant_preset_bindings} (V88 copied it, W3-2a exposes the binding API) and V89 drops the
     * column, so account creation no longer takes a role: {@code GrantDefaultService
     * .ensureUserDefault} writes the USER binding in the same transaction.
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
     * PLAN-0565: deterministic username fallback derived from the email local
     * part — lowercase, non-alphanumerics stripped, truncated to 32; an empty
     * or digit-leading result gets the {@code user} prefix (ruling #7).
     * 决策 v29 (2026-11-04) only widens the character set for *caller-supplied* usernames; the
     * derived value stays lowercase ASCII, which is a strict subset of the shared rule, so it
     * needs no extra validation here.
     * Uniqueness is ensured by callers (registration loop / V82 backfill).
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

    /** PLAN-0580: observed by {@code JwtAuthenticationFilter} against the token {@code tv} claim. */
    public int getTokenVersion() { return tokenVersion; }
    public void setTokenVersion(int tokenVersion) { this.tokenVersion = tokenVersion; }

    /** PLAN-0580 I4: every role change bumps the epoch exactly once. */
    public void bumpTokenVersion() { this.tokenVersion = this.tokenVersion + 1; }

    /** PLAN-0581: the refresh epoch, observed by {@code AuthService.verifyRefresh} against the {@code sv} claim. */
    public int getSessionVersion() { return sessionVersion; }
    public void setSessionVersion(int sessionVersion) { this.sessionVersion = sessionVersion; }

    /** PLAN-0581: only a disable/soft-delete/password-reset bumps the refresh epoch. */
    public void bumpSessionVersion() { this.sessionVersion = this.sessionVersion + 1; }

    public UserStatus getStatus() { return status; }
    public void setStatus(UserStatus status) { this.status = status; }

    public Instant getDeletedAt() { return deletedAt; }
    public void setDeletedAt(Instant deletedAt) { this.deletedAt = deletedAt; }

    /**
     * PLAN-0581 I1: the single "may this account still be used" predicate. Login,
     * refresh and every admin write read it from the same row — no cached copy.
     */
    public boolean isUsable() {
        return status == UserStatus.ACTIVE && deletedAt == null;
    }
}
