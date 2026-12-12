package com.cc01cc.p.xihe.cp.calendar;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Component
public class CalendarDisplayNameDirectory {
    private final JdbcTemplate jdbcTemplate;
    public CalendarDisplayNameDirectory(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }
    public Optional<String> find(String ownerKind, UUID ownerId) {
        if (ownerId == null) {
            return Optional.empty();
        }
        String sql = CalendarSubject.OWNER_AGENT.equals(ownerKind)
                ? "SELECT NULLIF(BTRIM(name), '') FROM agent_principals WHERE id = ?"
                : "SELECT COALESCE(NULLIF(BTRIM(name), ''), NULLIF(BTRIM(username), ''),"
                        + " NULLIF(BTRIM(email), '')) FROM users WHERE id = ?";
        List<String> names = jdbcTemplate.query(sql,
                (rs, rowNum) -> rs.getString(1), ownerId);
        return names.stream().filter(name -> name != null && !name.isBlank()).findFirst();
    }
}
