package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.OffsetDateTime;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1383 环境读数：JVM 时钟 vs 数据库时钟。
 *
 * <p>为什么留这条探针：{@code AgentRunTokenService} 的 {@code issued_at} 来自 JVM，而撤销用的是 DB
 * 的 {@code CURRENT_TIMESTAMP}。Docker Desktop 下容器时钟与宿主不同源（实测测试 PG 慢 2.6 s），
 * 这个偏差是把 {@code ck_agent_run_tokens_revoke_after_issue} 打成红的直接原因。把它印出来，
 * 下一个人看到「签发早于撤销却违反约束」时不必再从头怀疑。
 *
 * <p>它不是恒绿：断言「DB 时钟在走」+「两次采样单调递增」+「偏差在 ±60 s 内」。时钟被冻结、
 * 被换成常量、或两钟差到分钟级，这条都会红。真正的**行为**回归（不依赖机器时钟）在
 * {@code AgentRunTokenRevokeSkewTest}。
 */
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
