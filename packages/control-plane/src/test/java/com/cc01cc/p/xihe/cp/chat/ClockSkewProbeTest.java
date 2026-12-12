package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import java.time.Instant;
import java.time.OffsetDateTime;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClockSkewProbeTest extends AbstractIntegrationTest {
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Test
    void databaseClockIsLiveAndComparableToTheJvm() {
        Instant before = Instant.now();
        OffsetDateTime first = jdbcTemplate.queryForObject("select now()", OffsetDateTime.class);
        Instant after = Instant.now();
        assertNotNull(first);
        long skewMs = first.toInstant().toEpochMilli() - (before.toEpochMilli() + after.toEpochMilli()) / 2;
        System.out.println("[clock-skew] jvmBefore=" + before + " dbNow=" + first.toInstant()
                + " jvmAfter=" + after + " skewMs=" + skewMs);
        assertTrue(Math.abs(skewMs) < 60_000,
                "JVM 与 DB 时钟相差超过 60 s，本读数不可信：skewMs=" + skewMs);
        OffsetDateTime second = jdbcTemplate.queryForObject("select now()", OffsetDateTime.class);
        assertNotNull(second);
        assertTrue(second.toInstant().isAfter(first.toInstant()),
                "DB 时钟必须真的在走（两次采样严格递增），否则这个偏差读数是假的："
                        + first.toInstant() + " → " + second.toInstant());
    }
}
