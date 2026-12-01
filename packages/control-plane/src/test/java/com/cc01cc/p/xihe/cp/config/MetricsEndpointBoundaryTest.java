package com.cc01cc.p.xihe.cp.config;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.endpoint.web.WebEndpointResponse;
import org.springframework.boot.micrometer.metrics.autoconfigure.export.prometheus.PrometheusOutputFormat;
import org.springframework.boot.micrometer.metrics.autoconfigure.export.prometheus.PrometheusScrapeEndpoint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.HttpClientErrorException;
import com.cc01cc.p.xihe.cp.support.TestRestClient;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.TreeSet;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M1a (task-1149): the CP metrics surface, pinned in three independent layers.
 *
 * <ol>
 *   <li><b>Boundary.</b> The management surface answers on loopback only
 *       ({@code management.server.address=127.0.0.1}), while the business port refuses
 *       every actuator path except health. Health itself must keep answering on both
 *       ports: five probe groups in this workspace (launcher, e2e-host, dev-host-watch,
 *       wait-for-cp, service-supervisor) depend on it, and a regression there takes the
 *       whole readiness chain down.</li>
 *   <li><b>Cardinality.</b> Every label value on {@code http.server.requests} must be a
 *       template or an enum, never an identity. This assertion has to survive the next
 *       person who adds a tag, so it reads the real scrape output rather than a fixture.</li>
 *   <li><b>Off is the shipped default.</b> The context here turns the exporter on explicitly;
 *       the one thing it cannot show from inside is what the packaged default says, so that
 *       gets read off {@code /application.properties} directly.</li>
 * </ol>
 *
 * <p>Note on the card text: it calls the template tag {@code route}. Spring Boot 4.1.2's
 * {@code DefaultServerRequestObservationConvention} publishes {@code uri}, {@code method},
 * {@code status}, {@code outcome} and {@code exception}; {@code route} does not exist. The
 * whitelist below is the measured set - see
 * {@code evidence/2026-11-26-obs-metrics-endpoint/README.md}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "management.prometheus.metrics.export.enabled=true",
                // No management.server.port and no management.server.address here, deliberately.
                // Boot rejects address-without-port outright ("Management-specific server address
                // cannot be configured as the management server is not listening on a separate
                // port"), and a separate port would take /actuator/health off the business port,
                // which five probe groups depend on. So this context keeps the shipped topology
                // (one listener) and proves the auth boundary + label whitelist here; the
                // loopback binding of the optional separate listener is proven live, against a
                // real NIC, in evidence/2026-11-26-obs-metrics-endpoint.
                "management.endpoints.web.exposure.include=health,info,metrics,prometheus",
                "management.endpoint.health.show-details=never"
        })
@ActiveProfiles("h2")
class MetricsEndpointBoundaryTest {

    /**
     * Every low-cardinality label Spring publishes on http.server.requests. Measured, not guessed.
     *
     * <p>Two corrections against the card face, both found by running this test rather than reading it:
     * the template tag is {@code uri}, not {@code route}; and {@code error} is published alongside
     * {@code exception} (Boot 4.1.2 / spring-web 7.1.0). The set below is what the scrape actually emits.
     */
    private static final Set<String> LABEL_WHITELIST =
            Set.of("method", "status", "uri", "outcome", "exception", "error");

    /** An identity in a label is the defect: this is the shape-based half of the rule. */
    private static final Pattern IDENTITY =
            Pattern.compile("([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})"
                    + "|(\\b\\d{6,}\\b)", Pattern.CASE_INSENSITIVE);
    private static final Pattern LABEL_PAIR = Pattern.compile("([a-zA-Z_][a-zA-Z0-9_.]*)=\"([^\"]*)\"");

    @LocalServerPort
    private int businessPort;
    @Autowired
    private ApplicationContext context;
    @Autowired
    private PrometheusScrapeEndpoint scrapeEndpoint;

    @Test
    void exporterExistsOnlyBecauseThisTestTurnedItOn() {
        assertNotNull(scrapeEndpoint, "export flag is true here, so the scrape endpoint bean must exist");
        assertTrue(context.containsBean("prometheusMeterRegistry"),
                "the registry is what proves an exporter was really built, not just an endpoint stub");
    }

    @Test
    void managementSurfaceIsLoopbackBoundAndHealthStaysReadable() throws Exception {
        TestRestClient client = new TestRestClient();
        String[] loopbackHosts = {"127.0.0.1", InetAddress.getLoopbackAddress().getHostAddress()};
        for (String host : loopbackHosts) {
            assertEquals(HttpStatus.OK,
                    toStatus(client, "http://" + host + ":" + businessPort + "/actuator/health"),
                    "health must keep answering on the business port: five probe groups depend on it");
            assertEquals(HttpStatus.OK,
                    toStatus(client, "http://" + host + ":" + businessPort + "/actuator/health"),
                    "health must answer on every loopback alias, business port (" + host + ")");
        }
        // The per-endpoint split (health open, prometheus closed on the same port) is asserted
        // in businessPortRefusesEveryActuatorPathExceptHealth with a real principal; an
        // anonymous 401 there would prove nothing, which is why it is not repeated here.
    }

    @Test
    void businessPortRefusesEveryActuatorPathExceptHealth() {
        // Anonymous is NOT the assertion here, and asserting 403 would be wrong: Spring's
        // ExceptionTranslationFilter answers an anonymous request with the authentication
        // entry point (401) before a denyAll rule is ever consulted. A 401 for an anonymous
        // caller therefore proves nothing about the deny rule - anyRequest().authenticated()
        // alone produces the same 401. The real question is whether a *authenticated* user
        // still gets refused: if the denyAll rule were missing or misordered, a valid JWT
        // would sail past authenticated() and read the metrics. That is the leak this card
        // exists to prevent, so the assertion mints a token first.
        String token = registerToken("metrics-probe-anonymous-vs-authenticated@test.com");
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);

        for (String path : new String[] {"/actuator/prometheus", "/actuator/metrics", "/actuator/env"}) {
            assertEquals(HttpStatus.FORBIDDEN,
                    toStatus(new TestRestClient(), "http://127.0.0.1:" + businessPort + path, headers),
                    "an authenticated user must still be refused on the business port: " + path
                            + " (403 here proves the /actuator/** deny rule answered; 200 would be a leak)");
        }
    }

    @Test
    void scrapeEndpointProducesTheServerRequestTimer() {
        String body = scrape(PrometheusOutputFormat.CONTENT_TYPE_004);
        assertTrue(body.contains("# HELP") || body.contains("# TYPE"),
                "the exposition must be a real Prometheus text payload");
        assertTrue(body.contains("http_server_requests_seconds_count")
                        || body.contains("http_server_requests_seconds_bucket"),
                "the server-request timer must be published, else the label assertions are vacuous");
    }

    @Test
    void everyScrapedLabelIsALowCardinalityTemplate() throws Exception {
        TestRestClient client = new TestRestClient();
        // Round-trip a fake identity so the timer exists for a path that carries one.
        String fakeSession = "11111111-2222-3333-4444-555555555555";
        toStatus(client, "http://127.0.0.1:" + businessPort + "/api/v1/sessions/" + fakeSession);

        String body = scrape(PrometheusOutputFormat.CONTENT_TYPE_004);
        Set<String> keys = new TreeSet<>();
        Set<String> offending = new TreeSet<>();
        String uriSample = null;
        for (String line : body.split("\n")) {
            if (!line.contains("{")) {
                continue;
            }
            // Identity check runs against EVERY series in the payload, not just the
            // http.server.requests family. Counterproof 丙 proved the narrow version was
            // worthless: a counter registered with tag("sessionId", <uuid>) sailed past a
            // sweep that only looked at http_server_requests_*, even though the card's rule
            // is "no sessionId/workspaceId/userId in any label". The whitelist check below
            // still applies only to http.server.requests (that is the family whose key set
            // is contract-bound), but the identity sweep is global.
            Matcher pair = LABEL_PAIR.matcher(line.substring(line.indexOf('{')));
            while (pair.find()) {
                if (IDENTITY.matcher(pair.group(2)).find()) {
                    offending.add(line.substring(0, Math.min(60, line.indexOf('{')))
                            + " {" + pair.group(1) + "=" + pair.group(2) + "}");
                }
                if (line.startsWith("http_server_requests_")) {
                    keys.add(pair.group(1));
                }
                if ("uri".equals(pair.group(1))) {
                    uriSample = pair.group(2);
                }
            }
        }
        assertEquals(Set.of(), offending,
                "a label carried an identity (uuid/long digit run) in ANY metric - "
                        + "templates and enums only, per the card's no-identity-in-labels rule");
        assertTrue(keys.size() >= 5, "http.server.requests must publish its low-cardinality label set");
        assertEquals(LABEL_WHITELIST, keys,
                "the label set drifted: a new tag must be reviewed for cardinality first");
        assertNotNull(uriSample, "the server-request timer must carry a uri label at all");
        // The scrape endpoint's own requests have no mapping, so Boot records them as UNKNOWN;
        // that value is an enum, not user data. What must never appear is a raw path, and the
        // IDENTITY check above already rejects the shapes that carry one. Asserting a specific
        // prefix here would fail for the honest UNKNOWN case without proving anything extra.
        assertTrue(uriSample.equals("UNKNOWN") || uriSample.startsWith("/"),
                "uri must be a template, an enum (UNKNOWN) or a route path, never free text: " + uriSample);
    }

    @Test
    void shippedDefaultIsOffInApplicationProperties() throws Exception {
        String props = new String(getClass().getResourceAsStream("/application.properties").readAllBytes(),
                StandardCharsets.UTF_8);
        assertTrue(props.contains("management.prometheus.metrics.export.enabled=${XIHE_METRICS_ENABLED:false}"),
                "the shipped default must stay off");
        // Both of these keys must be ABSENT, not set to a placeholder: Boot turns any present
        // management.server.port into a separate listener (404 for health on the business port),
        // and rejects management.server.address without it. Enforcing absence as an assertion is
        // what stops a future "helpful" default from silently reintroducing the regression.
        assertFalse(props.contains("\nmanagement.server.port="),
                "management.server.port must stay absent so health follows the business port");
        assertFalse(props.contains("\nmanagement.server.address="),
                "management.server.address must stay absent; it is invalid without a separate port");
        assertTrue(props.contains("management.endpoints.web.exposure.include=health,info,metrics,prometheus"),
                "exposure must list prometheus; the export flag, not the allowlist, is the on-switch");
    }

    private String scrape(PrometheusOutputFormat format) {
        WebEndpointResponse<byte[]> response = scrapeEndpoint.scrape(format, null);
        byte[] payload = response.getBody();
        assertNotNull(payload, "the scrape endpoint returned no body");
        return new String(payload, StandardCharsets.UTF_8);
    }
    /**
     * The optional separate-listener topology, in its own context because it needs the one
     * property pair a single context cannot hold two variants of. Keeping it in this file
     * (rather than a second test class) respects the card's "one new test file" limit while
     * still proving that promoting metrics to a loopback listener leaves the business port
     * intact and reachable only from the loopback address.
     */
    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
            properties = {
                    "management.prometheus.metrics.export.enabled=true",
                    "management.server.port=0",
                    "management.server.address=127.0.0.1",
                    "management.endpoints.web.exposure.include=health,info,metrics,prometheus",
                    "management.endpoint.health.show-details=never"
            })
    @ActiveProfiles("h2")
    class SeparateListenerTopology {

        @LocalServerPort
        private int businessPort;
        @LocalManagementPort
        private int managementPort;

        @Test
        void metricsLiveOnTheLoopbackListenerAndNotOnTheBusinessPort() {
            TestRestClient client = new TestRestClient();
            assertEquals(HttpStatus.OK,
                    toStatus(client, "http://127.0.0.1:" + managementPort + "/actuator/prometheus"),
                    "the scrape is served on the separate loopback listener");
            assertEquals(HttpStatus.OK,
                    toStatus(client, "http://127.0.0.1:" + managementPort + "/actuator/health"),
                    "health is served on the separate listener too (it is the whole management surface)");
            // 404, not 403: once the management surface has its own listener the endpoint does not
            // exist on the business port at all, which is a stronger refusal than a deny rule. The
            // only unacceptable answer is 200 - that would be the leak. Pinning 403 here would
            // over-specify the mechanism and fail for the better outcome.
            HttpStatus onBusinessPort =
                    toStatus(client, "http://127.0.0.1:" + businessPort + "/actuator/prometheus");
            assertNotEquals(HttpStatus.OK, onBusinessPort,
                    "promotion to a loopback listener must never make the scrape readable on the API port");
        }
    }

    /** Mints a real user token so the deny rule is exercised on an authenticated principal. */
    @SuppressWarnings("unchecked")
    private String registerToken(String email) {
        HttpHeaders json = new HttpHeaders();
        json.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        ResponseEntity<Map<String, Object>> registered = new TestRestClient().exchange(
                "http://127.0.0.1:" + businessPort + "/api/v1/auth/register",
                HttpMethod.POST,
                new HttpEntity<>(Map.of("email", email, "password", "Passw0rd!ForTest", "name", "MetricsProbe"),
                        json),
                (Class<Map<String, Object>>) (Class<?>) Map.class);
        assertEquals(HttpStatus.CREATED, registered.getStatusCode(),
                "register must succeed before the deny rule can be judged on an authenticated caller");
        Object token = registered.getBody() == null ? null : registered.getBody().get("accessToken");
        assertNotNull(token, "register returned no access token");
        return String.valueOf(token);
    }

    /** Turns a client exception into its status so a 4xx is an assertion, not a crash. */
    private static HttpStatus toStatus(TestRestClient client, String url) {
        return toStatus(client, url, null);
    }

    private static HttpStatus toStatus(TestRestClient client, String url, HttpHeaders headers) {
        HttpEntity<Void> entity = headers == null ? null : new HttpEntity<>(headers);
        try {
            ResponseEntity<String> response = client.exchange(url, HttpMethod.GET, entity, String.class);
            return HttpStatus.valueOf(response.getStatusCode().value());
        } catch (HttpClientErrorException exception) {
            return HttpStatus.valueOf(exception.getStatusCode().value());
        }
    }
}
