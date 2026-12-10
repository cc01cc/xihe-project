package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.auth.repository.InstanceOwnerRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FirstRunContentSeedTriggerTest {

    @Test
    void retriesAPendingGroupOnTheNextBootstrapStatusEvenWhenNoFailureWasThrown() {
        UserRepository users = mock(UserRepository.class);
        InstanceOwnerRepository owner = mock(InstanceOwnerRepository.class);
        FirstRunContentSeeder seeder = mock(FirstRunContentSeeder.class);
        DbLockTimeout lockTimeout = mock(DbLockTimeout.class);
        PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        TransactionStatus transaction = mock(TransactionStatus.class);
        FirstRunContentSeedTrigger trigger = new FirstRunContentSeedTrigger(
                users, owner, seeder, lockTimeout, transactionManager,
                FirstRunContentSeeder.MODE_AUTO);

        User admin = new User("admin@example.test", "hash", "Admin");
        admin.setId(UUID.randomUUID());
        when(seeder.needsRepair()).thenReturn(true, false);
        when(users.findAll(any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(admin)));
        when(transactionManager.getTransaction(any()))
                .thenReturn(transaction);

        trigger.retryIfPending();

        verify(lockTimeout).apply();
        verify(owner).lockSingleton();
        verify(seeder).seed(admin);
        verify(transactionManager).commit(transaction);
    }
}
