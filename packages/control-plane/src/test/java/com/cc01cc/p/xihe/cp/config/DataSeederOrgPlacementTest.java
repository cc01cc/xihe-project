package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitMemberRepository;
import com.cc01cc.p.xihe.cp.policy.repository.OrgUnitReadRepository;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.UUID;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DataSeederOrgPlacementTest {

    @Test
    void firstOnboardingAccountIsPlacedInTheRootUnit() {
        OrgUnitReadRepository orgUnits = mock(OrgUnitReadRepository.class);
        OrgUnitMemberRepository orgUnitMembers = mock(OrgUnitMemberRepository.class);
        when(orgUnits.findUnit(DataSeeder.ROOT_ORG_UNIT_ID)).thenReturn(Optional.of(
                new OrgUnitReadRepository.UnitRow(
                        DataSeeder.ROOT_ORG_UNIT_ID, null, "Default organization",
                        "orgUnit.seedRoot", "root", 0)));

        DataSeeder seeder = new DataSeeder(null, null, null, null, null,
                orgUnits, orgUnitMembers, null, null, "jdbc:postgresql://localhost/test", false);
        User first = new User("first@example.invalid", "hash", "First");
        first.setId(UUID.randomUUID());

        seeder.placeHumanInRootUnit(first);

        verify(orgUnitMembers).place("human", first.getId(), DataSeeder.ROOT_ORG_UNIT_ID);
    }

    @Test
    void missingRootDoesNotFailTheAccountCreation() {
        OrgUnitReadRepository orgUnits = mock(OrgUnitReadRepository.class);
        OrgUnitMemberRepository orgUnitMembers = mock(OrgUnitMemberRepository.class);
        when(orgUnits.findUnit(DataSeeder.ROOT_ORG_UNIT_ID)).thenReturn(Optional.empty());

        DataSeeder seeder = new DataSeeder(null, null, null, null, null,
                orgUnits, orgUnitMembers, null, null, "jdbc:postgresql://localhost/test", false);
        User first = new User("first@example.invalid", "hash", "First");
        first.setId(UUID.randomUUID());

        seeder.placeHumanInRootUnit(first);

        verify(orgUnitMembers, org.mockito.Mockito.never())
                .place("human", first.getId(), DataSeeder.ROOT_ORG_UNIT_ID);
    }

    @Test
    void repeatedPlacementReusesTheSameIdempotentUpsert() {
        OrgUnitReadRepository orgUnits = mock(OrgUnitReadRepository.class);
        OrgUnitMemberRepository orgUnitMembers = mock(OrgUnitMemberRepository.class);
        when(orgUnits.findUnit(DataSeeder.ROOT_ORG_UNIT_ID)).thenReturn(Optional.of(
                new OrgUnitReadRepository.UnitRow(
                        DataSeeder.ROOT_ORG_UNIT_ID, null, "Default organization",
                        "orgUnit.seedRoot", "root", 0)));

        DataSeeder seeder = new DataSeeder(null, null, null, null, null,
                orgUnits, orgUnitMembers, null, null, "jdbc:postgresql://localhost/test", false);
        User first = new User("first@example.invalid", "hash", "First");
        first.setId(UUID.randomUUID());

        seeder.placeHumanInRootUnit(first);
        seeder.placeHumanInRootUnit(first);

        verify(orgUnitMembers, times(2))
                .place("human", first.getId(), DataSeeder.ROOT_ORG_UNIT_ID);
    }
}
