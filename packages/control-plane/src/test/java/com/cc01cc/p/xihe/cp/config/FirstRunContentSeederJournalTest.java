package com.cc01cc.p.xihe.cp.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The seed journal is a retry hint, never the content truth. A database reset leaves
 * `.first-run-seed-status.properties` behind; treating its "complete" rows as authoritative
 * made every later start skip the defaults (the 2026-12-09 review-stack incident).
 */
class FirstRunContentSeederJournalTest {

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
