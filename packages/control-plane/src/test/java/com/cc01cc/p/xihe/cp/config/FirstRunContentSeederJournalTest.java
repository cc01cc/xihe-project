package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The seed journal is a retry hint, never the content truth. A database reset leaves
 * `.first-run-seed-status.properties` behind; treating its "complete" rows as authoritative
 * made every later start skip the defaults (the 2026-12-09 review-stack incident).
 */
class FirstRunContentSeederJournalTest {

    @Test
    void freshRosterSeedsOnlyLeadAsDefaultTo() throws Exception {
        ConfigService config = mock(ConfigService.class);
        AgentPrincipalRepository repository = mock(AgentPrincipalRepository.class);
        User admin = mock(User.class);
        when(admin.getId()).thenReturn(UUID.randomUUID());
        List<AgentPrincipal> subjects = new ArrayList<>();
        for (String name : List.of("Lead", "WorkerA", "WorkerB")) {
            AgentPrincipal subject = mock(AgentPrincipal.class);
            when(subject.getId()).thenReturn(UUID.randomUUID());
            when(subject.getName()).thenReturn(name);
            subjects.add(subject);
        }
        for (FirstRunContentSeeder.GuardSeed guard : FirstRunContentSeeder.GUARD_SEEDS) {
            AgentPrincipal subject = mock(AgentPrincipal.class);
            when(subject.getId()).thenReturn(UUID.randomUUID());
            when(subject.getName()).thenReturn(guard.name());
            when(subject.isSystemPreset()).thenReturn(true);
            when(subject.getPresetId()).thenReturn(guard.presetId().toString());
            subjects.add(subject);
        }
        when(repository.findByCreatedByUserId(anyString())).thenReturn(subjects);
        when(config.envOverridden(anyString())).thenReturn(Map.of());
        when(config.layerEntries(anyString(), anyString(), isNull(), isNull())).thenReturn(Map.of());
        FirstRunContentSeeder seeder = new FirstRunContentSeeder(null, null, null, null, null, null,
                repository, null, null, null, null, null, "", "true", "", null, config,
                null, null, null, null, null);
        Method seed = FirstRunContentSeeder.class.getDeclaredMethod("seedDefaultAgentSet", User.class);
        seed.setAccessible(true);
        seed.invoke(seeder, admin);
        var values = org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(config).putLayer(eq("instance"), eq("agent-config"), values.capture(),
                eq("first-run-seed"), isNull(), isNull());
        JsonNode roster = new ObjectMapper().readTree((String) values.getValue().get("defaultParticipants"));
        assertEquals(7, roster.size());
        assertEquals(subjects.get(0).getId().toString(), roster.get(0).get("principalId").asText());
        assertEquals("to", roster.get(0).get("deliveryDefaults").get(0).asText());
        for (int i = 1; i < roster.size(); i++) {
            assertFalse(roster.get(i).has("deliveryDefaults"));
            assertEquals(i < 3 ? "MEMBER" : "GUARD", roster.get(i).get("role").asText());
            if (i >= 3) {
                assertTrue(!roster.get(i).has("respondPolicy")
                        || "MUTED".equals(roster.get(i).get("respondPolicy").asText()));
            }
        }
    }

    @Test
    void missingDatabaseContentRepairsEveryGroup() {
        assertEquals(FirstRunContentSeeder.JournalRepair.ALL,
                FirstRunContentSeeder.journalRepair(false, false, false));
        assertEquals(FirstRunContentSeeder.JournalRepair.ALL,
                FirstRunContentSeeder.journalRepair(false, true, true),
                "a journal on a database with no content at all describes another database");
        assertEquals(FirstRunContentSeeder.JournalRepair.ALL,
                FirstRunContentSeeder.journalRepair(true, false, true),
                "the seeded subjects are the content anchor");
    }

    @Test
    void missingStarterSkillsRepairsOnlyTheSkillsGroup() {
        assertEquals(FirstRunContentSeeder.JournalRepair.SKILLS,
                FirstRunContentSeeder.journalRepair(true, true, false));
    }

    @Test
    void completeDatabaseKeepsTheJournalUntouched() {
        assertEquals(FirstRunContentSeeder.JournalRepair.NONE,
                FirstRunContentSeeder.journalRepair(true, true, true));
    }
}
