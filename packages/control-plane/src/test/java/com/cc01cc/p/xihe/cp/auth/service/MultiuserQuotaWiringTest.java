package com.cc01cc.p.xihe.cp.auth.service;


import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.auth.repository.InstanceOwnerRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * MULTIUSER-001 wiring: the two simplest hard doors must stay open when the policy is the
 * default {@code 0 = unlimited} and must refuse with {@code 409 PRINCIPAL_QUOTA_EXCEEDED} when a
 * positive cap is configured. The service's own SQL is stubbed because the arithmetic and the
 * refusal shape are the unit under test; the real PostgreSQL lane covers the queries.
 */
class MultiuserQuotaWiringTest {

    private static final UUID USER = UUID.fromString("11111111-1111-4111-8111-111111111111");

    private ConfigService config;
    private UserRepository users;
    private InstanceOwnerRepository owners;
    private JdbcTemplate jdbc;
    private MultiuserUsageService usage;

    @BeforeEach
    void setUp() {
        config = mock(ConfigService.class);
        users = mock(UserRepository.class);
        owners = mock(InstanceOwnerRepository.class);
        jdbc = mock(JdbcTemplate.class);
        TransactionTemplate transactions = mock(TransactionTemplate.class);
        org.mockito.Mockito.doAnswer(invocation -> {
            ((java.util.function.Consumer<org.springframework.transaction.TransactionStatus>)
                    invocation.getArgument(0)).accept(null);
            return null;
        }).when(transactions).executeWithoutResult(org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.doAnswer(invocation -> {
            ((org.springframework.transaction.support.TransactionCallback<?>)
                    invocation.getArgument(0)).doInTransaction(null);
            return null;
        }).when(transactions).execute(org.mockito.ArgumentMatchers.any());
        usage = new MultiuserUsageService(config, users, owners, jdbc, transactions);
        when(owners.lockSingleton()).thenReturn(Optional.empty());
        when(users.findByIdForUpdate(USER)).thenReturn(Optional.of(
                new User("quota@test.com", "hash", "Quota", "quota")));
    }

    @Test
    void zeroMeansUnlimitedForBothCountGates() {
        when(config.resolve(anyString(), anyString(), any(), any())).thenReturn("0");

        usage.requireUserCreateAllowed();
        usage.requireWorkspaceCreateAllowed(USER);
    }

    @Test
    void userCapRefusesTheNextAccount() {
        when(config.resolve(anyString(), anyString(), any(), any())).thenReturn("1");
        when(jdbc.queryForObject(anyString(), eq(Long.class), any(Object[].class)))
                .thenReturn(1L);

        CpApiException refused = assertThrows(CpApiException.class,
                usage::requireUserCreateAllowed);

        assertEquals("PRINCIPAL_QUOTA_EXCEEDED", refused.getCode());
        assertEquals(409, refused.getStatus().value());
        assertEquals("maxUsers", refused.getExtra().get("metric"));
    }

    @Test
    void workspaceCapRefusesTheNextWorkspace() {
        when(config.resolve(anyString(), anyString(), any(), any())).thenReturn("1");
        when(jdbc.queryForObject(anyString(), eq(Long.class), any(UUID.class)))
                .thenReturn(1L);

        CpApiException refused = assertThrows(CpApiException.class,
                () -> usage.requireWorkspaceCreateAllowed(USER));

        assertEquals("PRINCIPAL_QUOTA_EXCEEDED", refused.getCode());
        assertEquals("maxWorkspacesPerUser", refused.getExtra().get("metric"));
    }

    @Test
    void sessionCapRefusesTheNextActiveSession() {
        when(config.resolve(anyString(), anyString(), any(), any())).thenReturn("1");
        when(jdbc.queryForObject(anyString(), eq(Long.class), any(Object[].class)))
                .thenReturn(1L);

        CpApiException refused = assertThrows(CpApiException.class,
                () -> usage.requireSessionCreateAllowed(USER));

        assertEquals("PRINCIPAL_QUOTA_EXCEEDED", refused.getCode());
        assertEquals("maxActiveSessionsPerUser", refused.getExtra().get("metric"));
    }

    @Test
    void fileAndHarnessByteCapsUseOverflowSafeArithmeticAndAcceptTheExactLimit() {
        when(config.resolve(anyString(), anyString(), any(), any())).thenReturn("10");
        when(jdbc.queryForObject(anyString(), eq(Long.class), any(Object[].class)))
                .thenReturn(5L);

        usage.requireBlobBytesAllowed(USER, 5L);
        usage.requireHarnessImportBytesAllowed(USER, 5L);

        CpApiException blob = assertThrows(CpApiException.class,
                () -> usage.requireBlobBytesAllowed(USER, 6L));
        assertEquals("maxBlobBytesPerUser", blob.getExtra().get("metric"));
        CpApiException harness = assertThrows(CpApiException.class,
                () -> usage.requireHarnessImportBytesAllowed(USER, 6L));
        assertEquals("maxHarnessImportBytesPerUser", harness.getExtra().get("metric"));
    }

    @Test
    void usageReadsDeclareTheirAuthoritativeProvenance() {
        when(config.resolve(anyString(), anyString(), any(), any())).thenReturn("0");
        when(jdbc.queryForObject(anyString(), eq(Long.class), any(Object[].class)))
                .thenReturn(1L);

        assertEquals(MultiuserUsageService.SOURCE, usage.instanceUsage().source());
        assertEquals(MultiuserUsageService.SOURCE, usage.usageFor(USER).source());
    }
}
