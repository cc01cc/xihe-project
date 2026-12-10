package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.calendar.CalendarRepository;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-2021 requirement 11: every creation path leaves the new principal with a default calendar.
 *
 * <p>{@code V252} backfills only subjects that already existed at migration time. The seeded
 * administrator is the one creation path that runs <em>after</em> that migration on a fresh boot,
 * so this class asserts the boot itself, not a fixture that happens to look like it. The database
 * is a per-class clone of the migrated template plus the real {@code DataSeeder} run, and the
 * second seed run is the restart a deployment actually performs.</p>
 */
class DataSeederDefaultCalendarIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private UserRepository users;

    @Autowired
    private CalendarRepository calendars;

    @Autowired
    private DataSeeder dataSeeder;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void theBootedAdminHasExactlyOneDefaultCalendar() {
        User admin = users.findByEmail("admin@xihe.local").orElseThrow();

        assertTrue(calendars
                .findFirstByOwnerPrincipalKindAndOwnerPrincipalIdAndDefaultCalendarTrue(
                        "human", admin.getId())
                .isPresent(),
                "DataSeeder must create the seeded admin's calendar after V252 has already run");
        assertEquals(1, jdbc.queryForObject(
                "SELECT count(*) FROM calendars WHERE owner_principal_kind = 'human'"
                        + " AND owner_principal_id = ? AND is_default",
                Integer.class, admin.getId()),
                "one principal has at most one default calendar: a second row is a data defect");
    }

    @Test
    void theAdminReadsTheDefaultCalendarOverHttp() {
        ResponseEntity<Map> response = restClient.exchange(
                url("/api/v1/calendar/calendars"),
                HttpMethod.GET, new HttpEntity<>(adminHeaders()), Map.class);
        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));

        List<Map<String, Object>> rows = (List<Map<String, Object>>) response.getBody().get("calendars");
        List<Map<String, Object>> humanDefaults = rows.stream()
                .filter(row -> "human".equals(row.get("ownerPrincipalKind")))
                .filter(row -> Boolean.TRUE.equals(row.get("defaultCalendar")))
                .toList();
        assertEquals(1, humanDefaults.size(),
                "the seeded admin owns exactly one human default calendar; agent calendars"
                        + " are owned by the same human but are a different owner kind");
        assertNotNull(humanDefaults.get(0).get("id"));
    }

    @Test
    void aSeederRestartDoesNotCreateASecondDefaultCalendar() {
        int before = countDefaultCalendars();

        dataSeeder.run();

        assertEquals(before, countDefaultCalendars(),
                "the seed is idempotent: a restart must not insert a second default calendar");
    }

    private int countDefaultCalendars() {
        Integer value = jdbc.queryForObject(
                "SELECT count(*) FROM calendars WHERE is_default", Integer.class);
        return value == null ? 0 : value;
    }

    private HttpHeaders adminHeaders() {
        ResponseEntity<Map> login = restClient.postForEntity(
                url("/api/v1/auth/login"),
                Map.of("identifier", "admin@xihe.local", "password", DataSeeder.seededAdminPassword()),
                Map.class);
        assertEquals(HttpStatus.OK, login.getStatusCode());
        String token = (String) login.getBody().get("accessToken");
        assertNotNull(token);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return headers;
    }
}
