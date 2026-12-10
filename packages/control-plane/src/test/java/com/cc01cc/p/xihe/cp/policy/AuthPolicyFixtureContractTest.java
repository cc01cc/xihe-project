package com.cc01cc.p.xihe.cp.policy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.cc01cc.p.xihe.cp.auth.AuthService;
import com.cc01cc.p.xihe.cp.auth.CapabilityProjectionService;
import com.cc01cc.p.xihe.cp.config.AccessTokenAuthenticator;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.JwtTokenProvider;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.auth.entity.UserStatus;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.auth.service.InstanceOwnershipService;
import com.cc01cc.p.xihe.cp.auth.service.MultiuserUsageService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import io.jsonwebtoken.JwtBuilder;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * Cross-language auth/policy fixture contract.
 *
 * <p>The JSON under {@code spec/fixtures/auth-policy/} is the input; this class runs it through
 * the production Java components. The Node verifier {@code verify.mjs} reads the same files and
 * checks the language-neutral reading rules, so both sides fail on a contract drift.</p>
 */
class AuthPolicyFixtureContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Path FIXTURE_DIR = locateFixtureDir();
    private static final UUID DEFAULT_USER_ID =
            UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final long FIXED_EPOCH_SECOND = 1796169600L;

    @Test
    void jwtVectorsMatchProductionSemantics() throws Exception {
        JsonNode root = read("jwt-vectors.json");
        JsonNode keys = root.path("testKeys");
        String accessSecret = keys.path("access_hmac_sha256").asText();
        JwtTokenProvider provider = new JwtTokenProvider(accessSecret, 900, 604800);

        for (JsonNode testCase : root.withArray("cases")) {
            boolean actual = "refresh".equals(testCase.path("kind").asText())
                    ? evaluateRefresh(testCase, provider, keys)
                    : evaluateAccess(testCase, provider, keys);
            assertEquals("accept".equals(testCase.path("expect").asText()), actual,
                    testCase.path("id").asText());
        }
    }

    @Test
    void bcryptVectorsMatchProductionSemantics() throws Exception {
        JsonNode root = read("bcrypt-vectors.json");
        BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();

        for (JsonNode vector : root.withArray("vectors")) {
            String id = vector.path("id").asText();
            String operation = vector.path("operation").asText();
            if ("matches".equals(operation)) {
                String password = vector.path("password").isNull()
                        ? null : vector.path("password").asText();
                boolean matched = encoder.matches(password, vector.path("hash").asText());
                assertEquals("match".equals(vector.path("expect").asText()), matched, id);
                if (vector.has("upgradeEncoding")) {
                    assertEquals(vector.path("upgradeEncoding").asBoolean(),
                            encoder.upgradeEncoding(vector.path("hash").asText()),
                            id + " upgradeEncoding");
                }
                continue;
            }
            String password = vector.path("password").asText();
            if ("accept".equals(vector.path("expect").asText())) {
                String encoded = encoder.encode(password);
                assertEquals(vector.path("encodedLength").asInt(), encoded.length(), id);
                assertTrue(encoded.startsWith(vector.path("encodedPrefix").asText()), id);
            } else {
                assertThrows(IllegalArgumentException.class, () -> encoder.encode(password), id);
            }
        }
    }

    @Test
    void atomVectorsMatchProductionSemantics() throws Exception {
        JsonNode root = read("atom-decisions.json");
        GrantIntersectionEvaluator evaluator = evaluatorWithScopes(root);

        for (JsonNode testCase : root.withArray("cases")) {
            String gate = testCase.path("gate").asText();
            String actual = switch (gate) {
                case "evaluate" -> evaluateAtoms(testCase, evaluator) ? "allow" : "deny";
                case "scope" -> evaluateScope(testCase) ? "allow" : "deny";
                case "capability" -> evaluateCapability(testCase) ? "allow" : "deny";
                case "parse" -> evaluateParse(testCase, evaluator) ? "allow" : "deny";
                case "grant-write" -> evaluateGrantWrite(testCase) ? "allow" : "deny";
                case "canonical" -> evaluateCanonical(testCase);
                default -> throw new IllegalStateException("Unknown gate: " + gate);
            };
            assertEquals(testCase.path("expect").asText(), actual, testCase.path("id").asText());
        }
    }

    @Test
    void manifestCoversEveryRequiredCategory() throws Exception {
        JsonNode manifest = read("manifest.json");
        JsonNode jwtRoot = read("jwt-vectors.json");
        JsonNode bcryptRoot = read("bcrypt-vectors.json");
        JsonNode atomRoot = read("atom-decisions.json");

        assertEquals(manifest.path("version").asInt(), jwtRoot.path("version").asInt());
        assertEquals(manifest.path("version").asInt(), bcryptRoot.path("version").asInt());
        assertEquals(manifest.path("version").asInt(), atomRoot.path("version").asInt());
        assertCoverage("jwt", jwtRoot.withArray("cases"),
                manifest.path("requiredCoverage").withArray("jwt"));
        assertCoverage("bcrypt", bcryptRoot.withArray("vectors"),
                manifest.path("requiredCoverage").withArray("bcrypt"));
        assertCoverage("atoms", atomRoot.withArray("cases"),
                manifest.path("requiredCoverage").withArray("atoms"));
    }

    private static boolean evaluateAccess(JsonNode testCase, JwtTokenProvider provider,
            JsonNode keys) {
        boolean fixed = "fixed".equals(testCase.path("timeMode").asText());
        Instant base = fixed ? Instant.ofEpochSecond(FIXED_EPOCH_SECOND) : Instant.now();
        String token = buildToken(testCase, keys, base);
        if (fixed) {
            return parsesAt(token, accessKey(keys), base);
        }
        UserRepository repository = mock(UserRepository.class);
        if (testCase.path("user").path("exists").asBoolean()) {
            when(repository.findById(any(UUID.class)))
                    .thenReturn(Optional.of(userFor(testCase)));
        } else {
            when(repository.findById(any(UUID.class))).thenReturn(Optional.empty());
        }
        return new AccessTokenAuthenticator(provider, repository).authenticate(token).isPresent();
    }

    private static boolean evaluateRefresh(JsonNode testCase, JwtTokenProvider provider,
            JsonNode keys) {
        String token = buildToken(testCase, keys, Instant.now());
        UserRepository repository = mock(UserRepository.class);
        if (testCase.path("user").path("exists").asBoolean()) {
            when(repository.findById(any(UUID.class)))
                    .thenReturn(Optional.of(userFor(testCase)));
        } else {
            when(repository.findById(any(UUID.class))).thenReturn(Optional.empty());
        }
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        AuthService service = new AuthService(repository, encoder, provider,
                mock(GrantDefaultService.class), mock(InstanceOwnershipService.class),
                mock(CapabilityProjectionService.class), mock(MultiuserUsageService.class),
                mock(com.cc01cc.p.xihe.cp.calendar.CalendarIdentitySupport.class));
        try {
            service.verifyRefresh(token);
            return true;
        } catch (IllegalArgumentException rejected) {
            return false;
        }
    }

    private static String buildToken(JsonNode testCase, JsonNode keys, Instant base) {
        if (testCase.has("tokenLiteral")) {
            return testCase.path("tokenLiteral").asText();
        }
        JsonNode claims = testCase.path("claims");
        JwtBuilder builder = Jwts.builder();
        if (claims.has("sub")) {
            builder.subject(claims.path("sub").asText());
        }
        copyClaim(claims, builder, "email", "email");
        copyClaim(claims, builder, "role", "role");
        copyClaim(claims, builder, "tv", "tv");
        copyClaim(claims, builder, "sv", "sv");
        copyClaim(claims, builder, "type", "type");
        copyClaim(claims, builder, "iss", "iss");
        copyClaim(claims, builder, "aud", "aud");
        copyClaim(claims, builder, "workspace_id", "workspace_id");
        if (claims.has("iatOffsetSeconds")) {
            builder.issuedAt(Date.from(base.plusSeconds(claims.path("iatOffsetSeconds").asLong())));
        }
        if (claims.has("nbfOffsetSeconds")) {
            builder.notBefore(Date.from(base.plusSeconds(claims.path("nbfOffsetSeconds").asLong())));
        }
        if (claims.has("expOffsetSeconds")) {
            builder.expiration(Date.from(base.plusSeconds(claims.path("expOffsetSeconds").asLong())));
        }

        String signingKey = testCase.path("signingKey").asText(
                "refresh".equals(testCase.path("kind").asText())
                        ? "refresh_hmac_sha256" : "access_hmac_sha256");
        if ("wrong_alg_hmac_sha512".equals(signingKey)) {
            SecretKey key = Keys.hmacShaKeyFor(
                    keys.path(signingKey).asText().getBytes(StandardCharsets.UTF_8));
            return builder.signWith(key, Jwts.SIG.HS512).compact();
        }
        String secret = "refresh_hmac_sha256".equals(signingKey)
                ? keys.path("access_hmac_sha256").asText() + "-refresh"
                : keys.path(signingKey).asText();
        SecretKey key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        return builder.signWith(key).compact();
    }

    private static void copyClaim(JsonNode claims, JwtBuilder builder, String name,
            String wireName) {
        if (!claims.has(name)) {
            return;
        }
        JsonNode value = claims.get(name);
        if (value.isNumber()) {
            builder.claim(wireName, value.asInt());
        } else {
            builder.claim(wireName, value.asText());
        }
    }

    private static boolean parsesAt(String token, SecretKey key, Instant now) {
        try {
            Jwts.parser().verifyWith(key).clock(() -> Date.from(now)).build()
                    .parseSignedClaims(token);
            return true;
        } catch (JwtException | IllegalArgumentException rejected) {
            return false;
        }
    }

    private static User userFor(JsonNode testCase) {
        JsonNode fixture = testCase.path("user");
        String subject = testCase.path("claims").path("sub").asText();
        UUID id = isUuid(subject) ? UUID.fromString(subject) : DEFAULT_USER_ID;
        User user = new User("fixture@example.invalid", "hash", "Fixture", "fixture");
        user.setId(id);
        user.setTokenVersion(fixture.path("tokenVersion").asInt());
        user.setSessionVersion(fixture.path("sessionVersion").asInt());
        if ("DISABLED".equals(fixture.path("status").asText())) {
            user.setStatus(UserStatus.DISABLED);
        }
        if (fixture.path("deleted").asBoolean(false)) {
            user.setDeletedAt(Instant.now());
        }
        return user;
    }

    private static boolean isUuid(String value) {
        try {
            UUID.fromString(value);
            return true;
        } catch (IllegalArgumentException rejected) {
            return false;
        }
    }

    private static SecretKey accessKey(JsonNode keys) {
        return Keys.hmacShaKeyFor(
                keys.path("access_hmac_sha256").asText().getBytes(StandardCharsets.UTF_8));
    }

    private static GrantIntersectionEvaluator evaluatorWithScopes(JsonNode root) {
        Map<String, ResourceIdentity.RootScope> scopes = new LinkedHashMap<>();
        root.path("scopes").properties().forEach(entry -> scopes.put(entry.getKey(),
                new ResourceIdentity.RootScope(
                        ResourceIdentity.ScopeKind.valueOf(
                                entry.getValue().path("kind").asText()),
                        entry.getValue().path("path").asText())));
        GrantIntersectionEvaluator evaluator = new GrantIntersectionEvaluator();
        evaluator.useScopeResolver(scopes::get);
        return evaluator;
    }

    private static boolean evaluateAtoms(JsonNode testCase,
            GrantIntersectionEvaluator evaluator) {
        List<Set<GrantIntersectionEvaluator.PermissionAtom>> path = new ArrayList<>();
        for (JsonNode level : testCase.withArray("levels")) {
            path.add(evaluator.parse(level.get("atoms")));
        }
        JsonNode request = testCase.path("request");
        PolicyRequest policyRequest = new PolicyRequest(
                request.path("tool").asText("fixture"),
                strings(request.get("actionClasses")),
                strings(request.get("resources")),
                ToolShape.valueOf(request.path("shape").asText("STRUCTURED")),
                "fixture-user", "fixture-workspace", "fixture-session", null, null);
        return evaluator.allows(policyRequest, path);
    }

    private static boolean evaluateScope(JsonNode testCase) {
        try {
            PermissionAtomCatalog.requireScopeCompatible(testCase.path("atom").asText(),
                    testCase.path("scopeType").asText());
            return true;
        } catch (CpApiException rejected) {
            assertEquals(testCase.path("problemCode").asText(), rejected.getCode(),
                    testCase.path("id").asText());
            return false;
        }
    }

    private static boolean evaluateCapability(JsonNode testCase) {
        try {
            new GrantIntersectionEvaluator.PermissionAtom(testCase.path("atom").asText(),
                    testCase.path("resource").asText("*"));
            return true;
        } catch (IllegalArgumentException rejected) {
            return false;
        }
    }

    private static boolean evaluateParse(JsonNode testCase,
            GrantIntersectionEvaluator evaluator) {
        try {
            evaluator.parse(testCase.get("atoms"));
            return true;
        } catch (IllegalArgumentException rejected) {
            return false;
        }
    }

    private static boolean evaluateGrantWrite(JsonNode testCase) {
        String resource = testCase.path("resource").asText();
        return switch (testCase.path("check").asText()) {
            case "unknownNamespace" -> !ResourceNamespaces.isUnknownNamespace(resource);
            case "grantability" -> ResourceNamespaces.grantabilityOf(resource)
                    == ResourceNamespaces.Grantability.GRANTABLE;
            default -> throw new IllegalStateException("Unknown grant-write check");
        };
    }

    private static String evaluateCanonical(JsonNode testCase) throws Exception {
        String canonical = canonicalJson(testCase.path("input"));
        assertEquals(testCase.path("canonicalJson").asText(), canonical,
                testCase.path("id").asText());
        assertEquals(testCase.path("sha256").asText(), sha256(canonical),
                testCase.path("id").asText() + " sha256");
        return "match";
    }

    private static String canonicalJson(JsonNode input) throws Exception {
        List<JsonNode> levels = new ArrayList<>();
        input.withArray("levels").forEach(levels::add);
        levels.sort(Comparator.comparing(level -> level.path("name").asText()));

        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode levelsOut = root.putArray("levels");
        for (JsonNode level : levels) {
            ObjectNode levelOut = levelsOut.addObject();
            ArrayNode atomsOut = levelOut.putArray("atoms");
            TreeSet<String> atoms = new TreeSet<>();
            for (JsonNode atom : level.withArray("atoms")) {
                atoms.add(canonicalAction(atom.path("actionClass").asText())
                        + "\u0000" + canonicalResource(atom.path("resource")));
            }
            for (String atom : atoms) {
                int separator = atom.indexOf('\u0000');
                ObjectNode atomOut = atomsOut.addObject();
                atomOut.put("actionClass", atom.substring(0, separator));
                atomOut.put("resource", atom.substring(separator + 1));
            }
            levelOut.put("name", level.path("name").asText());
        }

        ObjectNode request = root.putObject("request");
        ArrayNode actionsOut = request.putArray("actionClasses");
        TreeSet<String> actions = new TreeSet<>();
        for (JsonNode action : input.path("request").withArray("actionClasses")) {
            actions.add(canonicalAction(action.asText()));
        }
        actions.forEach(actionsOut::add);
        ArrayNode resourcesOut = request.putArray("resources");
        TreeSet<String> resources = new TreeSet<>();
        for (JsonNode resource : input.path("request").withArray("resources")) {
            resources.add(resource.asText().trim());
        }
        resources.forEach(resourcesOut::add);
        request.put("shape", input.path("request").path("shape").asText());
        return MAPPER.writeValueAsString(root);
    }

    private static String canonicalAction(String value) {
        if (value.startsWith("action:") || value.startsWith("cap:")) {
            return value;
        }
        return "action:" + value;
    }

    private static String canonicalResource(JsonNode value) {
        String text = value == null || value.isMissingNode() || value.isNull()
                ? "" : value.asText();
        return text.trim().isEmpty() ? "*" : text.trim();
    }

    private static String sha256(String value) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static void assertCoverage(String name, JsonNode cases, JsonNode required) {
        Set<String> categories = new LinkedHashSet<>();
        for (JsonNode testCase : cases) {
            categories.add(testCase.path("category").asText());
        }
        for (JsonNode category : required) {
            assertTrue(categories.contains(category.asText()),
                    name + " is missing required category: " + category.asText());
        }
    }

    private static List<String> strings(JsonNode array) {
        List<String> values = new ArrayList<>();
        if (array != null) {
            array.forEach(value -> values.add(value.asText()));
        }
        return values;
    }

    private static JsonNode read(String name) throws Exception {
        return MAPPER.readTree(Files.readString(FIXTURE_DIR.resolve(name)));
    }

    private static Path locateFixtureDir() {
        List<Path> candidates = List.of(
                Path.of("../../spec/fixtures/auth-policy"),
                Path.of("spec/fixtures/auth-policy"),
                Path.of("A03-xihe/spec/fixtures/auth-policy"));
        for (Path candidate : candidates) {
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("Cannot locate auth-policy fixtures; checked "
                + candidates);
    }
}
