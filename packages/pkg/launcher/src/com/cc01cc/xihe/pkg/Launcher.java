package com.cc01cc.xihe.pkg;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PLAN-0632 M2-3: the packaged launcher.
 *
 * <p>Why Java and not Node: the installer must work on a clean Windows machine with no Node,
 * Python, Java or Docker installed. The package already ships a jlink Java runtime for the
 * control plane (D32-02 measurement), so the launcher reuses that runtime instead of adding a
 * second ~80 MB runtime just to execute a few hundred lines of supervision logic.
 *
 * <p>What it does (the same five-phase contract as {@code packages/xhkit/src/lib/service-supervisor.mts},
 * PLAN-0632 M2-1 — this is a port, not a second design):
 *
 * <pre>
 *   pg    -> TCP accept on the bundled PostgreSQL (no psql/pg_isready exists in the zonky
 *            payload, D32-15, and `postgres --single` exits 0 even on SQL errors, D32-13)
 *   cp    -> GET /actuator/health == 200 (runs Flyway, so it is the real database gate)
 *   agent -> GET /internal/v1/agent/health == 200 (must come after CP: its startup config sync
 *            fails closed on `llm-provider`, measured 58.46 s of retry ladder without a CP)
 *   runtime -> GET /health == 200
 *   ui    -> GET / on the CP port == 200 (D32-06: the CP serves the SPA same-origin)
 * </pre>
 *
 * <p>Deliberate non-goals in this slice (documented in {@code installer-scope.md}): auto-update,
 * start-at-login / tray residency, code signing, silent enterprise install, automatic port
 * renegotiation, crash supervision after the launcher exits. The launcher starts the stack,
 * opens the browser and exits; {@code --stop} tears the process tree down again (D32-08).
 *
 * <p>Every wait is a bounded poll (explicit deadline + poll interval) and every probe is
 * appended to {@code <instance>/logs/launcher.log}. No fixed sleeps as a wait mechanism.
 */
public final class Launcher {

    private static final String MAIN_CLASS = "com.cc01cc.xihe.pkg.Launcher";

    /** Ordered phases, mirrored from the Node supervisor's PHASE_ORDER. */
    private static final List<String> PHASE_ORDER = List.of("pg", "cp", "agent", "runtime", "ui");
    private static final List<String> PORT_ORDER = List.of("ui", "cp", "agent", "runtime", "pg");

    /**
     * Readiness budgets. Numbers and their evidence are copied from
     * {@code packages/xhkit/src/lib/service-supervisor.mts} so the two implementations cannot drift silently.
     */
    private static final long PG_TIMEOUT_MS = 45_000;
    private static final long CP_TIMEOUT_MS = 240_000;
    private static final long AGENT_TIMEOUT_MS = 90_000;
    private static final long RUNTIME_TIMEOUT_MS = 60_000;
    private static final long UI_TIMEOUT_MS = 60_000;
    private static final long POLL_MS = 500;
    private static final String ADMIN_CREDENTIALS_FILE = "admin-credentials.json";
    private static final String FIRST_RUN_PENDING_FILE = "first-run.pending";
    private static final String FIRST_RUN_ACKNOWLEDGED_FILE = "first-run.acknowledged";
    private static final String INSTANCE_FILE = "instance.json";
    private static final String RUNTIME_FILE = "runtime.json";
    private static final String JSON_MARKER = "__XIHE_JSON__ ";
    private static final String LAUNCHER_JAR_NAME = "xihe-launcher.jar";
    private static final int INSTANCE_SCHEMA_VERSION = 1;
    private static final long MAX_BACKOFF_MS = 30_000;
    private static final long DEFAULT_STORAGE_QUOTA_BYTES = 50L * 1024 * 1024 * 1024;

    private static final Map<String, String> PHASE_HINTS = Map.of(
            "pg", "PostgreSQL 未监听：确认 payload/pgsql 已解压、data/pg 已初始化，并查看 logs/pg.err.log；"
                    + "注意不要用 `postgres --single` 判断（SQL 错误也 exit 0）。",
            "cp", "CP 未通过 /actuator/health：最常见是 PG 未就绪或 Flyway 失败（看 logs/cp.err.log 的迁移报错）；"
                    + "也检查 payload/cp 与 payload/jre 是否完整。",
            "agent", "Agent 未通过 /internal/v1/agent/health：本 launcher 已先等 CP 200，若仍失败看 logs/agent.err.log；"
                    + "日志出现 `Invalid port ':1]'` 说明 NO_PROXY 含 [::1]（launcher 已清洗，说明有别的层注入）。",
            "runtime", "Runtime 未通过 /health：查看 logs/runtime.err.log；确认 data/runtime-state 可写。",
            "ui", "CP 未返回 `/`：静态伺服（D32-06）可能未启用或 payload/ui 缺 index.html；"
                    + "检查 logs/cp.out.log 是否有 `ui static serving` 的 WARN。");

    private static final String ENV_FILE = "launcher.properties";

    /* ------------------------------------------------- PLAN-0650 A: the security gate */

    /**
     * PLAN-0650 A-1: the two signatures the CP security validator emits
     * ({@code SecurityDefaultsValidator}). They are a cross-module contract — the CP owns the
     * texts, this launcher only consumes them — so {@code packages/pkg/launcher-security.test.mjs}
     * pins both literals: an upstream rewrite must fail that test rather than silently disarm
     * the gate.
     *
     * <ul>
     *   <li>{@code Insecure default configuration detected} — the CP booted with
     *       {@code XIHE_ENV != prod} and is therefore <b>accepting factory defaults</b>. It still
     *       reaches health 200, which is exactly why "wait for the child to exit" proves nothing
     *       (BL-204 ①).</li>
     *   <li>{@code Refusing to start} — the CP was in prod and refused. The launcher must report
     *       that cause instead of a generic "process exited".</li>
     * </ul>
     *
     * <p>BL-204 A① (2026-11-04): the two literals are listed once, verbatim and with their CP
     * source, in {@link #SECURITY_LOG_SIGNATURES}. That table — not a keyword search and not a
     * regex — is what {@code scanLogFile} iterates, so "which CP lines fail the launcher" is an
     * enumerated answer with a file:line per entry instead of a fuzzy match. Anything severity-wise
     * outside this list (e.g. the other {@code Refusing to start: <config error>} validators) is
     * deliberately NOT matched: those make the child exit and are reported by the process-exit gate,
     * and calling them "insecure defaults" would mislabel a config typo.</p>
     */
    static final String SECURITY_WARN_SIGNATURE = "Insecure default configuration detected";
    static final String SECURITY_REFUSED_SIGNATURE =
            "Refusing to start: insecure default configuration in prod mode";

    /** One CP log line that proves the packaged product is running with insecure defaults. */
    record SecurityLogSignature(String signature, String severity, String source) {
        String describe() {
            return severity + " " + source + " \"" + signature + "\"";
        }
    }

    /**
     * BL-204 A①: the explicit security-level list, verbatim literals owned by the CP.
     *
     * <p>Ordering is intentional: the prod refusal (ERROR) is checked first so a log that contains
     * both reports the refusal rather than the warning. Each {@code source} cites the CP file and
     * line that emits the text — that citation is the thing the test suite pins, so an upstream
     * wording change fails here instead of silently disarming the gate.</p>
     */
    static final List<SecurityLogSignature> SECURITY_LOG_SIGNATURES = List.of(
            new SecurityLogSignature(SECURITY_REFUSED_SIGNATURE, "ERROR",
                    "packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/SecurityDefaultsValidator.java:45"),
            new SecurityLogSignature(SECURITY_WARN_SIGNATURE, "WARN",
                    "packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/SecurityDefaultsValidator.java:49"));

    /** Exit code for a security-policy refusal (user ruling Q-2, 2026-11-03). */
    static final int EXIT_SECURITY = 4;

    /** The packaged product always runs the CP in prod mode; one constant, no second opinion. */
    static final String SECURITY_ENV_CP = "prod";

    static final String CODE_SECRETS_MISSING = "LAUNCHER_INSECURE_SECRETS_MISSING";
    static final String CODE_SECURITY_DEFAULTS = "LAUNCHER_SECURITY_DEFAULTS_REJECTED";

    /**
     * BL-204 A② (2026-11-04): the secrets file exists but its DACL/POSIX mode could not be proven
     * owner-only. This is a refusal, not a warning: "we wrote the secrets but could not protect
     * them" is exactly the state the packaging security gate exists to prevent, and a WARN in a log
     * nobody reads would silently ship it.
     */
    static final String CODE_SECRETS_ACL = "LAUNCHER_SECRETS_ACL_UNHARDENED";

    /**
     * Enforcement convention, proved by {@code packages/pkg/launcher-security.test.mjs}: every line
     * that reads the secrets file carries the literal marker {@code launcher-secret-read-ok:} in
     * its comment, so "no bare {@code getProperty} reaches an env map" is a machine-checked
     * invariant instead of a code-review habit. There is deliberately no Java constant for it — a
     * constant that nothing reads would imply enforcement that does not exist.
     */

    /**
     * The properties {@code launcher.properties} must carry. Missing any of them used to flow
     * into {@code ProcessBuilder.environment().putAll(...)}, which on this JDK does <b>not</b>
     * throw: the PLAN-0650 M0 probe showed the child receives the literal 4-character string
     * {@code null}. A secret of {@code null} is non-blank, so the CP's own prod validator reports
     * no violation — the only place this can be caught is here, before {@code spawn}.
     */
    private static final List<String> REQUIRED_SECRET_KEYS = List.of(
            "pg.bootstrap.password", "pg.migrator.password", "pg.cp.password", "pg.backup.password",
            "jwt.secret", "credentials.key", "credentials.fingerprint.key",
            "oauth.encryption.key", "runtime.inbound.token", "runtime.service.token",
            "agent.service.token", "credential.operator.token", "admin.password");

    /** Credential-rotation operator credential; CP-only, distinct from every service token. */
    private static final String OPERATOR_SECRET_KEY = "credential.operator.token";

    /** Every generated stack secret; all values must be distinct. */
    private static final List<String> STACK_SECRET_KEYS = List.of(
            "runtime.inbound.token", "runtime.service.token", "agent.service.token",
            OPERATOR_SECRET_KEY);

    /** The five CP envs the prod validator requires, each paired with its launcher property. */
    private static final Map<String, String> SECURITY_ENV_SOURCES = new LinkedHashMap<>();

    static {
        SECURITY_ENV_SOURCES.put("XIHE_CP_JWT_SECRET", "jwt.secret");
        SECURITY_ENV_SOURCES.put("XIHE_CP_CREDENTIALS_KEY", "credentials.key");
        SECURITY_ENV_SOURCES.put("XIHE_CP_CREDENTIALS_FINGERPRINT_KEY", "credentials.fingerprint.key");
        SECURITY_ENV_SOURCES.put("XIHE_CP_PROVIDER_CREDENTIALS_KEY", "credentials.key");
        SECURITY_ENV_SOURCES.put("XIHE_CP_OAUTH_ENCRYPTION_KEY", "oauth.encryption.key");
    }

    private Launcher() {
    }

    public static void main(String[] argv) {
        Args args;
        try {
            args = Args.parse(argv);
        } catch (RuntimeException error) {
            System.err.println("[launcher] ERROR: " + error.getMessage());
            System.err.println(usage());
            System.exit(2);
            return;
        }
        if (args.help) {
            System.out.println(usage());
            return;
        }
        Launcher launcher = new Launcher();
        int code;
        try {
            launcher.acquireManagerCommandLock(args);
            code = launcher.run(args);
        } catch (LauncherException error) {
            System.err.println("[launcher] FAILED: " + error.getMessage());
            if (error.hint != null) {
                System.err.println("[launcher] next: " + error.hint);
            }
            // PLAN-0650: the refusal must land in the same file the user is told to read. Before
            // this, a secrets refusal only reached stderr and diagnostic.html, so the installed
            // launcher.log (the documented first place to look) stayed silent about the cause.
            launcher.log("FAILED security=" + error.security + " reason=" + error.getMessage());
            if ("start".equals(args.action) && launcher.instance != null) {
                launcher.recordStartFailure(error.getMessage());
            }
            launcher.writeDiagnostic("startup", error.getMessage(), error.hint, List.of());
            code = error.security ? EXIT_SECURITY : 2;
        } catch (Exception error) {
            System.err.println("[launcher] ERROR: " + error);
            if ("start".equals(args.action) && launcher.instance != null) {
                launcher.recordStartFailure(String.valueOf(error));
            }
            launcher.writeDiagnostic("startup", String.valueOf(error), "看 logs/launcher.log", List.of());
            code = 2;
        } finally {
            launcher.releaseManagerCommandLock();
        }
        if (code != 0 && !args.quiet) {
            pauseForDiagnosis();
        }
        System.exit(code);
    }

    private Path installDir;
    private Path appDir;
    private Path payloadDir;
    private Path logsDir;
    private Path dataRoot;
    private Path runtimeCacheRoot;
    private Path activeAppPayload;
    private Path activePgPayload;
    private Path dataDir;
    private Path runDir;
    private Path configDir;
    private InstanceManifest instance;
    private Map<String, Integer> ports;
    private Properties secrets;
    private Args args;
    private Map<String, ServiceSpec> activeServices;
    private RuntimeCache runtimeCache;
    private ManagerState manager;
    private String instanceSlug;
    private FileChannel instanceLockChannel;
    private FileLock instanceLock;
    private FileChannel managerCommandLockChannel;
    private FileLock managerCommandLock;

    private int run(Args parsed) throws Exception {
        this.args = parsed;
        this.installDir = resolveInstallDir(parsed);
        this.appDir = installDir.resolve("app");
        this.payloadDir = installDir.resolve("payload");
        this.manager = new ManagerState(ManagerState.defaultDbPath());
        if ("cache".equals(parsed.action)) {
            this.runtimeCacheRoot = resolveRuntimeCacheRoot(parsed.runtimeCacheRoot);
            return cacheCommand(parsed);
        }
        if ("about".equals(parsed.action)) {
            printAbout();
            return 0;
        }
        if ("stop".equals(parsed.action) && parsed.allInstances) {
            return stopAllInstances(parsed);
        }
        if ("instance".equals(parsed.action) && "list".equals(parsed.instanceAction)) {
            return instanceList(parsed);
        }
        if ("instance".equals(parsed.action) && "session".equals(parsed.instanceAction)) {
            return instanceSession();
        }
        if ("instance".equals(parsed.action) && "remove-shortcuts".equals(parsed.instanceAction)) {
            return instanceRemoveShortcuts(parsed);
        }
        if ("instance".equals(parsed.action) && "shortcuts".equals(parsed.instanceAction)
                && parsed.allInstances) {
            return instanceShortcutsAll(parsed);
        }
        if ("instance".equals(parsed.action) && "edit".equals(parsed.instanceAction)
                && parsed.jsonManifest) {
            return instanceEditJson(parsed);
        }
        parsed.instanceId = resolveInstanceId(parsed.instanceId);
        this.instanceSlug = parsed.instanceId;
        this.dataRoot = resolveDataRoot(parsed.instanceId, parsed.dataRoot);
        this.runtimeCacheRoot = resolveRuntimeCacheRoot(parsed.runtimeCacheRoot);
        this.runtimeCache = new RuntimeCache(runtimeCacheRoot);
        this.logsDir = dataRoot.resolve("logs");
        Files.createDirectories(logsDir);
        if ("self-check".equals(parsed.action)) {
            // PLAN-0650: a stack-free way to prove the security preconditions (attestation line,
            // missing-key refusal, log gate). Ports are best-effort here: the first-run note wants
            // the CP port, but a fixture install directory has no ports.json.
            this.ports = tryReadPorts(appDir.resolve("ports.json"));
            if (this.ports != null) {
                this.instance = loadOrCreateInstance(parsed);
                applyInstancePaths();
                ensureInstanceDirectories();
            }
            return selfCheck();
        }
        boolean requiresExisting = List.of("backup", "restore", "upgrade").contains(parsed.action)
                || ("instance".equals(parsed.action)
                        && List.of("shortcuts", "remove", "state", "edit").contains(parsed.instanceAction));
        if (requiresExisting && !Files.isRegularFile(dataRoot.resolve(INSTANCE_FILE))) {
            throw new LauncherException("实例不存在：" + parsed.instanceId,
                    "先用 start --instance " + parsed.instanceId + " 创建，或检查 --instance / --data-root");
        }
        this.instance = loadOrCreateInstance(parsed);
        this.runtimeCacheRoot = instance.runtimeCacheRoot;
        this.runtimeCache = new RuntimeCache(runtimeCacheRoot);
        this.ports = instance.ports;
        applyInstancePaths();
        ensureInstanceDirectories();
        prepareRuntimeCache();

        try {
            if (List.of("start", "stop", "backup", "restore", "upgrade").contains(parsed.action)
                    || ("instance".equals(parsed.action)
                            && List.of("shortcuts", "remove", "state", "edit").contains(parsed.instanceAction))) {
                acquireInstanceLock();
            }
            return switch (parsed.action) {
                case "start" -> start();
                case "stop" -> stop();
                case "backup" -> backup();
                case "restore" -> restore();
                case "upgrade" -> upgrade();
                case "instance" -> instanceCommand(parsed);
                default -> status();
            };
        } finally {
            releaseInstanceLock();
        }
    }

    /* ------------------------------------------------------------------ args */

    private static final class Args {
        String action = "status";
        Path install;
        Path scanLog;
        boolean noBrowser;
        boolean quiet;
        boolean cleanupOnFailure;
        boolean help;
        String instanceId;
        boolean instanceExplicit;
        Path dataRoot;
        Path portsFile;
        Integer portBase;
        String stackId;
        String databaseName;
        String displayName;
        String description;
        String purpose;
        Boolean autoStart;
        String desiredState;
        String appVersion;
        String gitCommit;
        String pgVersion;
        String nodeVersion;
        String mxcVersion;
        String dbSchemaVersion;
        Path runtimeCacheRoot;
        Path instancesRoot;
        Path backupDir;
        Path shortcutRoot;
        boolean filesOnly;
        boolean purge;
        boolean allInstances;
        String cacheAction;
        String instanceAction;
        String cacheKind;
        String cacheVersion;
        Path cacheSource;
        List<String> cacheRequired = new ArrayList<>();
        List<String> browserOrigins = new ArrayList<>();
        List<String> storageRoots = new ArrayList<>();
        List<String> removedStorageRoots = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        List<String> updatedNotes = new ArrayList<>();
        List<String> removedLabels = new ArrayList<>();
        List<String> removedNotes = new ArrayList<>();
        String expectedManifest;
        boolean jsonManifest;

        static Args parse(String[] argv) {
            Args args = new Args();
            for (int i = 0; i < argv.length; i++) {
                String token = argv[i];
                if ("cache".equals(token)) {
                    args.action = "cache";
                    continue;
                }
                if ("cache".equals(args.action) && args.cacheAction == null && !token.startsWith("-")) {
                    args.cacheAction = token;
                    continue;
                }
                if ("instance".equals(token)) {
                    args.action = "instance";
                    continue;
                }
                if ("instance".equals(args.action) && args.instanceAction == null && !token.startsWith("-")) {
                    args.instanceAction = token;
                    continue;
                }
                switch (token) {
                    case "start", "stop", "status", "about", "self-check", "backup", "restore", "upgrade" ->
                            args.action = token;
                    case "--install" -> args.install = Path.of(requireValue(argv, ++i, token)).toAbsolutePath().normalize();
                    case "--scan-log" -> args.scanLog =
                            Path.of(requireValue(argv, ++i, token)).toAbsolutePath().normalize();
                    case "--no-browser" -> args.noBrowser = true;
                    case "--quiet" -> args.quiet = true;
                    case "--cleanup-on-failure" -> args.cleanupOnFailure = true;
                    case "--instance" -> {
                        args.instanceId = requireValue(argv, ++i, token);
                        args.instanceExplicit = true;
                    }
                    case "--data-root" ->
                            args.dataRoot = Path.of(requireValue(argv, ++i, token)).toAbsolutePath().normalize();
                    case "--ports" ->
                            args.portsFile = Path.of(requireValue(argv, ++i, token)).toAbsolutePath().normalize();
                    case "--port-base" -> args.portBase = parsePort(requireValue(argv, ++i, token), token);
                    case "--stack" -> args.stackId = requireValue(argv, ++i, token);
                    case "--database" -> args.databaseName = requireValue(argv, ++i, token);
                    case "--name" -> args.displayName = requireValue(argv, ++i, token);
                    case "--description" -> args.description = requireValue(argv, ++i, token);
                    case "--purpose" -> args.purpose = requireValue(argv, ++i, token);
                    case "--auto-start" -> args.autoStart = parseBoolean(requireValue(argv, ++i, token), token);
                    case "--desired-state" -> args.desiredState = requireValue(argv, ++i, token);
                    case "--app-version" -> args.appVersion = requireValue(argv, ++i, token);
                    case "--git-commit" -> args.gitCommit = requireValue(argv, ++i, token);
                    case "--pg-version" -> args.pgVersion = requireValue(argv, ++i, token);
                    case "--node-version" -> args.nodeVersion = requireValue(argv, ++i, token);
                    case "--mxc-version" -> args.mxcVersion = requireValue(argv, ++i, token);
                    case "--db-schema-version" -> args.dbSchemaVersion = requireValue(argv, ++i, token);
                    case "--runtime-cache-root" ->
                            args.runtimeCacheRoot = Path.of(requireValue(argv, ++i, token)).toAbsolutePath().normalize();
                    case "--instances-root" ->
                            args.instancesRoot = Path.of(requireValue(argv, ++i, token)).toAbsolutePath().normalize();
                    case "--backup" ->
                            args.backupDir = Path.of(requireValue(argv, ++i, token)).toAbsolutePath().normalize();
                    case "--shortcut-root" ->
                            args.shortcutRoot = Path.of(requireValue(argv, ++i, token)).toAbsolutePath().normalize();
                    case "--files-only" -> args.filesOnly = true;
                    case "--purge" -> args.purge = true;
                    case "--all-instances" -> args.allInstances = true;
                    case "--kind" -> args.cacheKind = requireValue(argv, ++i, token);
                    case "--version" -> args.cacheVersion = requireValue(argv, ++i, token);
                    case "--source" ->
                            args.cacheSource = Path.of(requireValue(argv, ++i, token)).toAbsolutePath().normalize();
                    case "--required" -> args.cacheRequired.add(requireValue(argv, ++i, token));
                    case "--browser-origin" -> args.browserOrigins.add(requireValue(argv, ++i, token));
                    case "--storage-root" -> args.storageRoots.add(requireValue(argv, ++i, token));
                    case "--remove-storage-root" -> args.removedStorageRoots.add(requireValue(argv, ++i, token));
                    case "--label" -> args.labels.add(requireValue(argv, ++i, token));
                    case "--note" -> args.notes.add(requireValue(argv, ++i, token));
                    case "--update-note" -> args.updatedNotes.add(requireValue(argv, ++i, token));
                    case "--remove-label" -> args.removedLabels.add(requireValue(argv, ++i, token));
                    case "--remove-note" -> args.removedNotes.add(requireValue(argv, ++i, token));
                    case "--expect" -> args.expectedManifest = requireValue(argv, ++i, token);
                    case "--json" -> args.jsonManifest = true;
                    case "--help", "-h" -> args.help = true;
                    default -> throw new IllegalArgumentException("unknown argument " + token);
                }
            }
            if (args.portsFile != null && args.portBase != null) {
                throw new IllegalArgumentException("--ports and --port-base are mutually exclusive");
            }
            return args;
        }

        private static String requireValue(String[] argv, int index, String flag) {
            if (index >= argv.length) {
                throw new IllegalArgumentException(flag + " expects a value");
            }
            return argv[index];
        }

        private static int parsePort(String raw, String flag) {
            try {
                int port = Integer.parseInt(raw);
                if (port < 1 || port > 65_531) {
                    throw new IllegalArgumentException(flag + " expects a port in 1..65531");
                }
                return port;
            } catch (NumberFormatException error) {
                throw new IllegalArgumentException(flag + " expects an integer port: " + raw);
            }
        }

        private static boolean parseBoolean(String raw, String flag) {
            if ("true".equalsIgnoreCase(raw) || "1".equals(raw)) {
                return true;
            }
            if ("false".equalsIgnoreCase(raw) || "0".equals(raw)) {
                return false;
            }
            throw new IllegalArgumentException(flag + " expects true or false");
        }
    }

    private static String usage() {
        return """
                usage: Xihe.exe <start|stop|status|backup|restore|upgrade|about|self-check> [options]

                  --install <dir>        安装目录（默认从 launcher jar 的位置推导：<install>/app/..）
                  --scan-log <file>      self-check：额外扫描该日志文件里的安全默认签名
                  --no-browser           就绪后不自动打开浏览器
                  --quiet                少输出（停止快捷方式用）
                  --cleanup-on-failure   启动失败时回收已启动的进程（默认保留供排查）
                  --instance <id>        实例标识（默认 default；也可用 XIHE_INSTANCE_ID）
                  --data-root <dir>      实例根目录（默认 %LOCALAPPDATA%\\Xihe\\instances\\<id>）
                  --ports <file>         首次创建实例时使用指定 ports.json
                  --port-base <port>     首次创建实例时使用连续五端口段
                  --stack <id>           首次创建实例时指定 stack id
                  --database <name>      首次创建实例时指定 PostgreSQL database
                  --name <text>          实例显示名
                  --description <text>   instance.json description
                  --purpose <kind>       production | test | candidate
                  --auto-start <bool>    manager 状态：登录后是否恢复
                  --desired-state <s>    manager 状态：running | stopped
                  --storage-root <id>=<absolute-path> 追加实例 blob root（可重复）
                  --remove-storage-root <id> 删除实例 blob root（可重复；default 不可删）
                  --label <key=value>    instance.json label（可重复）
                  --note <text>          instance.json note（可重复）
                  --update-note <id>=<text> 更新已有 note 正文（可重复）
                  --json                 instance edit：只读输出 manifest JSON（不改盘）
                  --app-version <v>      显式记录/升级 app 版本
                  --git-commit <sha>     写入清单的构建提交
                  --pg-version <v>       显式记录/升级 PostgreSQL 版本
                  --node-version <v>     写入清单的 Node 版本
                  --mxc-version <v>      写入清单的 MXC 版本
                  --db-schema-version <v>写入清单的 DB schema 版本
                  --browser-origin <url> 追加浏览器精确 origin allowlist（可重复）
                  --all-instances        stop/remove-shortcuts/shortcuts：覆盖全部实例
                  --backup <dir>         backup/restore/upgrade 的备份目录
                  --files-only           backup/restore 只处理文件（不含数据库，供诊断）
                  --purge                instance remove：把目标实例移入可恢复 trash
                  --runtime-cache-root <dir> 共享只读 runtime cache 根（默认 %LOCALAPPDATA%\\Xihe\\runtimes）
                  cache import|verify|delete|status  内部维护入口（--kind/--version/--source/--required）
                  --help                 本帮助

                phases: pg(tcp) -> cp(/actuator/health) -> agent -> runtime -> ui(same-origin)
                exit: 0 ok, 1 residual/not-up, 2 failure, 4 security-policy refusal
                """;
    }

    /* -------------------------------------------------------------- install */

    private static Path resolveInstallDir(Args args) {
        if (args.install != null) {
            return args.install;
        }
        try {
            Path jar = Path.of(Launcher.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                    .toAbsolutePath().normalize();
            // <install>/app/xihe-launcher.jar -> <install>
            return jar.getParent().getParent();
        } catch (Exception error) {
            throw new LauncherException("无法从 jar 位置推导安装目录：" + error.getMessage(),
                    "用 --install <dir> 显式指定安装目录");
        }
    }

    private static String resolveInstanceId(String requestedInstanceId) {
        String instanceId = requestedInstanceId;
        if (instanceId == null || instanceId.isBlank()) {
            instanceId = System.getenv("XIHE_INSTANCE_ID");
        }
        if (instanceId == null || instanceId.isBlank()) {
            instanceId = "default";
        }
        if (!instanceId.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")) {
            throw new LauncherException(
                    "实例标识不合法：" + instanceId,
                    "--instance / XIHE_INSTANCE_ID 只允许字母、数字、点、下划线和短横线，且不能以点开头");
        }
        return instanceId;
    }

    private static Path resolveDataRoot(String instanceId, Path explicit) {
        if (explicit != null) {
            return explicit.toAbsolutePath().normalize();
        }
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData != null && !localAppData.isBlank()) {
            return Path.of(localAppData).resolve("Xihe").resolve("instances").resolve(instanceId);
        }
        return Path.of(System.getProperty("user.home", "."))
                .resolve(".xihe").resolve("instances").resolve(instanceId);
    }

    private static Path resolveRuntimeCacheRoot(Path explicit) {
        if (explicit != null) {
            return explicit.toAbsolutePath().normalize();
        }
        String configured = System.getenv("XIHE_RUNTIME_CACHE_ROOT");
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured.trim()).toAbsolutePath().normalize();
        }
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData != null && !localAppData.isBlank()) {
            return Path.of(localAppData).resolve("Xihe").resolve("runtimes");
        }
        return Path.of(System.getProperty("user.home", "."))
                .resolve(".xihe").resolve("runtimes");
    }

    private static Path defaultInstancesRoot() {
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData != null && !localAppData.isBlank()) {
            return Path.of(localAppData).resolve("Xihe").resolve("instances");
        }
        return Path.of(System.getProperty("user.home", ".")).resolve(".xihe").resolve("instances");
    }

    private int cacheCommand(Args parsed) {
        try {
            RuntimeCache cache = new RuntimeCache(runtimeCacheRoot);
            String action = parsed.cacheAction == null ? "" : parsed.cacheAction.trim();
            return switch (action) {
                case "import" -> cacheImport(parsed, cache);
                case "verify" -> cacheVerify(parsed, cache);
                case "delete" -> cacheDelete(parsed, cache);
                case "status" -> cacheStatus(parsed, cache);
                default -> {
                    System.err.println("usage: Xihe.exe cache import|verify|delete|status "
                            + "--kind app|pgsql|node|mxc --version <v> "
                            + "[--source <dir>] [--required <relative>]... "
                            + "[--runtime-cache-root <dir>] [--instances-root <dir>]");
                    yield 2;
                }
            };
        } catch (Exception error) {
            System.err.println("[launcher] cache ERROR: " + error.getMessage());
            return 2;
        }
    }

    private int cacheImport(Args parsed, RuntimeCache cache) throws IOException {
        if (parsed.cacheKind == null || parsed.cacheVersion == null || parsed.cacheSource == null) {
            throw new IllegalArgumentException("cache import requires --kind, --version and --source");
        }
        RuntimeCache.Result result = cache.ensureVersion(parsed.cacheKind, parsed.cacheVersion,
                parsed.cacheSource, parsed.cacheRequired);
        RuntimeCache.Harden harden = result.harden();
        if (harden.failures() > 0) {
            System.err.println("[launcher] cache WARN: read-only hardening failed for "
                    + harden.failures() + " file(s) under " + result.path()
                    + "; instance views are copies, but the shared cache stays writable by this account");
        }
        System.out.println("[launcher] cache import kind=" + parsed.cacheKind
                + " version=" + parsed.cacheVersion + " path=" + result.path()
                + " result=" + (result.reused() ? "reused" : "created")
                + " readOnly=" + harden.readOnly() + " readOnlyFailures=" + harden.failures());
        return 0;
    }

    private int cacheVerify(Args parsed, RuntimeCache cache) {
        if (parsed.cacheKind == null || parsed.cacheVersion == null) {
            throw new IllegalArgumentException("cache verify requires --kind and --version");
        }
        boolean ok = cache.verifyVersion(parsed.cacheKind, parsed.cacheVersion, parsed.cacheRequired);
        System.out.println("[launcher] cache verify kind=" + parsed.cacheKind
                + " version=" + parsed.cacheVersion + " result=" + (ok ? "ok" : "invalid"));
        return ok ? 0 : 1;
    }

    private int cacheDelete(Args parsed, RuntimeCache cache) throws IOException {
        if (parsed.cacheKind == null || parsed.cacheVersion == null) {
            throw new IllegalArgumentException("cache delete requires --kind and --version");
        }
        Path instances = parsed.instancesRoot == null ? defaultInstancesRoot() : parsed.instancesRoot;
        Set<String> refs = new java.util.TreeSet<>(
                cache.references(parsed.cacheKind, parsed.cacheVersion, instances));
        for (ManagerState.State state : manager.list()) {
            refs.addAll(cache.references(parsed.cacheKind, parsed.cacheVersion,
                    Path.of(state.dataRoot()).toAbsolutePath().normalize()));
            if (parsed.cacheVersion.equalsIgnoreCase(managerVersion(state, parsed.cacheKind))) {
                refs.add(state.slug() + "(" + state.instanceId() + ")");
            }
        }
        Path target = cache.versionDir(parsed.cacheKind, parsed.cacheVersion);
        if (!refs.isEmpty()) {
            System.out.println("[launcher] cache delete kind=" + parsed.cacheKind
                    + " version=" + parsed.cacheVersion + " result=referenced refs="
                    + String.join(",", refs));
            return 3;
        }
        boolean existed = Files.exists(target);
        cache.deleteVersion(parsed.cacheKind, parsed.cacheVersion);
        System.out.println("[launcher] cache delete kind=" + parsed.cacheKind
                + " version=" + parsed.cacheVersion + " result=" + (existed ? "quarantined" : "missing"));
        return 0;
    }

    private static String managerVersion(ManagerState.State state, String kind) {
        return switch (kind == null ? "" : kind.trim().toLowerCase(Locale.ROOT)) {
            case "app" -> state.appVersion();
            case "pgsql" -> state.pgVersion();
            case "node" -> state.nodeVersion();
            case "mxc" -> state.mxcVersion();
            default -> null;
        };
    }

    private int cacheStatus(Args parsed, RuntimeCache cache) throws IOException {
        System.out.println("[launcher] cache root=" + cache.root());
        List<String> kinds = parsed.cacheKind == null ? List.of("app", "pgsql", "node", "mxc")
                : List.of(parsed.cacheKind);
        for (String kind : kinds) {
            Path kindRoot = cache.root().resolve(kind);
            if (!Files.isDirectory(kindRoot)) {
                System.out.println("  " + kind + ": missing");
                continue;
            }
            List<String> versions = new ArrayList<>();
            try (var children = Files.list(kindRoot)) {
                children.filter(Files::isDirectory)
                        .map(path -> path.getFileName().toString())
                        .filter(name -> !name.startsWith("."))
                        .sorted()
                        .forEach(versions::add);
            }
            System.out.println("  " + kind + ": " + (versions.isEmpty() ? "empty" : String.join(",", versions)));
        }
        return 0;
    }

    private int instanceList(Args parsed) throws IOException {
        Path root = parsed.instancesRoot == null ? defaultInstancesRoot() : parsed.instancesRoot;
        System.out.println("[launcher] instances root=" + root);
        Set<String> seen = new HashSet<>();
        for (ManagerState.State state : manager.list()) {
            seen.add(Path.of(state.dataRoot()).toAbsolutePath().normalize().toString());
            System.out.println("  id=" + state.instanceId() + " slug=" + state.slug()
                    + " name=" + state.displayName() + " purpose=" + state.purpose()
                    + " app=" + state.appVersion() + " pg=" + state.pgVersion()
                    + " node=" + state.nodeVersion() + " mxc=" + state.mxcVersion()
                    + " desired=" + state.desiredState()
                    + " revision=" + state.revision() + " sha256=" + state.manifestSha256()
                    + " data=" + state.dataRoot());
        }
        if (!Files.isDirectory(root)) {
            return 0;
        }
        try (var children = Files.list(root)) {
            for (Path path : children.filter(Files::isDirectory)
                    .filter(item -> !item.getFileName().toString().startsWith("."))
                    .sorted().toList()) {
                Path manifest = path.resolve(INSTANCE_FILE);
                if (!Files.isRegularFile(manifest) || seen.contains(path.toAbsolutePath().normalize().toString())) {
                    continue;
                }
                try {
                    InstanceManifest item = readInstanceManifest(manifest);
                    System.out.println("  id=" + item.id + " slug=" + item.slug
                            + " state=unregistered app=" + item.appVersion + " pg=" + item.pgVersion
                            + " data=" + item.dataRoot);
                } catch (IOException | RuntimeException error) {
                    System.out.println("  slug=" + path.getFileName() + " state=invalid error="
                            + error.getMessage());
                }
            }
        }
        return 0;
    }

    private int stopAllInstances(Args parsed) throws Exception {
        Path root = parsed.instancesRoot == null ? defaultInstancesRoot() : parsed.instancesRoot;
        int failures = 0;
        Set<String> seen = new HashSet<>();
        for (ManagerState.State state : manager.list()) {
            Path path = Path.of(state.dataRoot()).toAbsolutePath().normalize();
            seen.add(path.toString());
            Args childArgs = Args.parse(new String[] {
                    "stop", "--install", installDir.toString(), "--instance", state.slug(),
                    "--data-root", path.toString(), "--quiet"
            });
            System.out.println("[launcher] stopping instance=" + state.slug() + " id=" + state.instanceId());
            int code = new Launcher().run(childArgs);
            if (code != 0) {
                failures++;
            }
        }
        if (Files.isDirectory(root)) {
            try (var children = Files.list(root)) {
                for (Path path : children
                        .filter(Files::isDirectory)
                        .filter(dir -> Files.isRegularFile(dir.resolve(INSTANCE_FILE)))
                        .sorted()
                        .toList()) {
                    if (seen.contains(path.toAbsolutePath().normalize().toString())) {
                        continue;
                    }
                    InstanceManifest item = readInstanceManifest(path.resolve(INSTANCE_FILE));
                    Args childArgs = Args.parse(new String[] {
                            "stop", "--install", installDir.toString(), "--instance", path.getFileName().toString(),
                            "--data-root", path.toString(), "--quiet"
                    });
                    System.out.println("[launcher] stopping unregistered instance=" + path.getFileName());
                    int code = new Launcher().run(childArgs);
                    if (code != 0) {
                        failures++;
                    }
                }
            }
        }
        if (manager.list().isEmpty() && !Files.isDirectory(root)) {
            System.out.println("[launcher] no instances under " + root);
        }
        return failures == 0 ? 0 : 1;
    }

    private int instanceCommand(Args parsed) throws Exception {
        String action = parsed.instanceAction == null ? "" : parsed.instanceAction;
        return switch (action) {
            case "shortcuts" -> instanceShortcuts(parsed);
            case "remove" -> instanceRemove(parsed);
            case "state" -> instanceState(parsed);
            case "edit" -> instanceEdit(parsed);
            default -> {
                System.err.println("usage: Xihe.exe instance list|session|state|edit|shortcuts|remove|remove-shortcuts "
                        + "[--instance <id>] [--all-instances] [--purge]");
                yield 2;
            }
        };
    }

    private int instanceEdit(Args parsed) throws IOException {
        System.out.println("[launcher] instance edit id=" + instance.id + " slug=" + instance.slug
                + " revision=" + instance.revision + " sha256=" + instance.manifestSha256
                + " description=" + instance.description + " purpose=" + instance.purpose
                + " labels=" + instance.labels.size() + " notes=" + instance.notes.size()
                + " storageRoots=" + instance.storageRoots.size());
        return 0;
    }

    /**
     * D-2001 / task-2031: the typed read face for the control plane. This branch runs before
     * loadOrCreateInstance() on purpose: the normal edit path rewrites the manifest, and a read must
     * never bump revision or create a .bak.
     */
    private int instanceEditJson(Args parsed) throws IOException {
        parsed.instanceId = resolveInstanceId(parsed.instanceId);
        Path root = resolveDataRoot(parsed.instanceId, parsed.dataRoot);
        Path file = root.resolve(INSTANCE_FILE);
        if (!Files.isRegularFile(file)) {
            throw new LauncherException("实例不存在：" + parsed.instanceId,
                    "先用 start --instance " + parsed.instanceId + " 创建，或检查 --instance / --data-root");
        }
        try {
            InstanceManifest manifest = readInstanceManifest(file);
            ManagerState state = new ManagerState(ManagerState.defaultDbPath());
            ManagerState.State registered = state.get(manifest.id);
            if (registered != null) {
                applyManagerState(manifest, registered);
            }
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            if (parsed.expectedManifest != null && !parsed.expectedManifest.isBlank()) {
                requireExpectedManifest(manifest, parsed);
            }
            System.out.println(JSON_MARKER + instanceManifestJson(manifest, raw));
            return 0;
        } catch (LauncherException error) {
            emitJsonError(redactManifestPath(error.getMessage(), file));
            return 2;
        } catch (RuntimeException error) {
            emitJsonError(redactManifestPath(String.valueOf(error.getMessage()), file));
            return 2;
        }
    }

    private int instanceRemoveShortcuts(Args parsed) {
        List<String> slugs = new ArrayList<>();
        if (parsed.allInstances) {
            for (ManagerState.State state : manager.list()) {
                if (!slugs.contains(state.slug())) {
                    slugs.add(state.slug());
                }
            }
            Path root = parsed.instancesRoot == null ? defaultInstancesRoot() : parsed.instancesRoot;
            if (Files.isDirectory(root)) {
                try (var children = Files.list(root)) {
                    for (Path path : children.filter(Files::isDirectory).toList()) {
                        String slug = path.getFileName().toString();
                        if (!slug.startsWith(".") && Files.isRegularFile(path.resolve(INSTANCE_FILE))
                                && !slugs.contains(slug)) {
                            slugs.add(slug);
                        }
                    }
                } catch (IOException error) {
                    System.err.println("[launcher] instance shortcut scan failed: " + error.getMessage());
                    return 2;
                }
            }
        } else {
            slugs.add(resolveInstanceId(parsed.instanceId));
        }
        int failed = 0;
        for (String slug : slugs) {
            if (!removeShortcutFiles(slug, parsed.shortcutRoot)) {
                failed++;
            }
        }
        System.out.println("[launcher] instance shortcuts removed count=" + (slugs.size() - failed));
        return failed == 0 ? 0 : 1;
    }

    private int instanceSession() {
        int sessionId = ManagerState.sessionId();
        boolean interactive = sessionId > 0;
        System.out.println("[launcher] windowsSession=" + sessionId + " interactive=" + interactive);
        if (!interactive) {
            System.err.println("[launcher] Session 0 不是交互式用户会话；MXC/PTY 必须由 per-user session helper 启动");
        }
        return interactive ? 0 : 1;
    }

    private int instanceState(Args parsed) throws IOException {
        boolean changed = false;
        if (parsed.autoStart != null) {
            instance.autoStart = parsed.autoStart;
            changed = true;
        }
        if (parsed.desiredState != null) {
            String desired = parsed.desiredState.trim().toLowerCase(Locale.ROOT);
            if (!List.of("running", "stopped").contains(desired)) {
                throw new LauncherException("--desired-state 只接受 running 或 stopped",
                        "修正 manager 状态值");
            }
            instance.desiredState = desired;
            changed = true;
        }
        if (!changed) {
            throw new LauncherException("instance state 需要 --auto-start 或 --desired-state",
                    "例如：instance state --instance alpha --desired-state running --auto-start true");
        }
        writeInstanceManifest(instance);
        System.out.println("[launcher] instance state slug=" + instance.slug
                + " id=" + instance.id + " desired=" + instance.desiredState
                + " autoStart=" + instance.autoStart);
        return 0;
    }

    private int instanceShortcuts(Args parsed) {
        return instanceShortcuts(instance, parsed);
    }

    private int instanceShortcutsAll(Args parsed) throws IOException {
        Path root = parsed.instancesRoot == null ? defaultInstancesRoot() : parsed.instancesRoot;
        List<InstanceManifest> manifests = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int failures = 0;
        for (ManagerState.State state : manager.list()) {
            Path instanceRoot = Path.of(state.dataRoot()).toAbsolutePath().normalize();
            seen.add(instanceRoot.toString());
            Path manifestFile = instanceRoot.resolve(INSTANCE_FILE);
            if (!Files.isRegularFile(manifestFile)) {
                System.err.println("[launcher] instance shortcut skipped slug=" + state.slug()
                        + " reason=manifest missing");
                failures++;
                continue;
            }
            try {
                InstanceManifest manifest = readInstanceManifest(manifestFile);
                manifest.slug = state.slug();
                manifests.add(manifest);
            } catch (IOException | RuntimeException error) {
                System.err.println("[launcher] instance shortcut skipped slug=" + state.slug()
                        + " reason=" + error.getMessage());
                failures++;
            }
        }
        if (Files.isDirectory(root)) {
            try (var children = Files.list(root)) {
                for (Path instanceRoot : children.filter(Files::isDirectory)
                        .filter(path -> !path.getFileName().toString().startsWith("."))
                        .filter(path -> Files.isRegularFile(path.resolve(INSTANCE_FILE)))
                        .sorted().toList()) {
                    if (!seen.add(instanceRoot.toAbsolutePath().normalize().toString())) {
                        continue;
                    }
                    try {
                        manifests.add(readInstanceManifest(instanceRoot.resolve(INSTANCE_FILE)));
                    } catch (IOException | RuntimeException error) {
                        System.err.println("[launcher] instance shortcut skipped slug="
                                + instanceRoot.getFileName() + " reason=" + error.getMessage());
                        failures++;
                    }
                }
            }
        }
        int created = 0;
        for (InstanceManifest manifest : manifests) {
            if (instanceShortcuts(manifest, parsed) == 0) {
                created++;
            } else {
                failures++;
            }
        }
        System.out.println("[launcher] instance shortcuts count=" + created
                + " failures=" + failures);
        return failures == 0 ? 0 : 1;
    }

    private int instanceShortcuts(InstanceManifest manifest, Args parsed) {
        Path target = appPayloadDir().resolve("jre").resolve("bin").resolve("javaw.exe");
        if (!Files.isRegularFile(target)) {
            target = appPayloadDir().resolve("jre").resolve("bin").resolve("java.exe");
        }
        String jar = installDir.resolve("app").resolve("xihe-launcher.jar").toString();
        String id = manifest.slug;
        String label = id + " - " + manifest.purpose + " " + manifest.appVersion;
        String script = String.join("\n",
                "$root=$env:XH_SHORTCUT_ROOT",
                "if ([string]::IsNullOrWhiteSpace($root)) {",
                "  $start=Join-Path ([Environment]::GetFolderPath('Programs')) 'XH'",
                "  $desktop=[Environment]::GetFolderPath('Desktop')",
                "} else {",
                "  $start=Join-Path $root 'Programs\\XH'",
                "  $desktop=Join-Path $root 'Desktop'",
                "}",
                "New-Item -ItemType Directory -Force -Path $start | Out-Null",
                "New-Item -ItemType Directory -Force -Path $desktop | Out-Null",
                "$ws=New-Object -ComObject WScript.Shell",
                "function Link([string]$path,[string]$args) {",
                "  $s=$ws.CreateShortcut($path); $s.TargetPath=$env:XH_JAVAW;",
                "  $s.Arguments=$args; $s.WorkingDirectory=$env:XH_WORKDIR; $s.Save()",
                "}",
                "Link (Join-Path $start ('启动 XH (' + $env:XH_LABEL + ').lnk')) $env:XH_START_ARGS",
                "Link (Join-Path $start ('停止 XH (' + $env:XH_LABEL + ').lnk')) $env:XH_STOP_ARGS",
                "Link (Join-Path $start ('移除 XH 实例入口 (' + $env:XH_LABEL + ').lnk')) $env:XH_REMOVE_ARGS",
                "Link (Join-Path $desktop ('XH (' + $env:XH_LABEL + ').lnk')) $env:XH_START_ARGS",
                "");
        ProcessResult result = runPowerShell(script, Map.of(
                "XH_SHORTCUT_ROOT", parsed.shortcutRoot == null ? "" : parsed.shortcutRoot.toString(),
                "XH_JAVAW", target.toString(),
                "XH_WORKDIR", installDir.toString(),
                "XH_LABEL", label,
                "XH_START_ARGS", "-cp \"" + jar + "\" " + MAIN_CLASS + " start --instance " + id,
                "XH_STOP_ARGS", "-cp \"" + jar + "\" " + MAIN_CLASS + " stop --instance " + id + " --quiet",
                "XH_REMOVE_ARGS", "-cp \"" + jar + "\" " + MAIN_CLASS + " instance remove --instance "
                        + id + " --quiet"));
        if (result.exitCode != 0) {
            System.err.println("[launcher] instance shortcut failed: " + tail(result.output));
            return 2;
        }
        System.out.println("[launcher] instance shortcuts id=" + id + " label=" + label);
        return 0;
    }

    private int instanceRemove(Args parsed) throws Exception {
        int stopped = stop();
        if (stopped != 0) {
            return stopped;
        }
        if (!removeShortcutFiles(instance.slug, parsed.shortcutRoot)) {
            log("WARN: shortcut removal failed; instance data is unchanged");
        }
        if (parsed.purge) {
            Path trash = dataRoot.getParent().resolve(".trash").resolve("instances");
            Files.createDirectories(trash);
            Path target = trash.resolve(instance.slug + "-" + Instant.now().toEpochMilli());
            releaseInstanceLock();
            Files.move(dataRoot, target);
            ManagerState.State previous = manager.get(instance.id);
            manager.audit(instance.id, currentActor(), previous == null ? null : previous.manifestSha256(),
                    null, "purge instance dataRoot=" + target);
            manager.delete(instance.id);
            System.out.println("[launcher] instance purged id=" + instance.id + " slug=" + instance.slug
                    + " path=" + target);
        } else {
            System.out.println("[launcher] instance data kept id=" + instance.id + " slug=" + instance.slug
                    + " data=" + dataRoot
                    + " (use --purge to move it to trash)");
        }
        return 0;
    }

    private boolean removeShortcutFiles(String id, Path shortcutRoot) {
        String script = String.join("\n",
                "$root=$env:XH_SHORTCUT_ROOT",
                "if ([string]::IsNullOrWhiteSpace($root)) {",
                "  $start=Join-Path ([Environment]::GetFolderPath('Programs')) 'XH'",
                "  $desktop=[Environment]::GetFolderPath('Desktop')",
                "} else {",
                "  $start=Join-Path $root 'Programs\\XH'",
                "  $desktop=Join-Path $root 'Desktop'",
                "}",
                "$startPattern='*(' + $env:XH_INSTANCE_ID + ' - *.lnk'",
                "Get-ChildItem -LiteralPath $start -File -Filter $startPattern -ErrorAction SilentlyContinue | Remove-Item -Force",
                "$desktopPattern='*(' + $env:XH_INSTANCE_ID + ' - *.lnk'",
                "Get-ChildItem -LiteralPath $desktop -File -Filter $desktopPattern -ErrorAction SilentlyContinue | Remove-Item -Force",
                "");
        ProcessResult result = runPowerShell(script, Map.of(
                "XH_SHORTCUT_ROOT", shortcutRoot == null ? "" : shortcutRoot.toString(),
                "XH_INSTANCE_ID", id));
        if (result.exitCode != 0) {
            log("WARN: shortcut removal failed: " + tail(result.output));
            return false;
        }
        return true;
    }

    private static ProcessResult runPowerShell(String script, Map<String, String> env) {
        return runProcess(List.of("powershell.exe", "-NoProfile", "-NonInteractive",
                "-ExecutionPolicy", "Bypass", "-Command", script), null, "powershell", env);
    }

    private int backup() throws Exception {
        if (!args.filesOnly) {
            requireExistingSecrets();
        }
        Path destination = parsedBackup();
        Path destinationRoot = destination.toAbsolutePath().normalize();
        Path instanceRoot = dataRoot.toAbsolutePath().normalize();
        if (destinationRoot.startsWith(instanceRoot) || instanceRoot.startsWith(destinationRoot)) {
            throw new LauncherException("备份目录不能与实例目录重叠：" + destination,
                    "选择实例目录之外的独立备份目录");
        }
        for (StorageRoot root : instance.storageRoots) {
            Path storage = root.path().toAbsolutePath().normalize();
            if (destinationRoot.startsWith(storage) || storage.startsWith(destinationRoot)) {
                throw new LauncherException("备份目录不能与 storage root 重叠：" + destination
                        + " / " + storage,
                        "选择 storage root 之外的独立备份目录");
            }
        }
        if (Files.exists(destination)) {
            try (var entries = Files.list(destination)) {
                if (entries.findAny().isPresent()) {
                    throw new LauncherException("备份目录非空：" + destination,
                            "选择新的空目录；不会覆盖已有备份");
                }
            }
        }
        Files.createDirectories(destination);
        if (!args.filesOnly) {
            ensurePostgresPayload();
            dumpDatabase(destination.resolve("db.dump"));
        }
        for (StorageRoot root : instance.storageRoots) {
            if (root.enabled() && "default".equals(root.rootId()) && !Files.isDirectory(root.path())) {
                Files.createDirectories(root.path());
            }
        }
        List<BackupArchive.StorageRoot> roots = instance.storageRoots.stream()
                .map(root -> new BackupArchive.StorageRoot(root.rootId(), root.path(), root.enabled()))
                .toList();
        BackupArchive.Verified verified;
        try {
            verified = BackupArchive.create(new BackupArchive.Request(
                    destination,
                    dataRoot.resolve(INSTANCE_FILE),
                    instance.path("config", configDir),
                    instance.path("workspaces", dataDir.resolve("workspaces")),
                    roots,
                    instance.id,
                    instance.appVersion,
                    instance.pgVersion,
                    instance.nodeVersion,
                    instance.mxcVersion,
                    instance.dbSchemaVersion));
            if (args.backupDir == null) {
                BackupArchive.prune(defaultBackupRoot(), instance.id, 3);
            }
        } catch (BackupArchive.ArchiveException error) {
            throw new LauncherException(error.getMessage(), error.action());
        }
        System.out.println("[launcher] backup id=" + instance.id + " path=" + destination
                + " format=" + BackupArchive.BACKUP_VERSION
                + " dbDump=" + verified.includesDatabase()
                + " files=" + verified.items().size());
        return 0;
    }

    private Path parsedBackup() {
        if (args.backupDir != null) {
            return args.backupDir;
        }
        Path root = defaultBackupRoot();
        String base = instance.slug + "-" + Instant.now().toEpochMilli();
        Path candidate = root.resolve(base);
        int suffix = 1;
        while (Files.exists(candidate)) {
            candidate = root.resolve(base + "-" + suffix++);
        }
        return candidate;
    }

    private static Path defaultBackupRoot() {
        return defaultInstancesRoot().getParent().resolve("backups");
    }

    private void dumpDatabase(Path target) throws Exception {
        requireExistingSecrets();
        ensureBackupRole();
        Path pgDump = pgPayloadDir().resolve("bin").resolve("pg_dump.exe");
        if (!Files.isRegularFile(pgDump)) {
            throw new LauncherException("找不到 pg_dump：" + pgDump,
                    "先安装/选择包含 PostgreSQL payload 的版本");
        }
        Files.createDirectories(target.getParent());
        ProcessResult result = runProcess(List.of(
                pgDump.toString(), "-h", "127.0.0.1", "-p", String.valueOf(ports.get("pg")),
                "-U", "xihe_backup", "-d", instance.databaseName, "--format=custom",
                "--no-password", "--exclude-extension=vector", "--exclude-extension=ltree",
                "--file", target.toString()), null, "pg_dump",
                Map.of("PGPASSWORD", requireSecret(secrets, "pg.backup.password")));
        if (result.exitCode != 0) {
            throw new LauncherException("数据库备份失败（pg_dump exit=" + result.exitCode + "）："
                    + tail(result.output), "确认实例正在运行，且 migrator 凭据仍有效");
        }
    }

    /**
     * Provision the dedicated pg_dump login without widening either long-lived application role.
     *
     * <p>{@code document_chunks} and the harness tables use FORCE RLS, so a dump run as
     * {@code xihe_migrator} cannot read them. The backup login is deliberately narrow: LOGIN,
     * BYPASSRLS (the bounded exception needed to read every workspace's rows), USAGE on
     * {@code public}, and SELECT on tables/sequences only. It has no DDL or write grant, and the
     * migrator/app roles retain NOSUPERUSER NOBYPASSRLS. This uses the PostgreSQL driver already
     * shipped with the bootstrap payload; it does not add a second parser or a psql dependency.</p>
     */
    private void ensureBackupRole() throws Exception {
        Path driverJar = appPayloadDir().resolve("bootstrap").resolve("postgresql.jar");
        if (!Files.isRegularFile(driverJar)) {
            throw new LauncherException("找不到 PostgreSQL JDBC 驱动：" + driverJar,
                    "安装包不完整（payload/bootstrap/postgresql.jar 缺失），重新安装");
        }
        String database = instance.databaseName;
        String url = "jdbc:postgresql://127.0.0.1:" + ports.get("pg") + "/" + database;
        Properties connectionProperties = new Properties();
        connectionProperties.setProperty("user", "xihe_bootstrap");
        connectionProperties.setProperty("password", requireSecret(secrets, "pg.bootstrap.password"));
        connectionProperties.setProperty("connectTimeout", "10");
        String backupPassword = requireSecret(secrets, "pg.backup.password");
        try (URLClassLoader loader = new URLClassLoader(
                new URL[]{driverJar.toUri().toURL()}, Launcher.class.getClassLoader())) {
            Class<?> driverClass = Class.forName("org.postgresql.Driver", true, loader);
            Driver driver = (Driver) driverClass.getDeclaredConstructor().newInstance();
            try (Connection connection = driver.connect(url, connectionProperties)) {
                if (connection == null) {
                    throw new SQLException("PostgreSQL JDBC driver rejected the URL");
                }
                connection.setAutoCommit(true);
                ensureBackupRole(connection, backupPassword);
            }
        } catch (LauncherException error) {
            throw error;
        } catch (Exception error) {
            throw new LauncherException("无法准备数据库备份身份：" + error.getMessage(),
                    "确认实例正在运行且 PostgreSQL bootstrap 凭据有效");
        }
    }

    private static void ensureBackupRole(Connection connection, String backupPassword)
            throws SQLException {
        String password = "'" + backupPassword.replace("'", "''") + "'";
        try (PreparedStatement exists = connection.prepareStatement(
                "SELECT 1 FROM pg_roles WHERE rolname = 'xihe_backup'");
             ResultSet result = exists.executeQuery()) {
            boolean create = !result.next();
            try (Statement statement = connection.createStatement()) {
                if (create) {
                    statement.execute("CREATE ROLE xihe_backup LOGIN PASSWORD " + password
                            + " NOSUPERUSER BYPASSRLS NOCREATEDB NOCREATEROLE");
                } else {
                    statement.execute("ALTER ROLE xihe_backup WITH LOGIN PASSWORD " + password
                            + " NOSUPERUSER BYPASSRLS NOCREATEDB NOCREATEROLE");
                }
                statement.execute("GRANT CONNECT ON DATABASE " + quoteIdentifier(connection.getCatalog())
                        + " TO xihe_backup");
                statement.execute("GRANT USAGE ON SCHEMA public TO xihe_backup");
                statement.execute("REVOKE CREATE ON SCHEMA public FROM xihe_backup");
                statement.execute("REVOKE ALL ON ALL TABLES IN SCHEMA public FROM xihe_backup");
                statement.execute("REVOKE ALL ON ALL SEQUENCES IN SCHEMA public FROM xihe_backup");
                statement.execute("ALTER DEFAULT PRIVILEGES FOR ROLE xihe_migrator IN SCHEMA public"
                        + " GRANT SELECT ON TABLES TO xihe_backup");
                statement.execute("ALTER DEFAULT PRIVILEGES FOR ROLE xihe_migrator IN SCHEMA public"
                        + " GRANT SELECT ON SEQUENCES TO xihe_backup");
                statement.execute("GRANT SELECT ON ALL TABLES IN SCHEMA public TO xihe_backup");
                statement.execute("GRANT SELECT ON ALL SEQUENCES IN SCHEMA public TO xihe_backup");
            }
            try (PreparedStatement verify = connection.prepareStatement(
                    "SELECT rolsuper, rolbypassrls FROM pg_roles WHERE rolname = 'xihe_backup'");
                 ResultSet checked = verify.executeQuery()) {
                if (!checked.next() || checked.getBoolean("rolsuper")
                        || !checked.getBoolean("rolbypassrls")) {
                    throw new SQLException("xihe_backup must be NOSUPERUSER BYPASSRLS");
                }
            }
            try (PreparedStatement privileges = connection.prepareStatement(
                    "SELECT has_schema_privilege('xihe_backup', 'public', 'USAGE'),"
                            + " has_schema_privilege('xihe_backup', 'public', 'CREATE')");
                 ResultSet checked = privileges.executeQuery()) {
                if (!checked.next() || !checked.getBoolean(1) || checked.getBoolean(2)) {
                    throw new SQLException("xihe_backup must have USAGE but not CREATE on public");
                }
            }
        }
    }

    private static String quoteIdentifier(String identifier) {
        if (identifier == null || !identifier.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw new IllegalArgumentException("database identifier is not a plain name: " + identifier);
        }
        return "\"" + identifier + "\"";
    }

    private int restore() throws Exception {
        if (args.backupDir == null) {
            throw new LauncherException("restore 需要 --backup <目录>", "指定 backup-v1 备份目录");
        }
        BackupArchive.Verified backup;
        try {
            backup = BackupArchive.verify(args.backupDir, instance.id);
            BackupArchive.requireSameVersions(backup, instance.appVersion, instance.pgVersion,
                    instance.nodeVersion, instance.mxcVersion, instance.dbSchemaVersion);
        } catch (BackupArchive.ArchiveException error) {
            throw new LauncherException(error.getMessage(), error.action());
        }
        if (!args.filesOnly && !backup.includesDatabase()) {
            throw new LauncherException("备份不包含数据库：" + args.backupDir,
                    "不要用 --files-only 备份执行完整恢复；重新生成完整备份");
        }
        if (!args.filesOnly) {
            requireExistingSecrets();
        }
        ensureRestoreTargetStopped();
        BackupArchive.PreparedRestore prepared;
        try {
            prepared = BackupArchive.prepareRestore(
                    backup,
                    instance.path("config", configDir),
                    instance.path("workspaces", dataDir.resolve("workspaces")),
                    instance.storageRoots.stream()
                            .map(root -> new BackupArchive.StorageRoot(
                                    root.rootId(), root.path(), root.enabled()))
                            .toList());
        } catch (BackupArchive.ArchiveException error) {
            throw new LauncherException(error.getMessage(), error.action());
        }
        boolean committed = false;
        try {
            if (!args.filesOnly) {
                restoreDatabase(backup.dump());
            }
            prepared.commit();
            committed = true;
            restoreManifestMetadata(backup);
            writeRuntimeState(Map.of(), "stopped", null, 0, null);
        } catch (BackupArchive.ArchiveException error) {
            if (!committed) {
                prepared.abort();
            }
            throw new LauncherException(error.getMessage(), error.action());
        } catch (RuntimeException error) {
            if (!committed) {
                prepared.abort();
            }
            throw error;
        }
        System.out.println("[launcher] restore id=" + instance.id + " path=" + args.backupDir
                + " format=" + BackupArchive.BACKUP_VERSION
                + " dbRestore=" + (!args.filesOnly && backup.includesDatabase())
                + " autoStart=false");
        return 0;
    }

    private void ensureRestoreTargetStopped() {
        ManagerState.State state = manager.get(instance.id);
        if ((state != null && "running".equalsIgnoreCase(state.desiredState()))
                || "running".equalsIgnoreCase(instance.desiredState)) {
            throw new LauncherException("实例仍标记为 running，拒绝覆盖恢复：" + instance.id,
                    "先执行 stop --instance " + instance.slug + "，再重试 restore");
        }
        for (Map.Entry<String, ProcessRecord> entry : readPidFile().entrySet()) {
            if (entry.getValue().pid > 0 && isAlive(entry.getValue().pid)) {
                throw new LauncherException("实例进程仍在运行：" + entry.getKey()
                        + " pid=" + entry.getValue().pid,
                        "先执行 stop --instance " + instance.slug + "，再重试 restore");
            }
        }
    }

    private void restoreManifestMetadata(BackupArchive.Verified backup) throws IOException {
        Path backedUpManifest = backup.directory().resolve("instance.json");
        InstanceManifest metadata = readInstanceManifest(backedUpManifest);
        if (!instance.id.equals(metadata.id)) {
            throw new LauncherException("备份 instance.json 与目标实例不一致",
                    "拒绝跨实例恢复");
        }
        instance.purpose = metadata.purpose;
        instance.description = metadata.description;
        instance.name = metadata.name;
        instance.labels = new LinkedHashMap<>(metadata.labels);
        instance.notes = new ArrayList<>(metadata.notes);
        instance.desiredState = "stopped";
        writeInstanceManifest(instance);
    }

    private void restoreDatabase(Path dump) throws Exception {
        requireExistingSecrets();
        ensurePostgresPayload();
        ensurePostgresCluster();
        Path pgCtl = pgPayloadDir().resolve("bin").resolve("pg_ctl.exe");
        Path pgData = dataDir.resolve("pg");
        if (!Files.isRegularFile(pgCtl) || !Files.isDirectory(pgData)) {
            throw new LauncherException("无法启动 PostgreSQL 以恢复数据库：" + pgCtl,
                    "确认实例已停止，且 payload/cache 中有 PostgreSQL 工具");
        }
        Path pgLog = logsDir.resolve("pg-restore.log");
        Path pgCtlLog = logsDir.resolve("pg-restore-ctl.log");
        ProcessResult started = runProcessToFile(List.of(
                pgCtl.toString(), "start", "-D", pgData.toString(), "-l", pgLog.toString(), "-o",
                "-p " + ports.get("pg") + " -c listen_addresses=127.0.0.1",
                "-w", "-t", "60"), pgCtl.getParent(), "pg_ctl start", pgCtlLog);
        if (started.exitCode != 0) {
            throw new LauncherException("恢复前启动 PostgreSQL 失败：" + tail(started.output),
                    "检查 data/pg 和实例端口");
        }
        try {
            bootstrapDatabase();
            // pg_restore sets row_security=off by default. FORCE RLS tables therefore refuse a
            // restore run as their owner (xihe_migrator is deliberately NOBYPASSRLS). The
            // bootstrap role already owns first-run DDL and is the only local login allowed to
            // bypass RLS; using it here does not weaken the steady-state app/migrator roles. The
            // archive was dumped with owner statements, so restored objects still end up owned by
            // xihe_migrator rather than by this temporary session identity.
            ProcessResult restored = runProcess(List.of(
                    pgPayloadDir().resolve("bin").resolve("pg_restore.exe").toString(),
                    "--clean", "--if-exists",
                    "-h", "127.0.0.1", "-p", String.valueOf(ports.get("pg")),
                    "-U", "xihe_bootstrap", "-d", instance.databaseName, dump.toString()),
                    null, "pg_restore",
                    Map.of("PGPASSWORD", requireSecret(secrets, "pg.bootstrap.password")));
            if (restored.exitCode != 0) {
                throw new LauncherException("数据库恢复失败（pg_restore exit=" + restored.exitCode + "）："
                        + tail(restored.output), "检查备份完整性和 bootstrap 权限");
            }
        } finally {
            runProcess(List.of(pgCtl.toString(), "stop", "-D", pgData.toString(),
                    "-m", "fast", "-w", "-t", "60"), pgCtl.getParent(), "pg_ctl stop");
        }
    }

    private int upgrade() throws Exception {
        if (args.backupDir == null) {
            throw new LauncherException("upgrade 需要 --backup <目录>", "先指定本次升级的可恢复备份路径");
        }
        String previousApp = instance.appVersion;
        String previousPg = instance.pgVersion;
        String previousNode = instance.nodeVersion;
        String previousMxc = instance.mxcVersion;
        String previousSchema = instance.dbSchemaVersion;
        String nextApp = firstNonBlank(args.appVersion, previousApp);
        String nextPg = firstNonBlank(args.pgVersion, previousPg);
        String nextNode = firstNonBlank(args.nodeVersion, previousNode);
        String nextMxc = firstNonBlank(args.mxcVersion, previousMxc);
        String nextSchema = firstNonBlank(args.dbSchemaVersion, previousSchema);
        instance.appVersion = nextApp;
        instance.pgVersion = nextPg;
        instance.nodeVersion = nextNode;
        instance.mxcVersion = nextMxc;
        instance.dbSchemaVersion = nextSchema;
        try {
            enforceVersionPolicy(instance);
        } catch (RuntimeException error) {
            instance.appVersion = previousApp;
            instance.pgVersion = previousPg;
            instance.nodeVersion = previousNode;
            instance.mxcVersion = previousMxc;
            instance.dbSchemaVersion = previousSchema;
            throw error;
        }
        // The backup must describe the manifest that is still active on disk. Keep the proposed
        // versions only in memory until the old manifest has been backed up and the instance stops.
        instance.appVersion = previousApp;
        instance.pgVersion = previousPg;
        instance.nodeVersion = previousNode;
        instance.mxcVersion = previousMxc;
        instance.dbSchemaVersion = previousSchema;
        String oldManifest = Files.readString(dataRoot.resolve(INSTANCE_FILE), StandardCharsets.UTF_8);
        int backupCode = backup();
        if (backupCode != 0) {
            return backupCode;
        }
        int stopCode = stop();
        if (stopCode != 0) {
            return stopCode;
        }
        instance.appVersion = nextApp;
        instance.pgVersion = nextPg;
        instance.nodeVersion = nextNode;
        instance.mxcVersion = nextMxc;
        instance.dbSchemaVersion = nextSchema;
        refreshRuntimeCachePaths(instance);
        writeInstanceManifest(instance);
        try {
            prepareRuntimeCache();
        } catch (RuntimeException error) {
            restoreManifestAsStopped(oldManifest);
            log("upgrade failed; manifest rolled back after cache preparation failed: "
                    + error.getMessage());
            throw error;
        }
        int startCode;
        try {
            startCode = start();
        } catch (Exception error) {
            restoreManifestAsStopped(oldManifest);
            log("upgrade failed; manifest rolled back to previous version: " + error.getMessage());
            return 2;
        }
        if (startCode != 0) {
            restoreManifestAsStopped(oldManifest);
            log("upgrade failed; manifest rolled back to previous version");
            return startCode;
        }
        System.out.println("[launcher] upgrade id=" + instance.id + " app=" + instance.appVersion
                + " pg=" + instance.pgVersion + " backup=" + args.backupDir);
        return 0;
    }

    private void restoreManifestAsStopped(String manifestText) throws IOException {
        atomicWriteUtf8(dataRoot.resolve(INSTANCE_FILE), manifestText);
        InstanceManifest previous = readInstanceManifest(dataRoot.resolve(INSTANCE_FILE));
        previous.desiredState = "stopped";
        writeInstanceManifest(previous);
    }

    private void applyInstancePaths() {
        this.logsDir = instance.path("logs", dataRoot.resolve("logs"));
        this.dataDir = instance.path("data", dataRoot.resolve("data"));
        this.runDir = instance.path("run", dataRoot.resolve("run"));
        this.configDir = instance.path("config", dataRoot.resolve("config"));
    }

    private void ensureInstanceDirectories() throws IOException {
        Files.createDirectories(logsDir);
        Files.createDirectories(dataDir);
        Files.createDirectories(runDir);
        Files.createDirectories(configDir);
    }

    private Path appPayloadDir() {
        return activeAppPayload == null ? payloadDir : activeAppPayload;
    }

    private Path pgPayloadDir() {
        return activePgPayload == null ? payloadDir.resolve("pgsql") : activePgPayload;
    }

    private void prepareRuntimeCache() {
        if (runtimeCache == null || instance == null) {
            return;
        }
        Path app = instance.path("appRuntime", runtimeCacheRoot.resolve("app").resolve(instance.appVersion));
        Path pg = instance.path("pgRuntime", runtimeCacheRoot.resolve("pgsql").resolve(instance.pgVersion));
        Path node = instance.path("nodeRoot", dataDir.resolve("node"));
        Path mxc = instance.path("mxcRoot", dataDir.resolve("mxc"));
        boolean materializeViews = "start".equals(args.action) || "upgrade".equals(args.action);
        boolean strictCache = materializeViews;

        if (!"unknown".equalsIgnoreCase(instance.appVersion)
                && runtimeCache.verifyVersion("app", instance.appVersion,
                        List.of("cp/xihe-control-plane.jar", "agent/xihe-agent-onedir.exe",
                                "runtime/xihe-runtime.exe", "jre/bin/java.exe",
                                "bootstrap/db-bootstrap.jar", "ui/index.html"))) {
            activeAppPayload = app;
            log("runtime-cache app=" + instance.appVersion + " path=" + app + " reused");
        } else {
            if (strictCache && knownVersion(instance.appVersion) && Files.exists(app)) {
                throw new LauncherException("runtime cache app=" + instance.appVersion + " 已损坏：" + app,
                        "重新 cache import 该版本；启动不会静默改用安装目录 payload");
            }
            activeAppPayload = payloadDir;
            log("runtime-cache app=" + instance.appVersion + " fallback=install-payload");
        }

        if (!"bundled".equalsIgnoreCase(instance.pgVersion)
                && !"unknown".equalsIgnoreCase(instance.pgVersion)
                && runtimeCache.verifyVersion("pgsql", instance.pgVersion,
                        List.of("bin/postgres.exe", "bin/initdb.exe", "bin/pg_ctl.exe"))) {
            activePgPayload = pg;
            log("runtime-cache pgsql=" + instance.pgVersion + " path=" + pg + " reused");
        } else {
            if (strictCache && knownVersion(instance.pgVersion) && Files.exists(pg)) {
                throw new LauncherException("runtime cache pgsql=" + instance.pgVersion + " 已损坏：" + pg,
                        "重新 cache import 该版本；启动不会静默改用安装目录 payload");
            }
            activePgPayload = null;
            log("runtime-cache pgsql=" + instance.pgVersion + " fallback=install-payload");
        }

        if (!"unknown".equalsIgnoreCase(instance.nodeVersion)
                && runtimeCache.verifyVersion("node", instance.nodeVersion,
                        List.of("node.exe", "install.json"))) {
            if (materializeViews) {
                try {
                    runtimeCache.materializeDirectory("node", instance.nodeVersion, runtimeCache.versionDir("node", instance.nodeVersion),
                            node.resolve(instance.nodeVersion));
                    log("runtime-cache node=" + instance.nodeVersion + " materialized=" + node);
                } catch (IOException error) {
                    log("WARN: node cache view materialization failed: " + error.getMessage());
                }
            }
        } else {
            if (strictCache && knownVersion(instance.nodeVersion)
                    && Files.exists(runtimeCache.versionDir("node", instance.nodeVersion))) {
                throw new LauncherException("runtime cache node=" + instance.nodeVersion + " 已损坏："
                                + runtimeCache.versionDir("node", instance.nodeVersion),
                        "重新 cache import 该版本；实例不会继续使用未知的 Node 副本");
            }
            log("runtime-cache node=" + instance.nodeVersion + " missing; instance-local install remains writable");
        }

        if (!"unknown".equalsIgnoreCase(instance.mxcVersion)
                && runtimeCache.verifyVersion("mxc", instance.mxcVersion,
                        List.of("x64/wxc-exec.exe"))) {
            if (materializeViews) {
                try {
                    materializeMxcView(mxc);
                    log("runtime-cache mxc=" + instance.mxcVersion + " materialized=" + mxc);
                } catch (IOException error) {
                    log("WARN: mxc cache view materialization failed: " + error.getMessage());
                }
            }
        } else {
            if (strictCache && knownVersion(instance.mxcVersion)
                    && Files.exists(runtimeCache.versionDir("mxc", instance.mxcVersion))) {
                throw new LauncherException("runtime cache mxc=" + instance.mxcVersion + " 已损坏："
                                + runtimeCache.versionDir("mxc", instance.mxcVersion),
                        "重新 cache import 该版本；实例不会继续使用未知的 MXC 副本");
            }
            log("runtime-cache mxc=" + instance.mxcVersion + " missing; instance-local install remains writable");
        }
    }

    private void materializeMxcView(Path mxcRoot) throws IOException {
        Path cacheVersion = runtimeCache.versionDir("mxc", instance.mxcVersion);
        Path viewVersion = mxcRoot.resolve(instance.mxcVersion);
        runtimeCache.materializeDirectory("mxc", instance.mxcVersion, cacheVersion, viewVersion);
        Path rootManifest = mxcRoot.resolve("install.json");
        Path cachedManifest = cacheVersion.resolve("install.json");
        if (Files.isRegularFile(cachedManifest)) {
            Files.copy(cachedManifest, rootManifest, StandardCopyOption.REPLACE_EXISTING);
            return;
        }
        Path executable = viewVersion.resolve("x64").resolve("wxc-exec.exe");
        String json = String.join(System.lineSeparator(),
                "{",
                "  \"version\": " + quote(instance.mxcVersion) + ",",
                "  \"executable\": " + quote(instance.mxcVersion + "/x64/wxc-exec.exe") + ",",
                "  \"sha256\": " + quote(RuntimeCache.sha256(executable)) + ",",
                "  \"archiveSha256\": \"\",",
                "  \"sourceUrl\": \"\",",
                "  \"installedAt\": " + quote(Instant.now().toString()),
                "}",
                "");
        atomicWriteUtf8(rootManifest, json);
    }

    private InstanceManifest loadOrCreateInstance(Args parsed) throws IOException {
        Path file = dataRoot.resolve(INSTANCE_FILE);
        if (Files.isRegularFile(file)) {
            InstanceManifest existing = readInstanceManifest(file);
            if (!dataRoot.equals(existing.dataRoot.toAbsolutePath().normalize())) {
                throw new LauncherException("实例清单 dataRoot 不匹配：" + existing.dataRoot + " != " + dataRoot,
                        "用原 dataRoot 启动，或把实例目录整体迁移后修正 instance.json");
            }
            ManagerState.State state = manager.get(existing.id);
            if (state == null) {
                ManagerState.State sameRoot = manager.getByDataRoot(dataRoot);
                if (sameRoot != null) {
                    throw new LauncherException("dataRoot 已属于实例 " + sameRoot.instanceId() + "：" + dataRoot,
                            "一个 dataRoot 只能登记一个实例；迁移实例时更新 manager 状态");
                }
                existing.slug = firstNonBlank(existing.slug, parsed.instanceId);
                this.instanceSlug = existing.slug;
                state = defaultState(existing, parsed);
                manager.put(state, null);
            } else {
                if (parsed.instanceExplicit && !state.slug().equals(parsed.instanceId)) {
                    throw new LauncherException("实例 slug 不匹配：manager=" + state.slug()
                                    + "，--instance=" + parsed.instanceId,
                            "slug 由 manager 固定；用 instance list 查看已登记实例");
                }
                existing.slug = state.slug();
                this.instanceSlug = state.slug();
            }
            applyManagerState(existing, state);
            requireExpectedManifest(existing, parsed);
            if ("instance".equals(parsed.action) && "edit".equals(parsed.instanceAction)
                    && hasManifestMutation(parsed)
                    && (parsed.expectedManifest == null || parsed.expectedManifest.isBlank())) {
                throw new LauncherException("instance edit 修改 manifest 必须携带 --expect",
                        "先用 instance edit 读取 revision/sha256，再带 --expect <revision|sha256:...> 提交");
            }
            if (parsed.runtimeCacheRoot != null
                    && !parsed.runtimeCacheRoot.equals(existing.runtimeCacheRoot.toAbsolutePath().normalize())) {
                throw new LauncherException("实例清单 runtimeCacheRoot 不匹配：" + existing.runtimeCacheRoot,
                        "共享 cache 根已在 manager 状态中固定；迁移 cache 时更新 manager 状态");
            }
            applyExplicitOverrides(existing, parsed);
            if (!"upgrade".equals(parsed.action)) {
                refreshRuntimeVersions(existing, parsed);
            }
            enforceVersionPolicy(existing);
            String expectedForWrite = "instance".equals(parsed.action)
                    && "edit".equals(parsed.instanceAction)
                    ? parsed.expectedManifest : null;
            writeInstanceManifest(existing, expectedForWrite);
            return existing;
        }

        InstanceManifest created = new InstanceManifest();
        created.id = UUID.randomUUID().toString();
        created.slug = parsed.instanceId;
        created.name = firstNonBlank(parsed.displayName, parsed.instanceId);
        created.description = firstNonBlank(parsed.description, parsed.displayName, "");
        created.purpose = normalizePurpose(parsed.purpose);
        created.dataRoot = dataRoot;
        created.runtimeCacheRoot = runtimeCacheRoot;
        created.stackId = normalizeStackId(parsed.stackId == null
                ? "stack-" + sanitizeIdentifier(parsed.instanceId, 48)
                : parsed.stackId);
        requireUniqueStack(created.stackId);
        created.databaseName = parsed.databaseName == null
                ? databaseNameFor(parsed.instanceId)
                : normalizeDatabaseName(parsed.databaseName);
        created.ports = resolveNewPorts(parsed);
        requireUniquePorts(created);
        requireBindablePorts(created);
        created.storageRoots = new ArrayList<>();
        created.storageRoots.add(new StorageRoot("default", "local", dataRoot.resolve("data").resolve("blobs"),
                DEFAULT_STORAGE_QUOTA_BYTES, 0, true));
        for (String raw : parsed.storageRoots) {
            created.storageRoots.add(parseStorageRoot(raw, dataRoot));
        }
        validateStorageRoots(created);
        created.labels = parseLabels(parsed.labels);
        created.notes = parseNotes(parsed.notes);
        created.revision = 0;
        created.autoStart = false;
        created.desiredState = "stopped";
        created.createdAt = Instant.now().toString();
        created.updatedAt = created.createdAt;
        created.browserAllowedOrigins = new ArrayList<>();
        created.browserAllowedOrigins.add(ownOrigin(created.ports.get("cp")));
        for (String origin : parsed.browserOrigins) {
            addOrigin(created.browserAllowedOrigins, origin);
        }
        installDefaultPaths(created);
        refreshRuntimeVersions(created, parsed);
        enforceVersionPolicy(created);
        writeInstanceManifest(created);
        return created;
    }

    private void applyExplicitOverrides(InstanceManifest existing, Args parsed) throws IOException {
        if (parsed.portsFile != null) {
            Map<String, Integer> requested = readPorts(parsed.portsFile);
            requireSamePorts(existing, requested, "--ports");
        }
        if (parsed.portBase != null) {
            requireSamePorts(existing, portsFromBase(parsed.portBase), "--port-base");
        }
        if (parsed.stackId != null) {
            String requested = normalizeStackId(parsed.stackId);
            if (!requested.equals(existing.stackId)) {
                throw new LauncherException("实例 " + existing.id + " 已使用 stack " + existing.stackId,
                        "stack id 已持久化；要换 stack 请新建实例");
            }
        }
        if (parsed.databaseName != null) {
            String requested = normalizeDatabaseName(parsed.databaseName);
            if (!requested.equals(existing.databaseName)) {
                throw new LauncherException("实例 " + existing.id + " 已使用 database " + existing.databaseName,
                        "database 已持久化；要换 database 请新建实例");
            }
        }
        for (String origin : parsed.browserOrigins) {
            addOrigin(existing.browserAllowedOrigins, origin);
        }
        if (existing.browserAllowedOrigins.isEmpty()) {
            existing.browserAllowedOrigins = new ArrayList<>();
        }
        addOrigin(existing.browserAllowedOrigins, ownOrigin(existing.ports.get("cp")));
        if (existing.paths.isEmpty()) {
            installDefaultPaths(existing);
        }
        if (parsed.displayName != null && !parsed.displayName.isBlank()) {
            existing.name = parsed.displayName.trim();
        }
        if (parsed.description != null && !parsed.description.isBlank()) {
            existing.description = parsed.description.trim();
        }
        if (parsed.purpose != null && !parsed.purpose.isBlank()) {
            existing.purpose = normalizePurpose(parsed.purpose);
        }
        for (String rootId : parsed.removedStorageRoots) {
            existing.storageRoots.removeIf(item -> item.rootId().equals(rootId));
        }
        for (String raw : parsed.storageRoots) {
            StorageRoot root = parseStorageRoot(raw, dataRoot);
            existing.storageRoots.removeIf(item -> item.rootId().equals(root.rootId()));
            existing.storageRoots.add(root);
        }
        validateStorageRoots(existing);
        for (String key : parsed.removedLabels) {
            existing.labels.remove(key);
        }
        existing.labels.putAll(parseLabels(parsed.labels));
        for (String id : parsed.removedNotes) {
            existing.notes.removeIf(note -> note.id().equals(id));
        }
        for (String raw : parsed.updatedNotes) {
            updateNote(existing.notes, raw);
        }
        existing.notes.addAll(parseNotes(parsed.notes));
    }

    private static boolean hasManifestMutation(Args parsed) {
        return parsed.description != null
                || parsed.purpose != null
                || !parsed.storageRoots.isEmpty()
                || !parsed.removedStorageRoots.isEmpty()
                || !parsed.labels.isEmpty()
                || !parsed.removedLabels.isEmpty()
                || !parsed.notes.isEmpty()
                || !parsed.updatedNotes.isEmpty()
                || !parsed.removedNotes.isEmpty();
    }

    private void requireExpectedManifest(InstanceManifest manifest, Args parsed) throws IOException {
        if (parsed.expectedManifest == null || parsed.expectedManifest.isBlank()) {
            return;
        }
        String expected = parsed.expectedManifest.trim();
        String raw = Files.readString(manifest.source, StandardCharsets.UTF_8);
        String actualSha = InstanceJson.sha256(raw);
        long actualRevision = manifest.revision;
        if (expected.matches("[0-9]{1,18}")) {
            if (Long.parseLong(expected) != actualRevision) {
                throw new LauncherException("instance.json revision 冲突：expected=" + expected
                        + " actual=" + actualRevision,
                        "重新读取 instance.json 后再提交；不要覆盖其他 launcher/manager 的更新");
            }
            return;
        }
        String expectedSha = expected.startsWith("sha256:") ? expected.substring("sha256:".length()) : expected;
        if (!expectedSha.matches("[0-9a-f]{64}")) {
            throw new LauncherException("--expect 只接受 revision 整数或 sha256:",
                    "例如 --expect 3 或 --expect sha256:" + actualSha);
        }
        if (!expectedSha.equals(actualSha)) {
            throw new LauncherException("instance.json sha256 冲突：expected=" + expectedSha
                    + " actual=" + actualSha,
                    "重新读取 instance.json 后再提交；.bak 保留上一次内容");
        }
    }

    private ManagerState.State defaultState(InstanceManifest manifest, Args parsed) {
        String now = Instant.now().toString();
        return new ManagerState.State(manifest.id, instanceSlug,
                firstNonBlank(parsed.displayName, manifest.slug), false, "stopped", null, 0,
                now, now, InstanceJson.portable(dataRoot), manifest.purpose,
                manifest.appVersion, manifest.pgVersion, manifest.nodeVersion, manifest.mxcVersion,
                manifest.dbSchemaVersion, manifest.gitCommit, manifest.stackId, manifest.databaseName,
                runtimeCacheRoot, manifest.browserAllowedOrigins, "");
    }

    private void applyManagerState(InstanceManifest manifest, ManagerState.State state) {
        if (!Path.of(state.dataRoot()).toAbsolutePath().normalize()
                .equals(manifest.dataRoot.toAbsolutePath().normalize())) {
            throw new LauncherException("manager 状态 dataRoot 不匹配：" + state.dataRoot() + " != "
                    + InstanceJson.portable(manifest.dataRoot),
                    "不要手工改写 manager.db；用 launcher 创建或迁移实例");
        }
        manifest.name = state.displayName();
        manifest.autoStart = state.autoStart();
        manifest.desiredState = state.desiredState();
        manifest.lastExit = state.lastExit();
        manifest.revision = state.revision();
        manifest.createdAt = state.createdAt();
        manifest.updatedAt = state.updatedAt();
        manifest.stackId = state.stackId();
        manifest.databaseName = state.databaseName();
        manifest.runtimeCacheRoot = state.runtimeCacheRoot();
        manifest.browserAllowedOrigins = new ArrayList<>(state.browserOrigins());
        manifest.gitCommit = state.gitCommit();
        manifest.dbSchemaVersion = state.dbSchemaVersion();
        manifest.appVersion = state.appVersion();
        manifest.pgVersion = state.pgVersion();
        manifest.nodeVersion = state.nodeVersion();
        manifest.mxcVersion = state.mxcVersion();
        manifest.manifestSha256 = state.manifestSha256();
    }

    private ManagerState.State stateFrom(InstanceManifest manifest, String manifestSha256, long revision) {
        return new ManagerState.State(manifest.id, instanceSlug, manifest.name, manifest.autoStart,
                manifest.desiredState, manifest.lastExit, revision, manifest.createdAt, manifest.updatedAt,
                InstanceJson.portable(dataRoot), manifest.purpose, manifest.appVersion, manifest.pgVersion,
                manifest.nodeVersion, manifest.mxcVersion, manifest.dbSchemaVersion, manifest.gitCommit,
                manifest.stackId, manifest.databaseName, manifest.runtimeCacheRoot,
                manifest.browserAllowedOrigins, manifestSha256);
    }

    private StorageRoot parseStorageRoot(String raw, Path root) {
        int separator = raw.indexOf('=');
        if (separator <= 0 || separator == raw.length() - 1) {
            throw new LauncherException("storage root 格式错误：" + raw,
                    "使用 --storage-root <rootId>=<absolute-path>");
        }
        String rootId = raw.substring(0, separator).trim();
        String value = raw.substring(separator + 1).trim();
        if (!rootId.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")) {
            throw new LauncherException("storage root id 不合法：" + rootId,
                    "rootId 只允许字母、数字、点、下划线和短横线");
        }
        Path path = Path.of(value);
        if (!path.isAbsolute()) {
            path = root.resolve(path);
        }
        path = path.toAbsolutePath().normalize();
        if (path.toString().contains("..") || !path.isAbsolute()) {
            throw new LauncherException("storage root 路径不合法：" + value,
                    "使用实例目录之外的绝对路径");
        }
        return new StorageRoot(rootId, "local", path, DEFAULT_STORAGE_QUOTA_BYTES, 0, true);
    }

    private void validateStorageRoots(InstanceManifest manifest) {
        if (manifest.storageRoots.isEmpty()) {
            throw new LauncherException("storageRoots 不能为空", "至少保留 rootId=default");
        }
        Set<String> ids = new HashSet<>();
        List<ValidatedRoot> roots = new ArrayList<>();
        String installKey = pathKey(existingRealPath(installDir));
        String cacheKey = pathKey(existingRealPath(runtimeCacheRoot));
        boolean hasDefault = false;
        for (StorageRoot root : manifest.storageRoots) {
            if (!ids.add(root.rootId())) {
                throw new LauncherException("storageRoot rootId 重复：" + root.rootId(),
                        "每个 storage root 必须有独立 rootId");
            }
            if (!root.path().isAbsolute()) {
                throw new LauncherException("storageRoot 路径必须是绝对路径：" + root.path(),
                        "storageRoots[].path 只接受绝对路径");
            }
            if (Files.exists(root.path()) && !Files.isDirectory(root.path())) {
                throw new LauncherException("storageRoot 必须是目录：" + root.path(),
                        "storageRoots[].path 指向已存在的文件；改用目录");
            }
            Path real = existingRealPath(root.path());
            String rootKey = pathKey(real);
            if (isSameOrNested(rootKey, installKey)) {
                throw new LauncherException("storageRoot 不能指向安装/payload/runtime cache：" + root.path(),
                        "共享只读代码目录不能承载实例可写文件数据");
            }
            if (isSameOrNested(rootKey, cacheKey)) {
                throw new LauncherException("storageRoot 不能指向安装/payload/runtime cache：" + root.path(),
                        "共享只读代码目录不能承载实例可写文件数据");
            }
            roots.add(new ValidatedRoot(real, rootKey));
            hasDefault |= "default".equals(root.rootId());
        }
        if (!hasDefault) {
            throw new LauncherException("storageRoots 缺 default root", "至少保留 rootId=default");
        }
        for (int i = 0; i < roots.size(); i++) {
            for (int j = i + 1; j < roots.size(); j++) {
                ValidatedRoot left = roots.get(i);
                ValidatedRoot right = roots.get(j);
                if (isSameOrNested(left.key(), right.key())) {
                    throw new LauncherException("storageRoot 路径重叠：" + left.real() + " / " + right.real(),
                            "不同 storage root 不能是父子目录");
                }
            }
        }
        for (ManagerState.State other : manager.list()) {
            if (other.instanceId().equals(manifest.id)) {
                continue;
            }
            Path peerFile = Path.of(other.dataRoot()).resolve(INSTANCE_FILE);
            if (!Files.isRegularFile(peerFile)) {
                continue;
            }
            InstanceManifest peer;
            try {
                peer = readInstanceManifest(peerFile);
            } catch (IOException | RuntimeException error) {
                throw new LauncherException("无法校验其他实例的 storageRoots：" + error.getMessage(),
                        "先修复 " + peerFile + "；共享可写 blob root 不能被实例静默复用");
            }
            String peerDataKey = pathKey(existingRealPath(peer.dataRoot));
            for (ValidatedRoot left : roots) {
                if (isSameOrNested(left.key(), peerDataKey)) {
                    throw new LauncherException("storageRoot 与实例 " + peer.slug + " 的 dataRoot 重叠："
                                    + left.real() + " / " + peer.dataRoot,
                            "每个实例的文件数据根必须独立；只允许共享只读 runtime cache");
                }
                for (StorageRoot right : peer.storageRoots) {
                    String rightKey = pathKey(existingRealPath(right.path()));
                    if (isSameOrNested(left.key(), rightKey)) {
                        throw new LauncherException("storageRoot 与实例 " + peer.slug + " 重叠："
                                        + left.real() + " / " + right.path(),
                                "每个实例的文件数据根必须独立；只允许共享只读 runtime cache");
                    }
                }
            }
        }
    }

    private record ValidatedRoot(Path real, String key) {
    }

    private static boolean isSameOrNested(String left, String right) {
        if (left.equals(right)) {
            return true;
        }
        String leftPrefix = left.endsWith("/") ? left : left + "/";
        String rightPrefix = right.endsWith("/") ? right : right + "/";
        return leftPrefix.startsWith(rightPrefix) || rightPrefix.startsWith(leftPrefix);
    }

    private static String pathKey(Path path) {
        return path.toAbsolutePath().normalize().toString().replace('\\', '/').toLowerCase(Locale.ROOT);
    }

    private static Path existingRealPath(Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        Path existing = absolute;
        while (existing != null && !Files.exists(existing)) {
            existing = existing.getParent();
        }
        if (existing == null) {
            return absolute;
        }
        try {
            Path real = existing.toRealPath();
            Path remainder = existing.relativize(absolute);
            return real.resolve(remainder).normalize();
        } catch (IOException error) {
            throw new LauncherException("无法解析 storageRoot 的真实路径：" + absolute,
                    "检查路径、junction/symlink 目标与访问权限");
        }
    }

    private Map<String, String> parseLabels(List<String> rawLabels) {
        Map<String, String> labels = new LinkedHashMap<>();
        for (String raw : rawLabels) {
            int separator = raw.indexOf('=');
            if (separator <= 0) {
                throw new LauncherException("label 格式错误：" + raw, "使用 --label key=value");
            }
            labels.put(raw.substring(0, separator).trim(), raw.substring(separator + 1).trim());
        }
        return labels;
    }

    private List<Note> parseNotes(List<String> rawNotes) {
        List<Note> notes = new ArrayList<>();
        String now = Instant.now().toString();
        for (String text : rawNotes) {
            if (text.length() > 2048) {
                throw new LauncherException("note 超过 2048 字符", "缩短备注");
            }
            notes.add(new Note(UUID.randomUUID().toString(), null, text, "launcher", now));
        }
        return notes;
    }

    private static void updateNote(List<Note> notes, String raw) {
        int separator = raw.indexOf('=');
        if (separator <= 0) {
            throw new LauncherException("update-note 格式错误：" + raw,
                    "使用 --update-note <noteId>=<text>");
        }
        String id = raw.substring(0, separator).trim();
        String text = raw.substring(separator + 1);
        if (id.isBlank()) {
            throw new LauncherException("update-note 缺 note id：" + raw,
                    "使用 --update-note <noteId>=<text>");
        }
        if (text.length() > 2048) {
            throw new LauncherException("note 超过 2048 字符", "缩短备注");
        }
        for (int i = 0; i < notes.size(); i++) {
            Note note = notes.get(i);
            if (note.id().equals(id)) {
                notes.set(i, new Note(note.id(), note.path(), text, note.author(), note.createdAt()));
                return;
            }
        }
        throw new LauncherException("note 不存在：" + id, "先读取 instance.json 的 notes[].id 再更新正文");
    }

    private void enforceVersionPolicy(InstanceManifest manifest) {
        for (ManagerState.State other : manager.list()) {
            if (other.instanceId().equals(manifest.id)) {
                continue;
            }
            if (knownVersion(manifest.appVersion) && knownVersion(other.appVersion())
                    && !manifest.appVersion.equalsIgnoreCase(other.appVersion())) {
                throw new LauncherException("实例版本混跑被拒绝：" + manifest.slug + " app=" + manifest.appVersion
                                + "，已登记 " + other.slug() + " app=" + other.appVersion(),
                        "MVP 所有实例必须使用同一 app/PG 版本");
            }
            if (knownVersion(manifest.pgVersion) && knownVersion(other.pgVersion())
                    && !manifest.pgVersion.equalsIgnoreCase(other.pgVersion())) {
                throw new LauncherException("实例版本混跑被拒绝：" + manifest.slug + " pg=" + manifest.pgVersion
                                + "，已登记 " + other.slug() + " pg=" + other.pgVersion(),
                        "MVP 所有实例必须使用同一 app/PG 版本");
            }
        }
    }

    private void enforceRunningVersionPolicy(InstanceManifest manifest) {
        for (ManagerState.State other : manager.list()) {
            if (other.instanceId().equals(manifest.id)
                    || !"running".equalsIgnoreCase(other.desiredState())) {
                continue;
            }
            if (knownVersion(manifest.appVersion) && knownVersion(other.appVersion())
                    && !manifest.appVersion.equalsIgnoreCase(other.appVersion())) {
                throw new LauncherException("实例版本混跑被拒绝：" + manifest.slug + " app=" + manifest.appVersion
                                + "，正在运行的 " + other.slug() + " app=" + other.appVersion(),
                        "先停止版本不同的实例；MVP 不允许不同 app/PG 版本同时运行");
            }
            if (knownVersion(manifest.pgVersion) && knownVersion(other.pgVersion())
                    && !manifest.pgVersion.equalsIgnoreCase(other.pgVersion())) {
                throw new LauncherException("实例版本混跑被拒绝：" + manifest.slug + " pg=" + manifest.pgVersion
                                + "，正在运行的 " + other.slug() + " pg=" + other.pgVersion(),
                        "先停止版本不同的实例；MVP 不允许不同 app/PG 版本同时运行");
            }
        }
    }

    private static boolean knownVersion(String value) {
        return value != null && !value.isBlank()
                && !"unknown".equalsIgnoreCase(value) && !"bundled".equalsIgnoreCase(value);
    }

    private void requireSamePorts(InstanceManifest existing, Map<String, Integer> requested, String flag) {
        if (!existing.ports.equals(requested)) {
            throw new LauncherException(flag + " 与实例已持久化端口不一致：" + requested + " != " + existing.ports,
                    "端口属于实例清单；要换端口段请新建实例");
        }
    }

    private Map<String, Integer> resolveNewPorts(Args parsed) throws IOException {
        if (parsed.portsFile != null) {
            return readPorts(parsed.portsFile);
        }
        if (parsed.portBase != null) {
            return portsFromBase(parsed.portBase);
        }
        Map<String, Integer> bundled = readPorts(appDir.resolve("ports.json"));
        if ("default".equals(parsed.instanceId)) {
            return bundled;
        }

        int base = bundled.get("ui");
        int slots = Math.min(512, (65_531 - base) / PORT_ORDER.size() + 1);
        int start = Math.floorMod(parsed.instanceId.hashCode(), slots);
        Map<Integer, String> reserved = siblingPorts();
        for (int step = 0; step < slots; step++) {
            int candidateBase = base + Math.floorMod(start + step, slots) * PORT_ORDER.size();
            Map<String, Integer> candidate = portsFromBase(candidateBase);
            boolean reservedBlock = candidate.values().stream()
                    .anyMatch(port -> reserved.containsKey(port) && !parsed.instanceId.equals(reserved.get(port)));
            if (!reservedBlock && canBindAll(candidate.values())) {
                return candidate;
            }
        }
        throw new LauncherException("无法为实例 " + parsed.instanceId + " 分配独立端口段",
                "用 --port-base <port> 或 --ports <file> 显式指定一段未被占用的连续五端口");
    }

    private static Map<String, Integer> portsFromBase(int base) {
        if (base < 1 || base + PORT_ORDER.size() - 1 > 65_535) {
            throw new LauncherException("端口段越界：" + base,
                    "--port-base 必须给五个连续 TCP 端口留出空间");
        }
        Map<String, Integer> parsed = new LinkedHashMap<>();
        for (int i = 0; i < PORT_ORDER.size(); i++) {
            parsed.put(PORT_ORDER.get(i), base + i);
        }
        return parsed;
    }

    private static boolean canBindAll(Iterable<Integer> candidatePorts) {
        for (int port : candidatePorts) {
            try (ServerSocket socket = new ServerSocket()) {
                socket.setReuseAddress(false);
                socket.bind(new InetSocketAddress("127.0.0.1", port));
            } catch (IOException unavailable) {
                return false;
            }
        }
        return true;
    }

    private Map<Integer, String> siblingPorts() {
        Map<Integer, String> reserved = new LinkedHashMap<>();
        for (ManagerState.State state : manager.list()) {
            reserveManifestPorts(Path.of(state.dataRoot()).resolve(INSTANCE_FILE), reserved);
        }
        Path instances = dataRoot.getParent();
        if (instances != null && Files.isDirectory(instances)) {
            try (var children = Files.list(instances)) {
                children.filter(Files::isDirectory)
                        .map(dir -> dir.resolve(INSTANCE_FILE))
                        .filter(Files::isRegularFile)
                        .forEach(file -> reserveManifestPorts(file, reserved));
            } catch (IOException error) {
                log("WARN: cannot inspect sibling instances: " + error.getMessage());
            }
        }
        return reserved;
    }

    private void reserveManifestPorts(Path file, Map<Integer, String> reserved) {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            InstanceManifest sibling = readInstanceManifest(file);
            for (int port : sibling.ports.values()) {
                reserved.put(port, sibling.id);
            }
        } catch (RuntimeException | IOException ignored) {
            // A corrupt sibling must not prevent this instance from starting. Its ports are still
            // protected by the bind probe below.
        }
    }

    private void requireUniquePorts(InstanceManifest manifest) {
        Map<Integer, String> owned = siblingPorts();
        for (Map.Entry<String, Integer> port : manifest.ports.entrySet()) {
            String owner = owned.get(port.getValue());
            if (owner != null && !owner.equals(manifest.id)) {
                throw new LauncherException("端口已被实例 " + owner + " 使用："
                                + port.getKey() + "=" + port.getValue(),
                        "每个实例必须使用独立端口段；用 --port-base 或 --ports 指定未占用端口");
            }
        }
    }

    private void requireBindablePorts(InstanceManifest manifest) {
        if (!canBindAll(manifest.ports.values())) {
            throw new LauncherException("实例端口段当前不可绑定：" + manifest.ports,
                    "停止占用该端口的进程，或用 --port-base/--ports 指定干净端口段");
        }
    }

    private void requireUniqueStack(String stackId) {
        List<String> conflicts = new ArrayList<>();
        for (ManagerState.State state : manager.list()) {
            if (stackId.equals(state.stackId())) {
                conflicts.add(state.slug() + "(" + state.instanceId() + ")");
            }
        }
        Path instances = dataRoot.getParent();
        if (instances != null && Files.isDirectory(instances)) {
            try (var children = Files.list(instances)) {
                children.filter(Files::isDirectory)
                        .map(dir -> dir.resolve(INSTANCE_FILE))
                        .filter(Files::isRegularFile)
                        .forEach(file -> {
                            try {
                                InstanceManifest sibling = readInstanceManifest(file);
                                if (stackId.equals(sibling.stackId) && !conflicts.contains(sibling.id)) {
                                    conflicts.add(sibling.id);
                                }
                            } catch (IOException | RuntimeException ignored) {
                                // A corrupt sibling is reported when that instance is opened.
                            }
                        });
            } catch (IOException error) {
                throw new LauncherException("无法检查其他实例的 stack id：" + error.getMessage(),
                        "确认 " + instances + " 可读");
            }
        }
        if (!conflicts.isEmpty()) {
            throw new LauncherException("stack id 已被实例 " + conflicts.get(0) + " 使用：" + stackId,
                    "每个实例必须使用独立 stack id；用 --stack 显式指定另一值");
        }
    }

    private void refreshRuntimeVersions(InstanceManifest manifest, Args parsed) {
        String detectedAppVersion = firstNonBlank(
                System.getenv("XIHE_APP_VERSION"),
                readTrimmed(appDir.resolve("VERSION")),
                readTrimmed(appDir.resolve("version.txt")));
        String detectedPgVersion = firstNonBlank(
                readTrimmed(dataRoot.resolve("data").resolve("pg").resolve("PG_VERSION")),
                readTrimmed(pgPayloadDir().resolve("PG_VERSION")));
        manifest.appVersion = resolveVersion("app", manifest.appVersion, detectedAppVersion,
                parsed.appVersion, "unknown");
        manifest.pgVersion = resolveVersion("PostgreSQL", manifest.pgVersion, detectedPgVersion,
                parsed.pgVersion, "bundled");
        manifest.gitCommit = firstNonBlank(
                parsed.gitCommit,
                System.getenv("XIHE_BUILD_COMMIT"),
                System.getenv("XIHE_GIT_COMMIT"),
                readTrimmed(appDir.resolve("build-commit.txt")),
                manifest.gitCommit,
                "unknown");
        manifest.nodeVersion = keepManifestVersion(manifest.nodeVersion, parsed.nodeVersion,
                System.getenv("XIHE_NODE_VERSION"),
                readTrimmed(payloadDir.resolve("node").resolve("VERSION")));
        manifest.mxcVersion = keepManifestVersion(manifest.mxcVersion, parsed.mxcVersion,
                System.getenv("XIHE_MXC_VERSION"),
                readTrimmed(payloadDir.resolve("mxc").resolve("VERSION")));
        manifest.dbSchemaVersion = keepManifestVersion(manifest.dbSchemaVersion, parsed.dbSchemaVersion,
                System.getenv("XIHE_DB_SCHEMA_VERSION"),
                readTrimmed(payloadDir.resolve("cp").resolve("db-schema.version")));
        refreshRuntimeCachePaths(manifest);
        manifest.updatedAt = Instant.now().toString();
    }

    private static String keepManifestVersion(String recorded, String explicit, String... detected) {
        String requested = explicit == null ? "" : explicit.trim();
        if (!requested.isBlank()) {
            return checkedVersion(requested);
        }
        String before = firstNonBlank(recorded);
        if (!before.isBlank() && !"unknown".equalsIgnoreCase(before) && !"bundled".equalsIgnoreCase(before)) {
            return checkedVersion(before);
        }
        String latest = firstNonBlank(detected);
        return latest.isBlank() ? "unknown" : checkedVersion(latest);
    }

    private static String resolveVersion(String label, String recorded, String detected, String explicit,
            String fallback) {
        String requested = explicit == null ? "" : explicit.trim();
        String before = firstNonBlank(recorded);
        String now = firstNonBlank(detected);
        if (!requested.isBlank()) {
            return checkedVersion(requested);
        }
        if (!before.isBlank() && !"unknown".equalsIgnoreCase(before) && !"bundled".equalsIgnoreCase(before)
                && !now.isBlank() && !"unknown".equalsIgnoreCase(now) && !before.equals(now)) {
            throw new LauncherException(label + " 版本发生变化：" + before + " -> " + now,
                    "MVP 不允许实例静默混跑版本；用 --"
                            + ("PostgreSQL".equals(label) ? "pg-version" : "app-version")
                            + " 显式记录升级后再启动");
        }
        if (!now.isBlank()) {
            return checkedVersion(now);
        }
        return before.isBlank() ? fallback : checkedVersion(before);
    }

    private static String checkedVersion(String value) {
        String version = value == null ? "" : value.trim();
        if (!version.matches("[A-Za-z0-9][A-Za-z0-9._+-]{0,127}")) {
            throw new LauncherException("版本标识不合法：" + value,
                    "版本只允许字母、数字、点、下划线和短横线/加号，且不能以路径分隔符开头");
        }
        return version;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return "";
    }

    private static String readTrimmed(Path file) {
        try {
            return Files.isRegularFile(file) ? Files.readString(file, StandardCharsets.UTF_8).trim() : null;
        } catch (IOException ignored) {
            return null;
        }
    }

    private static String databaseNameFor(String instanceId) {
        String safe = sanitizeIdentifier(instanceId.toLowerCase(Locale.ROOT), 48);
        return normalizeDatabaseName("xihe_" + (safe.isBlank() ? "instance" : safe));
    }

    private static String normalizeDatabaseName(String raw) {
        String value = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (!value.matches("[a-z][a-z0-9_]{0,62}")) {
            throw new LauncherException("database 名不合法：" + raw,
                    "database 只能使用小写字母、数字和下划线，并以字母开头（最长 63 字符）");
        }
        return value;
    }

    private static String normalizeStackId(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (!value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,63}")) {
            throw new LauncherException("stack id 不合法：" + raw,
                    "stack id 只能使用字母、数字、点、下划线、冒号和短横线（最长 64 字符）");
        }
        return value;
    }

    private static String normalizePurpose(String raw) {
        String value = raw == null || raw.isBlank() ? "production" : raw.trim().toLowerCase(Locale.ROOT);
        if (!List.of("production", "test", "candidate").contains(value)) {
            throw new LauncherException("实例 purpose 不合法：" + raw,
                    "--purpose 只接受 production、test 或 candidate");
        }
        return value;
    }

    private static String sanitizeIdentifier(String raw, int maxLength) {
        String safe = raw.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]+", "_");
        safe = safe.replaceAll("^_+|_+$", "");
        if (safe.length() > maxLength) {
            safe = safe.substring(0, Math.max(1, maxLength - 9)) + "_"
                    + Integer.toUnsignedString(raw.hashCode(), 16);
        }
        return safe;
    }

    private static String sandboxContainerPrefix(String stackId) {
        String safe = sanitizeIdentifier(stackId, 40);
        String digest = Integer.toUnsignedString(stackId.hashCode(), 16);
        return "xihe-ws-" + (safe.isBlank() ? "instance" : safe) + "-" + digest + "-ws_";
    }

    private static String ownOrigin(int cpPort) {
        return "http://127.0.0.1:" + cpPort;
    }

    private static void addOrigin(List<String> origins, String raw) {
        String canonical = canonicalOrigin(raw);
        if (!origins.contains(canonical)) {
            origins.add(canonical);
        }
    }

    private static String canonicalOrigin(String raw) {
        try {
            URI uri = new URI(raw == null ? "" : raw.trim());
            if (!List.of("http", "https").contains(uri.getScheme())
                    || uri.getHost() == null
                    || uri.getPort() < 1
                    || uri.getUserInfo() != null
                    || (uri.getPath() != null && !uri.getPath().isEmpty() && !"/".equals(uri.getPath()))
                    || uri.getQuery() != null
                    || uri.getFragment() != null) {
                throw new IllegalArgumentException();
            }
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            if (host.contains(":")) {
                host = "[" + host + "]";
            }
            return uri.getScheme().toLowerCase(Locale.ROOT) + "://" + host + ":" + uri.getPort();
        } catch (URISyntaxException | IllegalArgumentException error) {
            throw new LauncherException("browser origin 不合法：" + raw,
                    "只接受 scheme://host:port 的精确 origin，不接受路径、查询、片段或 userinfo");
        }
    }

    private Map<String, Integer> readPorts(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            throw new LauncherException("ports.json 不存在：" + file,
                    "安装包不完整：ports.json 由构建期从 packages/xhkit/src/lib/stack-ports.mts 生成（D32-11），重新安装即可");
        }
        return portsFromText(Files.readString(file, StandardCharsets.UTF_8), file.toString());
    }

    private static Map<String, Integer> portsFromText(String text, String source) {
        String block = jsonObject(text, "ports");
        if (block == null) {
            throw new LauncherException("ports 清单缺 ports 对象：" + source,
                    "ports 文件必须包含五个 127.0.0.1 端口");
        }
        Map<String, Integer> parsed = new LinkedHashMap<>();
        Matcher matcher = Pattern.compile("\"(ui|cp|agent|runtime|postgres|pg)\"\\s*:\\s*(\\d+)").matcher(block);
        while (matcher.find()) {
            String key = "postgres".equals(matcher.group(1)) ? "pg" : matcher.group(1);
            parsed.put(key, Integer.parseInt(matcher.group(2)));
        }
        for (String key : PORT_ORDER) {
            if (!parsed.containsKey(key)) {
                throw new LauncherException("ports 清单缺端口 " + key + "：" + source,
                        "ports 文件必须包含 ui/cp/agent/runtime/pg 五个端口");
            }
            int port = parsed.get(key);
            if (port < 1 || port > 65_535) {
                throw new LauncherException("端口越界 " + key + "=" + port + "：" + source,
                        "端口必须在 1..65535");
            }
        }
        if (parsed.values().stream().distinct().count() != PORT_ORDER.size()) {
            throw new LauncherException("ports 清单存在重复端口：" + source,
                    "五个服务必须各用独立端口");
        }
        return parsed;
    }

    /**
     * Serializes the bounded {@code instance edit} commands before the launcher opens manager.db.
     * The manifest itself is already CAS-guarded under its own file lock; this lock keeps the
     * manager SQLite connection setup and short writes from racing each other.
     */
    private void acquireManagerCommandLock(Args parsed) throws IOException {
        if (!"instance".equals(parsed.action) || !"edit".equals(parsed.instanceAction)) {
            return;
        }
        Path lockFile = ManagerState.defaultDbPath().resolveSibling("manager.command.lock");
        Files.createDirectories(lockFile.getParent());
        managerCommandLockChannel = FileChannel.open(lockFile, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE);
        managerCommandLock = managerCommandLockChannel.lock();
    }

    private void releaseManagerCommandLock() {
        try {
            if (managerCommandLock != null) {
                managerCommandLock.release();
            }
        } catch (IOException ignored) {
            // best effort
        } finally {
            managerCommandLock = null;
            try {
                if (managerCommandLockChannel != null) {
                    managerCommandLockChannel.close();
                }
            } catch (IOException ignored) {
                // best effort
            } finally {
                managerCommandLockChannel = null;
            }
        }
    }

    private void acquireInstanceLock() throws IOException {
        Files.createDirectories(runDir);
        Path lockFile = runDir.resolve("launcher.lock");
        instanceLockChannel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            instanceLock = instanceLockChannel.tryLock();
        } catch (OverlappingFileLockException error) {
            instanceLock = null;
        }
        if (instanceLock == null) {
            releaseInstanceLock();
            throw new LauncherException("实例 " + instance.id + " 已有 launcher 在运行",
                    "等待另一个 start/stop 完成，或确认无 launcher 进程后删除 " + lockFile);
        }
        log("instance=" + instance.id + " lock=" + lockFile);
    }

    private void releaseInstanceLock() {
        try {
            if (instanceLock != null && instanceLock.isValid()) {
                instanceLock.release();
            }
        } catch (IOException ignored) {
            // the OS releases the lock with the process; do not mask the real launcher outcome
        } finally {
            instanceLock = null;
            try {
                if (instanceLockChannel != null) {
                    instanceLockChannel.close();
                }
            } catch (IOException ignored) {
                // best effort
            } finally {
                instanceLockChannel = null;
            }
        }
    }

    private static InstanceManifest readInstanceManifest(Path file) throws IOException {
        String text = Files.readString(file, StandardCharsets.UTF_8);
        InstanceManifest manifest = new InstanceManifest();
        manifest.source = file;
        manifest.slug = file.getParent().getFileName().toString();
        Map<String, Object> root;
        try {
            root = InstanceJson.parse(text);
            InstanceSchema.validate(root);
        } catch (IllegalArgumentException error) {
            throw new LauncherException("instance.json 无效：" + error.getMessage() + "：" + file,
                    "按 launcher/instance.schema.json 修复；unknown key、旧扁平字段和 JSONC 都会被拒绝");
        }
        manifest.schemaVersion = (int) InstanceJson.integer(root, "schemaVersion");
        manifest.id = InstanceJson.string(root, "instanceId");
        manifest.purpose = normalizePurpose(InstanceJson.string(root, "purpose"));
        manifest.description = InstanceJson.string(root, "description");
        manifest.name = manifest.description;
        manifest.dataRoot = Path.of(InstanceJson.string(root, "dataRoot")).toAbsolutePath().normalize();
        Map<String, Object> versions = InstanceJson.object(root, "versions");
        manifest.appVersion = InstanceJson.string(versions, "app");
        manifest.pgVersion = InstanceJson.string(versions, "pg");
        manifest.nodeVersion = InstanceJson.string(versions, "node");
        manifest.mxcVersion = InstanceJson.string(versions, "mxc");
        Map<String, Object> portObject = InstanceJson.object(root, "ports");
        manifest.ports = new LinkedHashMap<>();
        for (String key : PORT_ORDER) {
            manifest.ports.put(key, (int) InstanceJson.integer(portObject, key));
        }
        manifest.storageRoots = new ArrayList<>();
        for (Object item : InstanceJson.array(root, "storageRoots")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> entry = (Map<String, Object>) item;
            manifest.storageRoots.add(new StorageRoot(
                    InstanceJson.string(entry, "rootId"),
                    InstanceJson.string(entry, "kind"),
                    Path.of(InstanceJson.string(entry, "path")).toAbsolutePath().normalize(),
                    InstanceJson.integer(entry, "quotaBytes"),
                    (int) InstanceJson.integer(entry, "priority"),
                    InstanceJson.bool(entry, "enabled")));
        }
        manifest.labels = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : InstanceJson.object(root, "labels").entrySet()) {
            manifest.labels.put(entry.getKey(), String.valueOf(entry.getValue()));
        }
        manifest.notes = new ArrayList<>();
        for (Object item : InstanceJson.array(root, "notes")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> entry = (Map<String, Object>) item;
            manifest.notes.add(new Note(InstanceJson.string(entry, "id"),
                    InstanceJson.optionalString(entry, "path"), InstanceJson.string(entry, "text"),
                    InstanceJson.string(entry, "author"), InstanceJson.string(entry, "createdAt")));
        }
        manifest.runtimeCacheRoot = resolveRuntimeCacheRoot(null);
        manifest.stackId = "stack-" + sanitizeIdentifier(manifest.slug, 48);
        manifest.databaseName = databaseNameFor(manifest.slug);
        manifest.browserAllowedOrigins = new ArrayList<>();
        manifest.browserAllowedOrigins.add(ownOrigin(manifest.ports.get("cp")));
        manifest.autoStart = false;
        manifest.desiredState = "stopped";
        installDefaultPaths(manifest);
        validateManifestPaths(manifest, file.toString());
        return manifest;
    }

    private void writeInstanceManifest(InstanceManifest manifest) throws IOException {
        writeInstanceManifest(manifest, null);
    }

    private void writeInstanceManifest(InstanceManifest manifest, String expected) throws IOException {
        validateStorageRoots(manifest);
        installDefaultPaths(manifest);
        validateManifestPaths(manifest, dataRoot.resolve(INSTANCE_FILE).toString());
        if (manifest.createdAt == null || manifest.createdAt.isBlank()) {
            manifest.createdAt = Instant.now().toString();
        }
        String json = canonicalManifest(manifest);
        try {
            InstanceSchema.validate(InstanceJson.parse(json));
        } catch (IllegalArgumentException error) {
            throw new LauncherException("launcher 生成的 instance.json 不符合 schema：" + error.getMessage(),
                    "修复 launcher 的 manifest 写出逻辑；不要放宽 schema");
        }
        String hash = InstanceJson.sha256(json);
        Path file = dataRoot.resolve(INSTANCE_FILE);
        Path backup = file.resolveSibling(INSTANCE_FILE + ".bak");
        Path lockFile = dataRoot.resolve("run").resolve("instance-manifest.lock");
        Files.createDirectories(lockFile.getParent());
        try (FileChannel lockChannel = FileChannel.open(lockFile, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE);
                FileLock lock = lockChannel.lock()) {
            ManagerState.State previous = manager.get(manifest.id);
            requireExpectedManifestAtWrite(expected, file, previous);
            boolean contentChanged = previous == null || !hash.equals(previous.manifestSha256());
            boolean stateChanged = previous == null || managerStateChanged(previous, manifest, hash);
            if (!contentChanged && !stateChanged) {
                manifest.revision = previous.revision();
                manifest.updatedAt = previous.updatedAt();
                manifest.manifestSha256 = hash;
                return;
            }
            long revision = previous == null ? 1 : previous.revision() + 1;
            manifest.revision = revision;
            manifest.updatedAt = Instant.now().toString();
            manifest.manifestSha256 = hash;
            ManagerState.State candidate = stateFrom(manifest, hash, revision);
            boolean managerUpdated = false;
            try {
                manager.put(candidate, previous == null ? null : previous.revision());
                managerUpdated = true;
                if (contentChanged) {
                    if (Files.isRegularFile(file)) {
                        Files.copy(file, backup, StandardCopyOption.REPLACE_EXISTING);
                    }
                    atomicWriteUtf8(file, json);
                }
            } catch (RuntimeException conflict) {
                if (managerUpdated) {
                    rollbackManagerState(manifest.id, previous, revision);
                }
                if (conflict instanceof LauncherException launcherException) {
                    throw launcherException;
                }
                throw new LauncherException("instance.json 乐观并发校验失败：" + conflict.getMessage(),
                        "另一个 launcher 正在修改同一实例；重试本次操作");
            } catch (IOException writeError) {
                if (managerUpdated) {
                    rollbackManagerState(manifest.id, previous, revision);
                }
                throw writeError;
            }
            manager.audit(manifest.id, currentActor(), previous == null ? null : previous.manifestSha256(),
                    hash, contentChanged ? "write instance.json" : "update manager state");
            if (contentChanged) {
                System.out.println("[launcher] manifest id=" + manifest.id + " slug=" + instanceSlug
                        + " revision=" + revision + " sha256=" + hash);
            }
        }
    }

    private static void requireExpectedManifestAtWrite(
            String expected, Path file, ManagerState.State previous) throws IOException {
        if (expected == null || expected.isBlank()) {
            return;
        }
        String token = expected.trim();
        if (token.matches("[0-9]{1,18}")) {
            long actualRevision = previous == null ? 0 : previous.revision();
            if (Long.parseLong(token) != actualRevision) {
                throw new LauncherException("instance.json revision 冲突：expected=" + token
                        + " actual=" + actualRevision,
                        "重新读取 instance.json 后再提交；不要覆盖其他 launcher/manager 的更新");
            }
            return;
        }
        String expectedSha = token.startsWith("sha256:")
                ? token.substring("sha256:".length()) : token;
        String actualSha = Files.isRegularFile(file)
                ? InstanceJson.sha256(Files.readString(file, StandardCharsets.UTF_8)) : "";
        if (!expectedSha.matches("[0-9a-f]{64}")) {
            throw new LauncherException("--expect 只接受 revision 整数或 sha256:",
                    "例如 --expect 3 或 --expect sha256:" + actualSha);
        }
        if (!expectedSha.equals(actualSha)) {
            throw new LauncherException("instance.json sha256 冲突：expected=" + expectedSha
                    + " actual=" + actualSha,
                    "重新读取 instance.json 后再提交；.bak 保留上一次内容");
        }
    }

    private void rollbackManagerState(String instanceId, ManagerState.State previous, long writtenRevision) {
        try {
            if (previous == null) {
                manager.delete(instanceId);
            } else {
                manager.put(previous, writtenRevision);
            }
        } catch (RuntimeException rollbackError) {
            log("ERROR: manager state rollback failed after instance.json write error: " + rollbackError);
        }
    }

    private static String currentActor() {
        String user = System.getProperty("user.name", "launcher");
        return user == null || user.isBlank() ? "launcher" : user;
    }

    private boolean managerStateChanged(ManagerState.State previous, InstanceManifest manifest, String hash) {
        return !java.util.Objects.equals(previous.instanceId(), manifest.id)
                || !java.util.Objects.equals(previous.slug(), instanceSlug)
                || !java.util.Objects.equals(previous.displayName(), manifest.name)
                || previous.autoStart() != manifest.autoStart
                || !java.util.Objects.equals(previous.desiredState(), manifest.desiredState)
                || !java.util.Objects.equals(previous.lastExit(), manifest.lastExit)
                || !java.util.Objects.equals(previous.dataRoot(), InstanceJson.portable(dataRoot))
                || !java.util.Objects.equals(previous.purpose(), manifest.purpose)
                || !java.util.Objects.equals(previous.appVersion(), manifest.appVersion)
                || !java.util.Objects.equals(previous.pgVersion(), manifest.pgVersion)
                || !java.util.Objects.equals(previous.nodeVersion(), manifest.nodeVersion)
                || !java.util.Objects.equals(previous.mxcVersion(), manifest.mxcVersion)
                || !java.util.Objects.equals(previous.dbSchemaVersion(), manifest.dbSchemaVersion)
                || !java.util.Objects.equals(previous.gitCommit(), manifest.gitCommit)
                || !java.util.Objects.equals(previous.stackId(), manifest.stackId)
                || !java.util.Objects.equals(previous.databaseName(), manifest.databaseName)
                || !java.util.Objects.equals(previous.runtimeCacheRoot().toAbsolutePath().normalize(),
                        manifest.runtimeCacheRoot.toAbsolutePath().normalize())
                || !java.util.Objects.equals(previous.browserOrigins(), manifest.browserAllowedOrigins)
                || !java.util.Objects.equals(previous.manifestSha256(), hash);
    }

    private static String canonicalManifest(InstanceManifest manifest) {
        StringBuilder json = new StringBuilder();
        json.append("{\n");
        json.append("  \"schemaVersion\": ").append(INSTANCE_SCHEMA_VERSION).append(",\n");
        json.append("  \"instanceId\": ").append(InstanceJson.quote(manifest.id)).append(",\n");
        json.append("  \"purpose\": ").append(InstanceJson.quote(manifest.purpose)).append(",\n");
        json.append("  \"description\": ").append(InstanceJson.quote(manifest.description)).append(",\n");
        json.append("  \"dataRoot\": ").append(InstanceJson.quote(InstanceJson.portable(manifest.dataRoot)))
                .append(",\n");
        json.append("  \"versions\": {\n");
        json.append("    \"app\": ").append(InstanceJson.quote(manifest.appVersion)).append(",\n");
        json.append("    \"pg\": ").append(InstanceJson.quote(manifest.pgVersion)).append(",\n");
        json.append("    \"node\": ").append(InstanceJson.quote(manifest.nodeVersion)).append(",\n");
        json.append("    \"mxc\": ").append(InstanceJson.quote(manifest.mxcVersion)).append("\n");
        json.append("  },\n");
        json.append("  \"ports\": {\n");
        List<String> portEntries = new ArrayList<>();
        for (String key : PORT_ORDER) {
            portEntries.add("    " + InstanceJson.quote(key) + ": " + manifest.ports.get(key));
        }
        json.append(String.join(",\n", portEntries)).append("\n  },\n");
        json.append("  \"storageRoots\": [\n");
        List<StorageRoot> roots = new ArrayList<>(manifest.storageRoots);
        roots.sort(Comparator.comparing(StorageRoot::rootId));
        for (int i = 0; i < roots.size(); i++) {
            StorageRoot root = roots.get(i);
            json.append("    {\n");
            json.append("      \"rootId\": ").append(InstanceJson.quote(root.rootId())).append(",\n");
            json.append("      \"kind\": ").append(InstanceJson.quote(root.kind())).append(",\n");
            json.append("      \"path\": ").append(InstanceJson.quote(InstanceJson.portable(root.path()))).append(",\n");
            json.append("      \"quotaBytes\": ").append(root.quotaBytes()).append(",\n");
            json.append("      \"priority\": ").append(root.priority()).append(",\n");
            json.append("      \"enabled\": ").append(root.enabled()).append("\n");
            json.append("    }");
            if (i < roots.size() - 1) {
                json.append(",");
            }
            json.append("\n");
        }
        json.append("  ],\n");
        json.append("  \"labels\": {\n");
        List<String> labelEntries = new ArrayList<>();
        for (String key : new ArrayList<>(manifest.labels.keySet()).stream().sorted().toList()) {
            labelEntries.add("    " + InstanceJson.quote(key) + ": "
                    + InstanceJson.quote(manifest.labels.get(key)));
        }
        json.append(String.join(",\n", labelEntries));
        json.append(labelEntries.isEmpty() ? "  },\n" : "\n  },\n");
        json.append("  \"notes\": [");
        for (int i = 0; i < manifest.notes.size(); i++) {
            Note note = manifest.notes.get(i);
            if (i > 0) {
                json.append(",");
            }
            json.append("\n    {\n");
            json.append("      \"id\": ").append(InstanceJson.quote(note.id())).append(",\n");
            if (note.path() != null) {
                json.append("      \"path\": ").append(InstanceJson.quote(note.path())).append(",\n");
            }
            json.append("      \"text\": ").append(InstanceJson.quote(note.text())).append(",\n");
            json.append("      \"author\": ").append(InstanceJson.quote(note.author())).append(",\n");
            json.append("      \"createdAt\": ").append(InstanceJson.quote(note.createdAt())).append("\n");
            json.append("    }");
        }
        json.append(manifest.notes.isEmpty() ? "]\n" : "\n  ]\n");
        json.append("}\n");
        return json.toString();
    }

    private static String storageRootsJson(InstanceManifest manifest) {
        List<StorageRoot> roots = new ArrayList<>(manifest.storageRoots);
        roots.sort(Comparator.comparing(StorageRoot::rootId));
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < roots.size(); i++) {
            StorageRoot root = roots.get(i);
            if (i > 0) {
                json.append(',');
            }
            json.append("{\"rootId\":").append(InstanceJson.quote(root.rootId()))
                    .append(",\"kind\":").append(InstanceJson.quote(root.kind()))
                    .append(",\"path\":").append(InstanceJson.quote(InstanceJson.portable(root.path())))
                    .append(",\"quotaBytes\":").append(root.quotaBytes())
                    .append(",\"priority\":").append(root.priority())
                    .append(",\"enabled\":").append(root.enabled()).append('}');
        }
        return json.append(']').toString();
    }

    /**
     * Stable machine view for task-2031. Only the D-2001 deployment topology is exposed: no
     * secrets, no runtime health, no actual/observed ports, and no absolute-host-only path beyond
     * dataRoot/storageRoots (which the admin manifest itself owns). Keys and nesting are fixed so a
     * typed client can diff the output byte-for-byte.
     */
    private static String instanceManifestJson(InstanceManifest manifest, String raw) {
        StringBuilder json = new StringBuilder("{\n");
        json.append("  \"schemaVersion\": ").append(manifest.schemaVersion).append(",\n");
        json.append("  \"instanceId\": ").append(InstanceJson.quote(manifest.id)).append(",\n");
        json.append("  \"purpose\": ").append(InstanceJson.quote(manifest.purpose)).append(",\n");
        json.append("  \"description\": ").append(InstanceJson.quote(manifest.description)).append(",\n");
        json.append("  \"dataRoot\": ").append(InstanceJson.quote(InstanceJson.portable(manifest.dataRoot)))
                .append(",\n");
        json.append("  \"versions\": {\n");
        json.append("    \"app\": ").append(InstanceJson.quote(manifest.appVersion)).append(",\n");
        json.append("    \"pg\": ").append(InstanceJson.quote(manifest.pgVersion)).append(",\n");
        json.append("    \"node\": ").append(InstanceJson.quote(manifest.nodeVersion)).append(",\n");
        json.append("    \"mxc\": ").append(InstanceJson.quote(manifest.mxcVersion)).append("\n");
        json.append("  },\n");
        json.append("  \"ports\": {\n");
        List<String> ports = new ArrayList<>();
        for (String key : PORT_ORDER) {
            ports.add("    " + InstanceJson.quote(key) + ": " + manifest.ports.get(key));
        }
        json.append(String.join(",\n", ports)).append("\n  },\n");
        json.append("  \"storageRoots\": ").append(storageRootsJson(manifest)).append(",\n");
        json.append("  \"labels\": ").append(labelsJson(manifest.labels)).append(",\n");
        json.append("  \"notes\": ").append(notesJson(manifest.notes)).append(",\n");
        json.append("  \"revision\": ").append(manifest.revision).append(",\n");
        json.append("  \"sha256\": ").append(InstanceJson.quote(InstanceJson.sha256(raw))).append(",\n");
        json.append("  \"createdAt\": ").append(InstanceJson.quote(manifest.createdAt)).append(",\n");
        json.append("  \"updatedAt\": ").append(InstanceJson.quote(manifest.updatedAt)).append("\n");
        return json.append("}").toString();
    }

    private static String labelsJson(Map<String, String> labels) {
        StringBuilder json = new StringBuilder("{");
        List<String> keys = new ArrayList<>(labels.keySet());
        keys.sort(String::compareTo);
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) {
                json.append(',');
            }
            String key = keys.get(i);
            json.append(InstanceJson.quote(key)).append(':')
                    .append(InstanceJson.quote(labels.get(key)));
        }
        return json.append('}').toString();
    }

    private static String notesJson(List<Note> notes) {
        StringBuilder json = new StringBuilder("[");
        List<Note> ordered = new ArrayList<>(notes);
        ordered.sort(Comparator.comparing(Note::createdAt).thenComparing(Note::id));
        for (int i = 0; i < ordered.size(); i++) {
            if (i > 0) {
                json.append(',');
            }
            Note note = ordered.get(i);
            json.append("{\"id\":").append(InstanceJson.quote(note.id()));
            if (note.path() != null) {
                json.append(",\"path\":").append(InstanceJson.quote(note.path()));
            }
            json.append(",\"text\":").append(InstanceJson.quote(note.text()))
                    .append(",\"author\":").append(InstanceJson.quote(note.author()))
                    .append(",\"createdAt\":").append(InstanceJson.quote(note.createdAt()))
                    .append('}');
        }
        return json.append(']').toString();
    }

    private static String instanceManifestErrorJson(String detail) {
        String safe = detail == null || detail.isBlank() ? "instance manifest read failed" : detail;
        return "{\"error\":{\"code\":\"INSTANCE_MANIFEST_READ_FAILED\",\"detail\":"
                + InstanceJson.quote(safe) + "}}";
    }

    /**
     * javac/JVM startup warnings (for example the restricted FFM notice on JDK 25) can precede our
     * output. The marker line lets a caller consume exactly one JSON document while stderr remains
     * untouched for diagnosis.
     */
    private static void emitJsonError(String detail) {
        String json = instanceManifestErrorJson(detail);
        System.out.println(JSON_MARKER + json);
        System.err.println(json);
    }

    private static String redactManifestPath(String detail, Path file) {
        if (detail == null) {
            return "instance manifest read failed";
        }
        String normalized = detail;
        for (Path candidate : List.of(file.toAbsolutePath().normalize(),
                file.toAbsolutePath().normalize().getParent())) {
            normalized = normalized.replace(candidate.toString(), "<instance>");
            normalized = normalized.replace(InstanceJson.portable(candidate), "<instance>");
        }
        return normalized;
    }

    private static void installDefaultPaths(InstanceManifest manifest) {
        Path root = manifest.dataRoot;
        manifest.paths.clear();
        manifest.paths.put("data", root.resolve("data").toString());
        manifest.paths.put("pg", root.resolve("data").resolve("pg").toString());
        manifest.paths.put("logs", root.resolve("logs").toString());
        manifest.paths.put("run", root.resolve("run").toString());
        manifest.paths.put("secrets", root.resolve("secrets").toString());
        manifest.paths.put("config", root.resolve("config").toString());
        Path blobs = manifest.storageRoots.stream()
                .filter(item -> "default".equals(item.rootId()))
                .map(StorageRoot::path)
                .findFirst()
                .orElse(root.resolve("data").resolve("blobs"));
        manifest.paths.put("blobs", blobs.toString());
        manifest.paths.put("workspaces", root.resolve("data").resolve("workspaces").toString());
        manifest.paths.put("runtimeState", root.resolve("data").resolve("runtime-state").toString());
        manifest.paths.put("mcpPackages", root.resolve("data").resolve("mcp-packages").toString());
        manifest.paths.put("mxcRoot", root.resolve("data").resolve("mxc").toString());
        manifest.paths.put("nodeRoot", root.resolve("data").resolve("node").toString());
        manifest.paths.put("mxcOverride", root.resolve("data").resolve("mxc").toString());
        manifest.paths.put("plugins", root.resolve("data").resolve("plugins").toString());
        refreshRuntimeCachePaths(manifest);
    }

    private static void refreshRuntimeCachePaths(InstanceManifest manifest) {
        Path cache = manifest.runtimeCacheRoot == null
                ? resolveRuntimeCacheRoot(null)
                : manifest.runtimeCacheRoot;
        manifest.paths.put("appRuntime", cache.resolve("app").resolve(manifest.appVersion).toString());
        manifest.paths.put("pgRuntime", cache.resolve("pgsql").resolve(manifest.pgVersion).toString());
        manifest.paths.put("mxcManaged", cache.resolve("mxc").resolve(manifest.mxcVersion).toString());
        if (manifest.paths.get("mxcOverride") == null) {
            manifest.paths.put("mxcOverride", manifest.paths.get("mxcRoot"));
        }
    }

    private static void validateManifestPaths(InstanceManifest manifest, String source) {
        Path root = manifest.dataRoot.toAbsolutePath().normalize();
        Path cache = manifest.runtimeCacheRoot.toAbsolutePath().normalize();
        Set<String> sharedReadOnly = Set.of("appRuntime", "pgRuntime", "mxcManaged");
        for (Map.Entry<String, String> entry : manifest.paths.entrySet()) {
            Path path = Path.of(entry.getValue());
            if (!path.isAbsolute()) {
                path = root.resolve(path);
            }
            path = path.toAbsolutePath().normalize();
            boolean storageRoot = false;
            if ("blobs".equals(entry.getKey())) {
                for (StorageRoot item : manifest.storageRoots) {
                    if (path.equals(item.path())) {
                        storageRoot = true;
                        break;
                    }
                }
            }
            Path expectedRoot = sharedReadOnly.contains(entry.getKey()) ? cache : root;
            if (!storageRoot && !path.startsWith(expectedRoot)) {
                throw new LauncherException("实例路径越界 " + entry.getKey() + "=" + path + "：" + source,
                        sharedReadOnly.contains(entry.getKey())
                                ? "共享 runtime cache 路径必须位于 runtimeCacheRoot 内"
                                : "实例可变状态必须位于 dataRoot 内；共享只读 payload 不得写进实例路径");
            }
        }
    }

    private static void atomicWriteUtf8(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp-" + ProcessHandle.current().pid());
        Files.writeString(tmp, content, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
        try {
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException unavailable) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String requiredJsonString(String json, String key, Path source) {
        String value = jsonString(json, key);
        if (value == null || value.isBlank()) {
            throw new LauncherException("清单缺 " + key + "：" + source,
                    "instance.json 必须由 launcher 生成；不要手工删除必填字段");
        }
        return value;
    }

    private static String jsonString(String json, String key) {
        if (json == null) {
            return null;
        }
        Matcher matcher = Pattern.compile("\"" + Pattern.quote(key)
                + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"").matcher(json);
        return matcher.find() ? unescapeJson(matcher.group(1)) : null;
    }

    private static int jsonInt(String json, String key, int fallback) {
        Matcher matcher = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(-?\\d+)").matcher(json);
        return matcher.find() ? Integer.parseInt(matcher.group(1)) : fallback;
    }

    private static boolean jsonBoolean(String json, String key, boolean fallback) {
        Matcher matcher = Pattern.compile("\"" + Pattern.quote(key)
                + "\"\\s*:\\s*(true|false)", Pattern.CASE_INSENSITIVE).matcher(json);
        return matcher.find() ? Boolean.parseBoolean(matcher.group(1)) : fallback;
    }

    private static List<String> jsonStringArray(String json, String key) {
        List<String> values = new ArrayList<>();
        String block = jsonArray(json, key);
        if (block == null) {
            return values;
        }
        Matcher matcher = Pattern.compile("\"((?:\\\\.|[^\"\\\\])*)\"").matcher(block);
        while (matcher.find()) {
            values.add(unescapeJson(matcher.group(1)));
        }
        return values;
    }

    private static String jsonObject(String json, String key) {
        return jsonContainer(json, key, '{', '}');
    }

    private static String jsonArray(String json, String key) {
        return jsonContainer(json, key, '[', ']');
    }

    private static String jsonContainer(String json, String key, char openChar, char closeChar) {
        if (json == null) {
            return null;
        }
        Matcher keyMatcher = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:").matcher(json);
        if (!keyMatcher.find()) {
            return null;
        }
        int open = json.indexOf(openChar, keyMatcher.end());
        if (open < 0) {
            return null;
        }
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = open; i < json.length(); i++) {
            char c = json.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == openChar) {
                depth++;
            } else if (c == closeChar && --depth == 0) {
                return json.substring(open + 1, i);
            }
        }
        return null;
    }

    private static String unescapeJson(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c != '\\' || i + 1 >= value.length()) {
                out.append(c);
                continue;
            }
            char next = value.charAt(++i);
            out.append(switch (next) {
                case '"' -> '"';
                case '\\' -> '\\';
                case '/' -> '/';
                case 'b' -> '\b';
                case 'f' -> '\f';
                case 'n' -> '\n';
                case 'r' -> '\r';
                case 't' -> '\t';
                default -> next;
            });
        }
        return out.toString();
    }

    /* -------------------------------------------------------------- secrets */

    private Properties loadOrCreateSecrets() throws IOException {
        Path dir = dataRoot.resolve("secrets");
        Files.createDirectories(dir);
        Path file = dir.resolve(ENV_FILE);
        Properties props = new Properties();
        if (Files.isRegularFile(file)) {
            try (InputStream in = Files.newInputStream(file)) {
                props.load(in);
            }
            // PLAN-0650 A-2 gap: "created by us" is not the same as "protected". Every install
            // upgraded from a launcher older than BL-204 A② has this file already, and the ACEs it
            // inherited from %LOCALAPPDATA% would never be revisited — so the create-path hardening
            // would say nothing about the file this start is about to hand to the child.
            rehardenExistingSecrets(file, dir);
            // T3.1a: an install upgraded from the single-token layout has no directional
            // keys; an install from before task-2288 lacks the operator credential.
            // Generate only the missing keys, write back atomically, and leave the
            // retired service.token alone (it is never mapped into the new keys).
            if (ensureStackSecrets(props)) {
                persistSecretsUpdate(props, file);
            }
            return props;
        }
        SecureRandom random = new SecureRandom();
        props.setProperty("pg.bootstrap.password", randomToken(random, 32));
        props.setProperty("pg.migrator.password", randomToken(random, 32));
        props.setProperty("pg.cp.password", randomToken(random, 32));
        props.setProperty("pg.backup.password", randomToken(random, 32));
        props.setProperty("jwt.secret", randomToken(random, 48));
        props.setProperty("credentials.key", randomBase64(random, 32));
        props.setProperty("credentials.fingerprint.key", randomBase64(random, 32));
        props.setProperty("oauth.encryption.key", randomBase64(random, 32));
        setDistinctStackSecrets(props, random);
        // The CP seeds `admin@xihe.local` as the instance owner and assigns SUPER_ADMIN to it
        // (DataSeeder, enabled by XIHE_SEED_ADMIN=true in cpEnv — D-1818/task-205). Without this env the password would be a random
        // value that exists only as a hash — i.e. the instance owner could never log in and nobody
        // could configure an LLM provider. Pinning it to a generated, persisted secret is the
        // minimum viable onboarding for a per-user install; the human-readable copy is
        // %LOCALAPPDATA%\Xihe\instances\<id>\FIRST-RUN.txt (see writeFirstRunNote).
        // NameFormat forbids symbols: the generated username must remain valid when the
        // first-run page rewrites only the password and submits the prefilled username.
        String adminUsername = "admin" + randomToken(random, 6).toLowerCase(Locale.ROOT);
        String adminPassword = randomToken(random, 24);
        props.setProperty("admin.password", adminPassword);
        if (!persistSecrets(props, file)) {
            // Another launcher won the create race between the existence check and the move.
            Properties existing = new Properties();
            try (InputStream in = Files.newInputStream(file)) {
                existing.load(in);
            }
            // PLAN-0650 A-2 gap: the winner hardened *its* file before the ATOMIC_MOVE, so the
            // winner's own publish is fine — but losing the race does not mean the file was born
            // here: two launchers can start against an install that already has a legacy file, and
            // this branch then reads it first. Same rule as the existing-file branch: a file whose
            // owner-only DACL was never re-proven is not read.
            rehardenExistingSecrets(file, dir);
            if (ensureStackSecrets(existing)) {
                persistSecretsUpdate(existing, file);
            }
            return existing;
        }
        writeAdminCredentials(adminUsername, adminPassword);
        writeFirstRunNote(adminUsername, adminPassword);
        return props;
    }

    /**
     * T3.1a upgrade path: an existing install may lack directional tokens, and every
     * install created before the operator credential needs that key too. Generate only
     * the missing keys; the retired {@code service.token} is never copied into them.
     */
    private boolean ensureStackSecrets(Properties props) {
        SecureRandom random = new SecureRandom();
        boolean changed = false;
        for (String key : STACK_SECRET_KEYS) {
            String value = props.getProperty(key); // launcher-secret-read-ok: stack secret supplement check
            if (value == null || value.isBlank()) {
                props.setProperty(key, newDistinctStackSecret(props, random));
                changed = true;
            }
        }
        requireDistinctStackSecrets(props);
        return changed;
    }

    private void setDistinctStackSecrets(Properties props, SecureRandom random) {
        for (String key : STACK_SECRET_KEYS) {
            props.setProperty(key, newDistinctStackSecret(props, random));
        }
    }

    private String newDistinctStackSecret(Properties props, SecureRandom random) {
        String candidate;
        do {
            candidate = randomToken(random, 40);
        } while (isStackSecretInUse(props, candidate));
        return candidate;
    }

    private boolean isStackSecretInUse(Properties props, String candidate) {
        for (String key : STACK_SECRET_KEYS) {
            String value = props.getProperty(key); // launcher-secret-read-ok: duplicate check
            if (candidate.equals(value)) {
                return true;
            }
        }
        return false;
    }

    private void requireDistinctStackSecrets(Properties props) {
        Set<String> seen = new HashSet<>();
        for (String key : STACK_SECRET_KEYS) {
            String value = props.getProperty(key); // launcher-secret-read-ok: distinctness check
            if (value == null || value.isBlank()) {
                continue;
            }
            if (!seen.add(value)) {
                throw new LauncherException(
                        CODE_SECRETS_MISSING + ": stack secrets must be distinct",
                        "secrets\\launcher.properties 里 runtime/agent/operator token 重复；"
                                + "从备份恢复该文件，不要手工复制同一把钥匙",
                        true);
            }
        }
    }

    /**
     * PLAN-0650 A-2: write the secrets atomically, then hand them back with an owner-only DACL.
     *
     * <p>Why this matters beyond tidiness: the previous path streamed {@code props.store} straight
     * into the target, so a crash mid-write left a truncated file that the next start loaded as
     * "0 of 10 keys" — and (M0 probe) those missing keys then reached the child as the literal
     * string {@code null} rather than failing loudly. Atomicity plus a validated read are the two
     * halves of A-2/A-3.
     *
     * @return {@code true} when this call created the file, {@code false} when another process won
     */
    private boolean persistSecrets(Properties props, Path file) throws IOException {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.deleteIfExists(tmp);
        try (OutputStream out = Files.newOutputStream(tmp, StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE)) {
            props.store(out, "Xihe first-run secrets (generated once, never leaves this machine)");
            out.flush();
        }
        // BL-204 A② (2026-11-04): harden BEFORE the move, and treat failure as a refusal. The old
        // file (if any) is therefore still in place when hardening fails — no half-protected
        // secrets file is ever published. The parent directory is hardened for the same reason
        // (a world-writable directory can re-ACL the file) and also before the move, because the
        // tmp file lives in that same directory.
        try {
            hardenPermissions(tmp);
            hardenPermissions(file.getParent());
        } catch (LauncherException failure) {
            Files.deleteIfExists(tmp);
            throw failure;
        }
        if (Files.exists(file)) {
            Files.deleteIfExists(tmp);
            log("secrets: another launcher created " + file + " concurrently; reusing it");
            return false;
        }
        Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE);
        // The ACL travels with the file object across ATOMIC_MOVE; re-asserting it here would be a
        // second opinion on a state we just proved. Verify instead (read-only, no re-set): if the
        // read-back is wrong something external changed the file between move and check, and that
        // must be loud.
        verifyHardened(file);
        log("secrets: wrote " + file + " (" + props.size() + " keys, atomic move, owner-only ACL)");
        return true;
    }

    /**
     * T3.1a supplement write: same hardening order as {@link #persistSecrets}, but the move
     * replaces the existing file so an upgraded install gains the three missing keys.
     */
    private void persistSecretsUpdate(Properties props, Path file) throws IOException {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.deleteIfExists(tmp);
        try (OutputStream out = Files.newOutputStream(tmp, StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE)) {
            props.store(out, "Xihe secrets (directional tokens supplemented, never leaves this machine)");
            out.flush();
        }
        try {
            hardenPermissions(tmp);
            hardenPermissions(file.getParent());
        } catch (LauncherException failure) {
            Files.deleteIfExists(tmp);
            throw failure;
        }
        try {
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
        verifyHardened(file);
        log("secrets: supplemented " + file + " (" + props.size()
                + " keys, atomic replace, owner-only ACL)");
    }

    /**
     * PLAN-0650 A-2 gap (2026-11-06): re-assert the owner-only DACL when an <b>existing</b>
     * secrets file is loaded, not only when one is created.
     *
     * <p>Why the create path alone is not enough: a file written before BL-204 A②, or carried over
     * by an in-place upgrade, keeps the ACEs it inherited from {@code %LOCALAPPDATA%} (SYSTEM,
     * BUILTIN\Administrators, the current user) for as long as nobody touches it again, and the
     * readiness/create-time verification never sees it. Re-asserting on every load is idempotent
     * for an already-hardened file and closes that upgrade path without a migration step; the
     * parent directory is included because a writable directory can re-ACL the file it holds.
     *
     * <p>Failure is a refusal, not a warning: if the DACL cannot be re-proven, the previous ACL is
     * restored and {@link #CODE_SECRETS_ACL} is thrown (exit 4), exactly as on the create path —
     * secrets the launcher cannot prove owner-only must not be read.
     */
    private void rehardenExistingSecrets(Path file, Path dir) {
        hardenPermissions(file);
        hardenPermissions(dir);
        verifyHardened(file);
        log("security: acl existing " + file.getFileName() + " re-asserted on load");
    }

    /**
     * PLAN-0650 A-2 (user ruling Q-1, 2026-11-03) + BL-204 A② (2026-11-04): DACL = file owner +
     * SYSTEM, inherited ACEs dropped. {@code AclFileAttributeView} rather than icacls: Windows has
     * no POSIX mode, and an in-process ACL write has no shell-quoting or locale trap. On a
     * non-Windows filesystem the same intent is expressed as POSIX mode {@code 600}.
     *
     * <p><b>Failure is a refusal, not a warning.</b> The old behaviour logged
     * {@code WARN: could not harden the DACL …} and continued, which is indistinguishable from
     * success for every consumer of the installer — the whole point of the gate is that a secrets
     * file the launcher cannot prove owner-only must not be used. The previous ACL is restored
     * first (a broken DACL must never lock the user out of their own secrets) and then
     * {@link #CODE_SECRETS_ACL} is thrown; {@code persistSecrets} deletes the tmp file and leaves
     * any pre-existing secrets file untouched.
     */
    private void hardenPermissions(Path target) {
        AclFileAttributeView acl = Files.getFileAttributeView(target, AclFileAttributeView.class);
        if (acl != null) {
            hardenAcl(acl, target);
            return;
        }
        PosixFileAttributeView posix = Files.getFileAttributeView(target, PosixFileAttributeView.class);
        if (posix != null) {
            hardenPosix(posix, target);
            return;
        }
        throw new LauncherException(CODE_SECRETS_ACL + ": " + target
                + " 既没有 ACL 视图也没有 POSIX 权限视图，无法收紧到仅当前用户",
                "把 secrets 目录放到 NTFS（Windows）或 ext4/xfs（Linux）；不要用 FAT/网络盘", true);
    }

    private void hardenAcl(AclFileAttributeView view, Path target) {
        List<AclEntry> hardened = new ArrayList<>();
        try {
            hardened.add(fullControl(view.getOwner()));
            UserPrincipal system = lookupSystemPrincipal(target);
            if (system != null) {
                hardened.add(fullControl(system));
            }
            view.setAcl(hardened);
            List<AclEntry> readBack = view.getAcl();
            if (readBack.size() < hardened.size()) {
                throw new IOException("ACL read-back has " + readBack.size() + " of "
                        + hardened.size() + " entries");
            }
            log("security: acl " + target.getFileName() + " entries=" + readBack.size()
                    + " (owner+SYSTEM, inherited dropped)");
        } catch (IOException | RuntimeException failure) {
            restoreAcl(view, target);
            throw new LauncherException(CODE_SECRETS_ACL + ": 无法收紧 DACL " + target
                    + "（" + failure.getMessage() + "）",
                    "检查该文件是否被占用/被组策略锁定；secrets 不能被证明为仅当前用户可读就不启动", true);
        }
    }

    private void hardenPosix(PosixFileAttributeView view, Path target) {
        Set<PosixFilePermission> ownerOnly = EnumSet.of(
                PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
        try {
            view.setPermissions(ownerOnly);
            Set<PosixFilePermission> readBack = view.readAttributes().permissions();
            if (!readBack.equals(ownerOnly)) {
                throw new IOException("POSIX read-back is " + readBack);
            }
            log("security: posix " + target.getFileName() + " mode=600");
        } catch (IOException | RuntimeException failure) {
            throw new LauncherException(CODE_SECRETS_ACL + ": 无法收紧 POSIX 权限 " + target
                    + "（" + failure.getMessage() + "）",
                    "chmod 600 失败通常意味着文件系统不支持 POSIX 权限或文件被占用", true);
        }
    }

    /** Read-only re-check after the atomic move; never re-sets, only refuses. */
    private void verifyHardened(Path target) {
        try {
            AclFileAttributeView acl = Files.getFileAttributeView(target, AclFileAttributeView.class);
            if (acl != null) {
                if (acl.getAcl().isEmpty()) {
                    throw new IOException("ACL read-back is empty");
                }
                return;
            }
            PosixFileAttributeView posix = Files.getFileAttributeView(target, PosixFileAttributeView.class);
            if (posix != null
                    && !posix.readAttributes().permissions().equals(EnumSet.of(
                            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))) {
                throw new IOException("POSIX mode changed after the move: "
                        + posix.readAttributes().permissions());
            }
        } catch (IOException | RuntimeException failure) {
            throw new LauncherException(CODE_SECRETS_ACL + ": secrets 文件写好后权限校验失败 "
                    + target + "（" + failure.getMessage() + "）",
                    "文件在 move 之后被外部改动（同步盘/杀软）；改用本地非同步目录", true);
        }
    }

    private void restoreAcl(AclFileAttributeView view, Path target) {
        try {
            List<AclEntry> current = view.getAcl();
            view.setAcl(current);
            log("WARN: ACL for " + target.getFileName()
                    + " left as read back (" + current.size() + " entries); verify with icacls");
        } catch (IOException | RuntimeException rollbackFailure) {
            log("ERROR: ACL rollback failed for " + target + ": " + rollbackFailure);
        }
    }

    private UserPrincipal lookupSystemPrincipal(Path target) {
        try {
            return target.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName("SYSTEM");
        } catch (IOException | RuntimeException failure) {
            log("WARN: SYSTEM principal lookup failed for " + target + " (" + failure.getMessage()
                    + "); hardening to the owner only");
            return null;
        }
    }

    private static AclEntry fullControl(UserPrincipal principal) {
        return AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(principal)
                .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                .build();
    }

    /* --------------------------------------------------- PLAN-0650 A-3: fail-closed secrets */

    private void requireExistingSecrets() throws IOException {
        if (secrets != null) {
            return;
        }
        Path file = dataRoot.resolve("secrets").resolve(ENV_FILE);
        if (!Files.isRegularFile(file)) {
            throw new LauncherException(CODE_SECRETS_MISSING + ": 实例缺少 secrets\\" + ENV_FILE,
                    "full backup/restore 需要现有的 PostgreSQL 凭据；backup-v1 不保存 secrets，"
                            + "请从实例安全备份恢复该文件");
        }
        secrets = loadOrCreateSecrets();
        requireAllSecrets(secrets);
    }

    /**
     * The only sanctioned reader of {@code launcher.properties}.
     *
     * <p>Every secret must come through here: a missing key has to be a named refusal (exit 4)
     * instead of a {@code null} that the child receives as the literal 4-character string
     * {@code null} (PLAN-0650 M0 probe). Each read carries the literal marker
     * {@code launcher-secret-read-ok:} in its comment, so
     * {@code packages/pkg/launcher-security.test.mjs} can prove no bare read slipped back in.
     */
    private static String requireSecret(Properties props, String key) {
        String value = props.getProperty(key); // launcher-secret-read-ok: the sanctioned reader
        if (value == null || value.isBlank()) {
            throw new LauncherException(CODE_SECRETS_MISSING + ": launcher.properties 缺键 `" + key + "`",
                    "secrets 文件被截断或手工改坏了。从备份恢复 secrets\\launcher.properties；"
                            + "不会自动重建密钥（重建会让既有密文不可读）", true);
        }
        return value;
    }

    /** Pre-flight sweep: report every missing key in one refusal instead of one start per key. */
    private void requireAllSecrets(Properties props) {
        List<String> missing = new ArrayList<>();
        for (String key : REQUIRED_SECRET_KEYS) {
            String value = props.getProperty(key); // launcher-secret-read-ok: pre-flight sweep
            if (value == null || value.isBlank()) {
                missing.add(key);
            }
        }
        if (!missing.isEmpty()) {
            throw new LauncherException(CODE_SECRETS_MISSING + ": launcher.properties 缺 "
                    + missing.size() + " 个键 [" + String.join(", ", missing) + "]",
                    "secrets 文件被截断或手工改坏了：从备份恢复 " + dataRoot.resolve("secrets").resolve(ENV_FILE)
                            + "；不会自动重建密钥（重建会让既有凭据密文永久不可读）", true);
        }
    }

    /* ------------------------------------------------- PLAN-0650 A-1: prove it, don't assume */

    /**
     * Build the five CP security envs from the secrets and the three {@code ALLOW_DEV_KEY=false}
     * switches. The {@code keys=5/5} attestation counts exactly what the CP validator will see,
     * so the positive evidence and the negative gate are computed from one source.
     *
     * <p>Two inherited rationales are preserved here on purpose: the Runtime decrypts
     * credential/OAuth payloads with the <b>same</b> keys and its own prod validator refuses a
     * blank one (measured before PLAN-0632: runtime exit 1 "Insecure default configuration
     * rejected in prod mode" when only the CP received them); and PLAN-0553 retired the
     * provider-credentials domain while both validators still require a real key in prod, so
     * reusing the credentials key keeps the legacy knob unable to fall back to a public constant.
     */
    private Map<String, String> securityEnv(Properties props) {
        Map<String, String> env = new LinkedHashMap<>();
        List<String> missing = new ArrayList<>();
        for (Map.Entry<String, String> entry : SECURITY_ENV_SOURCES.entrySet()) {
            String value = props.getProperty(entry.getValue()); // launcher-secret-read-ok: attestation source
            if (value == null || value.isBlank()) {
                missing.add(entry.getKey() + "<-" + entry.getValue());
            } else {
                env.put(entry.getKey(), value);
            }
        }
        if (!missing.isEmpty()) {
            throw new LauncherException(CODE_SECRETS_MISSING + ": CP 安全 env 无法组装（缺 "
                    + String.join(", ", missing) + "）",
                    "launcher.properties 缺键；不会自动重建密钥", true);
        }
        env.put("XIHE_CP_CREDENTIALS_ALLOW_DEV_KEY", "false");
        env.put("XIHE_CP_PROVIDER_CREDENTIALS_ALLOW_DEV_KEY", "false");
        env.put("XIHE_CP_OAUTH_ALLOW_DEV_KEY", "false");
        return env;
    }

    /**
     * PLAN-0650 A-1 positive evidence: one greppable line saying what the launcher is about to
     * hand the CP. This is the <b>intent</b>; the negative gate below is the <b>proof</b>, because
     * only the CP's own log can say which mode it actually booted in.
     */
    private void attestSecurity(String envName, Map<String, String> securityEnv) {
        int required = SECURITY_ENV_SOURCES.size();
        int present = 0;
        for (String key : SECURITY_ENV_SOURCES.keySet()) {
            String value = securityEnv.get(key);
            if (value != null && !value.isBlank()) {
                present++;
            }
        }
        boolean allowDevKeys = devKeyFallbackEnabled(securityEnv);
        log("security: env=" + envName + " keys=" + present + "/" + required
                + " allowDevKeys=" + allowDevKeys);
        if (present < required || allowDevKeys) {
            throw new LauncherException(CODE_SECURITY_DEFAULTS + ": security 前置条件不满足 (keys="
                    + present + "/" + required + ", allowDevKeys=" + allowDevKeys + ")",
                    "密钥未送达时 CP 会在非 prod 模式接受工厂默认值并照常启动；先修 launcher.properties", true);
        }
    }

    private static boolean devKeyFallbackEnabled(Map<String, String> env) {
        for (String key : List.of("XIHE_CP_CREDENTIALS_ALLOW_DEV_KEY",
                "XIHE_CP_PROVIDER_CREDENTIALS_ALLOW_DEV_KEY", "XIHE_CP_OAUTH_ALLOW_DEV_KEY")) {
            if ("true".equalsIgnoreCase(env.get(key))) {
                return true;
            }
        }
        return false;
    }

    /**
     * PLAN-0650 A-1 negative gate: scan the CP's own logs for the two security signatures.
     *
     * <p>Runs on <b>every</b> cp outcome (ready / process-exited / timeout), because the dangerous
     * case is the one that reaches health 200: a CP booted with {@code XIHE_ENV != prod} accepts
     * factory defaults, logs a WARN and looks perfectly healthy. Waiting for the child to exit
     * (the old behaviour) can therefore never prove anything.
     *
     * <p>Both streams are scanned on purpose: which stream logback's console appender writes to is
     * the CP's business, not the launcher's, so betting on one stream would bet on an
     * implementation detail.
     */
    private String scanCpSecurityLogs() {
        for (Path candidate : List.of(logsDir.resolve("cp.out.log"), logsDir.resolve("cp.err.log"))) {
            String violation = scanLogFile(candidate);
            if (violation != null) {
                return violation;
            }
        }
        return null;
    }

    /** @return a one-line finding, or {@code null} when the file is absent/clean */
    private String scanLogFile(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return null;
        }
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            // BL-204 A①: iterate the explicit table, not a keyword. The finding names which
            // signature matched and the CP file:line that emits it, so a refusal in launcher.log is
            // attributable without re-reading the CP source.
            for (SecurityLogSignature candidate : SECURITY_LOG_SIGNATURES) {
                int at = text.indexOf(candidate.signature());
                if (at >= 0) {
                    return file.getFileName() + ": [" + candidate.describe() + "] " + excerpt(text, at);
                }
            }
            return null;
        } catch (IOException unreadable) {
            log("WARN: cannot read " + file + " for the security scan: " + unreadable.getMessage());
            return null;
        }
    }

    private static String excerpt(String text, int at) {
        int from = Math.max(0, at - 60);
        int to = Math.min(text.length(), at + 200);
        return text.substring(from, to).replaceAll("\\R", " ").trim();
    }

    /**
     * PLAN-0650: stack-free proof of the security preconditions — creates/validates the secrets,
     * emits the same attestation line the real start emits, and optionally runs the log gate over
     * a supplied file ({@code --scan-log}). It spawns nothing and binds no port, so it is safe in
     * CI and inside a fixture install directory.
     */
    private int selfCheck() throws IOException {
        Files.createDirectories(dataRoot);
        this.secrets = loadOrCreateSecrets();
        requireAllSecrets(secrets);
        Map<String, String> securityEnv = securityEnv(secrets);
        attestSecurity(SECURITY_ENV_CP, securityEnv);
        if (args.scanLog != null) {
            String violation = scanLogFile(args.scanLog);
            if (violation != null) {
                throw new LauncherException(
                        CODE_SECURITY_DEFAULTS + ": 日志命中安全默认签名 → " + violation,
                        "CP 以非 prod 模式接受了工厂默认密钥；检查传给 CP 的 XIHE_ENV 与 5 个密钥", true);
            }
            log("self-check: scan-log clean " + args.scanLog);
        }
        System.out.println("[launcher] self-check OK");
        return 0;
    }

    private Map<String, Integer> tryReadPorts(Path file) {
        try {
            return readPorts(file);
        } catch (IOException | RuntimeException unavailable) {
            log("self-check: ports.json 不可用（" + unavailable.getMessage() + "）；端口相关检查跳过");
            return null;
        }
    }

    /** One-time human-readable bootstrap note. Contains a local-only credential by design. */
    private void writeFirstRunNote(String adminUsername, String adminPassword) {
        Path note = dataRoot.resolve("FIRST-RUN.txt");
        if (Files.exists(note)) {
            return;
        }
        String cpPort = ports == null ? "<ports.json 缺失>" : String.valueOf(ports.get("cp"));
        String text = String.join(System.lineSeparator(),
                "XH 首次启动说明（本文件由启动器生成，可随时删除）",
                "==================================================",
                "",
                "浏览器地址: http://127.0.0.1:" + cpPort + "/",
                "",
                "初始管理员账号（安装时随机生成，仅本机有效）:",
                "  email:    admin@xihe.local",
                "  username: " + adminUsername,
                "  password: " + adminPassword,
                "",
                "用法:",
                "  1) 双击桌面 / 开始菜单的「启动 XH」，等浏览器自动打开；",
                "  2) 用上面的管理员账号登录；",
                "  3) 首启页会再次显示这组凭据；登录后按向导配置模型 API Key 即可。",
                "     默认工作区由首启内容自动创建，无需手工新建；本版本没有内置模型额度。",
                "",
                "这个密码保存在，也可在 " + dataRoot.resolve("secrets").resolve(ENV_FILE) + " 里查看 admin.password。",
                "注意: 本版本没有「忘记密码」重置入口；丢了密码只能停止 XH 后删除 " + dataRoot.resolve("data")
                        + " 重新初始化（会丢数据）。",
                "",
                "排查: 本实例 logs\\launcher.log（每次启动的五个阶段与探针），"
                        + "以及同一目录下的 cp/agent/runtime/pg 日志。",
                "");
        try {
            Files.writeString(note, text, StandardCharsets.UTF_8);
            hardenPermissions(note);
            log("first-run: wrote " + note + " (initial admin credentials + startup notes)");
        } catch (IOException error) {
            log("WARN: could not write FIRST-RUN.txt: " + error.getMessage());
        }
    }

    /**
     * The machine-readable delivery face consumed by developers and agents. It lives beside the
     * secrets file and inherits the same owner-only directory. The CP reads the username from this
     * file when seeding the packaged admin; the file is not a second account store.
     */
    private void writeAdminCredentials(String username, String password) throws IOException {
        Path file = dataRoot.resolve("secrets").resolve(ADMIN_CREDENTIALS_FILE);
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.deleteIfExists(tmp);
        String cpPort = ports == null ? "<ports.json missing>" : String.valueOf(ports.get("cp"));
        String json = String.join(System.lineSeparator(),
                "{",
                "  \"version\": 1,",
                "  \"email\": \"admin@xihe.local\",",
                "  \"username\": \"" + username + "\",",
                "  \"password\": \"" + password + "\",",
                "  \"loginUrl\": \"http://127.0.0.1:" + cpPort + "/\",",
                "  \"generatedAt\": \"" + Instant.now() + "\"",
                "}",
                "");
        try (OutputStream out = Files.newOutputStream(tmp, StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE)) {
            out.write(json.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
        try {
            hardenPermissions(tmp);
            hardenPermissions(file.getParent());
        } catch (LauncherException failure) {
            Files.deleteIfExists(tmp);
            throw failure;
        }
        Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE);
        verifyHardened(file);
        log("first-run: wrote " + file + " (machine-readable admin credential, owner-only ACL)");
    }

    /**
     * The launcher owns creation of the pending marker; the CP owns acknowledgement after the user
     * has seen the credential. A separate marker is used so the credential file remains available
     * to development tools after the first-run page is dismissed.
     */
    private void ensureFirstRunPendingMarker() throws IOException {
        Path dir = dataRoot.resolve("secrets");
        Path credentials = dir.resolve(ADMIN_CREDENTIALS_FILE);
        Path pending = dir.resolve(FIRST_RUN_PENDING_FILE);
        Path acknowledged = dir.resolve(FIRST_RUN_ACKNOWLEDGED_FILE);
        if (!Files.isRegularFile(credentials) || Files.exists(acknowledged) || Files.exists(pending)) {
            return;
        }
        Files.writeString(pending, "pending\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        hardenPermissions(pending);
        verifyHardened(pending);
    }

    private static String randomToken(SecureRandom random, int length) {
        String alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
        StringBuilder builder = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            builder.append(alphabet.charAt(random.nextInt(alphabet.length())));
        }
        return builder.toString();
    }

    private static String randomBase64(SecureRandom random, int bytes) {
        byte[] buffer = new byte[bytes];
        random.nextBytes(buffer);
        return Base64.getEncoder().encodeToString(buffer);
    }

    /* --------------------------------------------------------------- first run */

    /**
     * Extract the PostgreSQL payload on first run.
     *
     * <p>The payload ships as the zonky `.txz`, share-trimmed at packaging time (PLAN-0632 裁剪③,
     * explicit keep/remove rules in build-installer.mjs PG_SHARE_TRIM; ~19 MiB -> ~75 MiB, 1.4 s
     * measured on the untrimmed payload, PLAN-0632 T2) because Windows ships bsdtar and it
     * extracts `.txz` natively (`tar.exe -xJf`). Payload extraction is idempotent: an existing
     * `pgsql/bin/postgres.exe` wins.
     */
    private void ensurePostgresPayload() throws IOException, InterruptedException {
        Path pgsqlDir = pgPayloadDir();
        boolean cached = activePgPayload != null;
        Path postgres = pgsqlDir.resolve("bin").resolve("postgres.exe");
        if (Files.isRegularFile(postgres)) {
            if (cached) {
                ensurePostgresClientTools(pgsqlDir);
                return;
            }
            if ("candidate".equals(instance.purpose)) {
                verifyPgvectorPayload(pgsqlDir);
            } else {
                installPgvector(pgsqlDir);
            }
            ensurePostgresClientTools(pgsqlDir);
            activePgPayload = pgsqlDir;
            return;
        }
        if ("candidate".equals(instance.purpose)) {
            throw new LauncherException("candidate 实例不能初始化共享 PostgreSQL payload：" + pgsqlDir,
                    "先用 production/test 实例完成 payload 解压，或用安装器预置只读 payload");
        }
        Path archive = payloadDir.resolve("pgsql.txz");
        if (!Files.isRegularFile(archive)) {
            throw new LauncherException("缺 PostgreSQL 载荷：既没有 " + postgres + "，也没有 " + archive,
                    "安装包不完整（payload/pgsql.txz 缺失），重新安装");
        }
        log("first-run: extracting " + archive.getFileName() + " (" + Files.size(archive) / (1024 * 1024)
                + " MiB -> ~75 MiB share-trimmed, PLAN-0632③)");
        Files.createDirectories(pgsqlDir);
        int code = runProcess(List.of("tar.exe", "-xJf", archive.toString(), "-C", pgsqlDir.toString()),
                pgsqlDir, "tar").exitCode;
        if (code != 0 || !Files.isRegularFile(postgres)) {
            throw new LauncherException("PostgreSQL 载荷解压失败（tar exit=" + code + "）",
                    "磁盘空间不足或安装目录被占用；确认 " + payloadDir + " 可写后重试");
        }
        activePgPayload = pgsqlDir;
        installPgvector(pgsqlDir);
        ensurePostgresClientTools(pgsqlDir);
    }

    private void ensurePostgresClientTools(Path pgsqlDir) throws IOException, InterruptedException {
        Path dump = pgsqlDir.resolve("bin").resolve("pg_dump.exe");
        Path restore = pgsqlDir.resolve("bin").resolve("pg_restore.exe");
        if (Files.isRegularFile(dump) && Files.isRegularFile(restore)) {
            return;
        }
        if ("candidate".equals(instance.purpose)) {
            throw new LauncherException("candidate 的 PostgreSQL payload 缺少 pg_dump/pg_restore：" + pgsqlDir,
                    "由 manager 修复共享只读 payload；candidate 不直接改写共享版本");
        }
        Path archive = payloadDir.resolve("pgsql.txz");
        if (!Files.isRegularFile(archive)) {
            throw new LauncherException("PostgreSQL payload 缺少备份工具，且找不到 " + archive,
                    "重新安装包含 pg_dump/pg_restore 的版本");
        }
        ProcessResult result = runProcess(List.of(
                "tar.exe", "-xJf", archive.toString(), "-C", pgsqlDir.toString(),
                "bin/pg_dump.exe", "bin/pg_restore.exe"), pgsqlDir, "tar pg-client");
        if (result.exitCode != 0 || !Files.isRegularFile(dump) || !Files.isRegularFile(restore)) {
            throw new LauncherException("PostgreSQL 备份工具补齐失败（tar exit="
                    + result.exitCode + "）：" + tail(result.output),
                    "确认 payload/pgsql.txz 包含 pg_dump/pg_restore，或重新安装");
        }
        log("first-run: restored pg_dump/pg_restore into existing PostgreSQL payload");
    }

    /**
     * Install the pgvector files into the extracted PostgreSQL tree.
     *
     * <p>The zonky payload is a server-only rebuild of PostgreSQL and carries no third-party
     * extensions (PLAN-0632 D32-13: 0 matches for `vector` among 1552 entries), while CP's Flyway
     * V1 starts with `CREATE EXTENSION IF NOT EXISTS vector`. The installer therefore ships the
     * pgvector artifacts built against exactly this PostgreSQL version (D32-18: 317.6 KB, ABI
     * verified) and copies them in here — after extraction, because shipping the extracted 104 MiB
     * tree would defeat the `.txz` (already-xz, r=1.0) packaging choice.
     */
    private void installPgvector(Path pgsqlDir) throws IOException {
        Path source = payloadDir.resolve("pgvector");
        if (!Files.isDirectory(source)) {
            throw new LauncherException("缺 pgvector 载荷：" + source,
                    "安装包不完整（payload/pgvector 缺失）；缺它 CP 的 V1 迁移会报 extension \"vector\" is not available");
        }
        copyIfDifferent(source.resolve("lib").resolve("vector.dll"), pgsqlDir.resolve("lib").resolve("vector.dll"));
        Path share = pgsqlDir.resolve("share").resolve("extension");
        Files.createDirectories(share);
        copyIfDifferent(source.resolve("share").resolve("extension").resolve("vector.control"),
                share.resolve("vector.control"));
        copyIfDifferent(source.resolve("share").resolve("extension").resolve("vector--0.8.7.sql"),
                share.resolve("vector--0.8.7.sql"));
        copyIfDifferent(source.resolve("LICENSE-pgvector.txt"), pgsqlDir.resolve("LICENSE-pgvector.txt"));
    }

    private void verifyPgvectorPayload(Path pgsqlDir) throws IOException {
        Path source = payloadDir.resolve("pgvector");
        Map<Path, Path> required = Map.of(
                source.resolve("lib").resolve("vector.dll"), pgsqlDir.resolve("lib").resolve("vector.dll"),
                source.resolve("share").resolve("extension").resolve("vector.control"),
                pgsqlDir.resolve("share").resolve("extension").resolve("vector.control"),
                source.resolve("share").resolve("extension").resolve("vector--0.8.7.sql"),
                pgsqlDir.resolve("share").resolve("extension").resolve("vector--0.8.7.sql"));
        for (Map.Entry<Path, Path> entry : required.entrySet()) {
            if (!Files.isRegularFile(entry.getKey())
                    || !Files.isRegularFile(entry.getValue())
                    || Files.size(entry.getKey()) != Files.size(entry.getValue())) {
                throw new LauncherException("candidate 实例不能修复共享 PG payload：" + entry.getValue(),
                        "共享 payload 未安装完整；先用安装器或 production/test 实例预置");
            }
        }
    }

    private void copyIfDifferent(Path from, Path to) throws IOException {
        if (!Files.isRegularFile(from)) {
            throw new LauncherException("载荷文件缺失：" + from, "安装包不完整，重新安装");
        }
        Files.createDirectories(to.getParent());
        if (Files.isRegularFile(to) && Files.size(to) == Files.size(from)) {
            return;
        }
        Files.copy(from, to, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        log("payload: installed " + to.getFileName());
    }

    /**
     * Create the cluster on first run — and only the cluster.
     *
     * <p>Role, database and `CREATE EXTENSION vector` are deliberately **not** done here: they are
     * done by {@link #bootstrapDatabase()} over a real JDBC/TCP connection once PostgreSQL is
     * listening. The reasons are measured (PLAN-0632 D32-13/15):
     * <ul>
     *   <li>the zonky payload has no psql/createdb/pg_isready, so the only SQL client on a clean
     *       machine is the JDBC driver the installer already ships;</li>
     *   <li>`postgres --single` exits 0 even when the SQL failed (D32-13), so an exit code (or a
     *       "file exists" check) is not evidence; every bootstrap step must end with a SELECT that
     *       returns a row;</li>
     *   <li>host auth is scram-sha-256 with a generated password (D32-12) and only loopback is
     *       bound. `--auth-local=trust` lets the single-user initdb path run without a password.</li>
     * </ul>
     *
     * <p>Idempotent: an existing `data/pg/PG_VERSION` is left untouched (the second start prints
     * "existing cluster" and does no initdb work).
     */
    private void ensurePostgresCluster() throws IOException, InterruptedException {
        Path pgData = dataDir.resolve("pg");
        Files.createDirectories(pgData);
        Path binDir = pgPayloadDir().resolve("bin");
        Path initdb = binDir.resolve("initdb.exe");
        Path postgres = binDir.resolve("postgres.exe");
        if (!Files.isRegularFile(initdb) || !Files.isRegularFile(postgres)) {
            throw new LauncherException("PostgreSQL 载荷不完整（缺 initdb.exe/postgres.exe）：" + binDir,
                    "重新安装或检查杀软是否隔离了 payload/pgsql");
        }
        if (Files.isRegularFile(pgData.resolve("PG_VERSION"))) {
            String version = Files.readString(pgData.resolve("PG_VERSION"), StandardCharsets.UTF_8).trim();
            log("first-run: SKIP initdb — existing cluster " + pgData + " (PG_VERSION=" + version
                    + "); role/database/extension will be re-verified over JDBC");
            return;
        }
        log("first-run: initdb " + pgData + " (measured 1.71 s, PLAN-0632 T1)");
        Path passwordFile = dataRoot.resolve("secrets").resolve("pg-password.initdb");
        Files.writeString(passwordFile, requireSecret(secrets, "pg.bootstrap.password"),
                StandardCharsets.UTF_8);
        ProcessResult init = runProcess(List.of(
                initdb.toString(),
                "-D", pgData.toString(),
                "-U", "xihe_bootstrap",
                "--auth-local=trust",
                "--auth-host=scram-sha-256",
                "--pwfile=" + passwordFile,
                "--encoding=UTF8",
                "--locale=C"), binDir, "initdb");
        Files.deleteIfExists(passwordFile);
        if (init.exitCode != 0 || !Files.isRegularFile(pgData.resolve("PG_VERSION"))) {
            throw new LauncherException("initdb 失败（exit=" + init.exitCode + "）：" + tail(init.output),
                    "看 logs/launcher.log 的 initdb 输出；常见原因是 data/pg 不可写或磁盘空间不足");
        }
        log("first-run: initdb OK — data cluster at " + pgData);
    }

    /**
     * Create/verify role, database and the `vector` extension over a real TCP connection.
     *
     * <p>Runs on every start (a few catalog SELECTs, idempotent by construction) so a half-broken
     * cluster is caught at startup instead of surfacing as a Flyway error inside the CP. Each step
     * is proved by a query inside {@code DbBootstrap}; its exit code is only a summary. The
     * three role passwords travel through dedicated environment variables, never argv.
     */
    private void bootstrapDatabase() throws IOException, InterruptedException {
        Path dir = appPayloadDir().resolve("bootstrap");
        Path bootstrapJar = dir.resolve("db-bootstrap.jar");
        Path driverJar = dir.resolve("postgresql.jar");
        Path java = appPayloadDir().resolve("jre").resolve("bin").resolve("java.exe");
        for (Path required : List.of(bootstrapJar, driverJar, java)) {
            if (!Files.isRegularFile(required)) {
                throw new LauncherException("数据库引导载荷缺失：" + required,
                        "安装包不完整（payload/bootstrap 或 payload/jre 缺失），重新安装");
            }
        }
        String classpath = bootstrapJar + ";" + driverJar;
        ProcessResult result = runProcess(
                List.of(java.toString(), "-cp", classpath, "DbBootstrap",
                        "--host", "127.0.0.1",
                        "--port", String.valueOf(ports.get("pg")),
                        "--bootstrap-user", "xihe_bootstrap",
                        "--database", instance.databaseName),
                dir,
                "db-bootstrap",
                Map.of(
                        "XIHE_BOOTSTRAP_PG_PASSWORD", requireSecret(secrets, "pg.bootstrap.password"),
                        "XIHE_MIGRATOR_PG_PASSWORD", requireSecret(secrets, "pg.migrator.password"),
                        "XIHE_CP_APP_PG_PASSWORD", requireSecret(secrets, "pg.cp.password"),
                        "XIHE_BACKUP_PG_PASSWORD", requireSecret(secrets, "pg.backup.password")));
        appendLog(indent(result.output));
        if (result.exitCode != 0) {
            throw new LauncherException("数据库引导失败（exit=" + result.exitCode + "）：" + tail(result.output),
                    "看 logs/launcher.log 的 db-bootstrap 输出：缺 vector.control 说明 pgvector 载荷没装进 pgsql/share/extension");
        }
        for (String line : result.output.split("\\R")) {
            if (!line.isBlank()) {
                log("db-bootstrap: " + line.trim());
            }
        }
        log("step=pg bootstrap verified over TCP+SELECT (bootstrap/migrator/app roles, database, extensions)");
    }

    /* --------------------------------------------------------------- services */

    private Map<String, ServiceSpec> services() {
        Map<String, ServiceSpec> services = new LinkedHashMap<>();
        Path pgData = dataDir.resolve("pg");
        Path blobs = instance.path("blobs", dataDir.resolve("blobs"));
        Path workspaces = instance.path("workspaces", dataDir.resolve("workspaces"));
        Path runtimeState = instance.path("runtimeState", dataDir.resolve("runtime-state"));
        Path mcpPackages = instance.path("mcpPackages", dataDir.resolve("mcp-packages"));
        Path mxcRoot = instance.path("mxcRoot", dataDir.resolve("mxc"));
        Path nodeRoot = instance.path("nodeRoot", dataDir.resolve("node"));
        Path plugins = instance.path("plugins", dataDir.resolve("plugins"));
        Path jre = appPayloadDir().resolve("jre").resolve("bin").resolve("java.exe");
        int pgPort = ports.get("pg");
        int cpPort = ports.get("cp");
        int agentPort = ports.get("agent");
        int runtimePort = ports.get("runtime");
        String runtimeInboundToken = requireSecret(secrets, "runtime.inbound.token");
        String runtimeServiceToken = requireSecret(secrets, "runtime.service.token");
        String agentServiceToken = requireSecret(secrets, "agent.service.token");
        String operatorToken = requireSecret(secrets, OPERATOR_SECRET_KEY);
        String cpUrl = "http://127.0.0.1:" + cpPort;

        Map<String, String> common = new LinkedHashMap<>();
        common.put("XIHE_ENV", SECURITY_ENV_CP);
        common.put("XIHE_LOAD_DOTENV", "0");
        common.put("XIHE_INSTANCE_ID", instance.id);
        common.put("XIHE_INSTANCE_PURPOSE", instance.purpose);
        common.put("XIHE_STACK_ID", instance.stackId);
        common.put("XIHE_SANDBOX_STACK_ID", instance.stackId);
        common.put("XIHE_SANDBOX_CONTAINER_PREFIX", sandboxContainerPrefix(instance.stackId));
        common.put("XIHE_DATA_DIR", dataDir.toString());
        common.put("XIHE_APP_VERSION", instance.appVersion);
        common.put("XIHE_GIT_COMMIT", instance.gitCommit);
        common.put("XIHE_PG_VERSION", instance.pgVersion);
        common.put("XIHE_NODE_VERSION", instance.nodeVersion);
        common.put("XIHE_MXC_VERSION", instance.mxcVersion);
        common.put("XIHE_DB_SCHEMA_VERSION", instance.dbSchemaVersion);
        common.put("XIHE_LOG_DIR", logsDir.toString());
        common.put("XIHE_CP_URL", cpUrl);
        common.put("XIHE_CP_BASE_URL", cpUrl);
        // task-2095: packaged instances own their browser trust boundary. The UI is served by the
        // CP on this same origin, so an explicit own-origin grant is enough for normal browser
        // use; another instance's origin (or an arbitrary localhost port) receives no grant.
        String corsOrigin = ownOrigin(cpPort);
        common.put("XIHE_CP_CORS_ALLOWED_ORIGINS", corsOrigin);
        common.put("XIHE_RUNTIME_CORS_ALLOWED_ORIGINS", corsOrigin);
        // Provider egress is an instance config domain now (provider-egress.allowedHosts seeded by
        // the DB migration), so the launcher no longer injects XIHE_CP_EGRESS_* env at all: an
        // operator edits the instance config and the next request sees it without a restart.
        common.put("XIHE_CP_EGRESS_WEB_FETCH_ALLOWED_HOSTS", "");
        // PLAN-0650 A-1/A-3: the five CP security envs plus the three "no dev fallback" switches
        // come from ONE builder, so "what we attest" and "what we pass" cannot drift apart.
        // Secrets are read through requireSecret(): a missing key is a named refusal here instead
        // of a null that the child would receive as the literal string "null" (M0 probe).
        common.putAll(securityEnv(secrets));

        services.put("pg", new ServiceSpec(
                "pg",
                pgPayloadDir().resolve("bin").resolve("postgres.exe"),
                List.of("-D", pgData.toString(), "-p", String.valueOf(pgPort), "-c", "listen_addresses=127.0.0.1"),
                pgPayloadDir().resolve("bin"),
                pgPort,
                null,
                Map.of(),
                PG_TIMEOUT_MS));

        Map<String, String> cpEnv = new LinkedHashMap<>(common);
        cpEnv.put("XIHE_CP_PORT", String.valueOf(cpPort));
        cpEnv.put("XIHE_RUNTIME_INBOUND_TOKEN", runtimeInboundToken);
        cpEnv.put("XIHE_RUNTIME_SERVICE_TOKEN", runtimeServiceToken);
        cpEnv.put("XIHE_AGENT_API_TOKEN", agentServiceToken);
        cpEnv.put("XIHE_OPERATOR_TOKEN", operatorToken);
        cpEnv.put("SERVER_ADDRESS", "127.0.0.1");
        cpEnv.put("XIHE_LAUNCHER_JAR", appDir.resolve(LAUNCHER_JAR_NAME).toString());
        cpEnv.put("XIHE_INSTALL_DIR", installDir.toString());
        cpEnv.put("XIHE_DATA_DIR", dataRoot.toString());
        cpEnv.put("XIHE_CP_DATASOURCE_URL", "jdbc:postgresql://127.0.0.1:" + pgPort + "/" + instance.databaseName);
        cpEnv.put("XIHE_CP_DATASOURCE_USERNAME", "xihe_cp_app");
        cpEnv.put("XIHE_CP_DATASOURCE_PASSWORD", requireSecret(secrets, "pg.cp.password"));
        cpEnv.put("SPRING_FLYWAY_URL", "jdbc:postgresql://127.0.0.1:" + pgPort + "/" + instance.databaseName);
        cpEnv.put("SPRING_FLYWAY_USER", "xihe_migrator");
        cpEnv.put("SPRING_FLYWAY_PASSWORD", requireSecret(secrets, "pg.migrator.password"));
        cpEnv.put("XIHE_DEV_ADMIN_PASSWORD", requireSecret(secrets, "admin.password"));
        // D-1818 (task-205): seed admin@xihe.local so the FIRST-RUN.txt credential promise holds.
        // DataSeeder defaults cp.bootstrap.seed-admin=false; without this switch the first user
        // has no instance:admin path (claim needs it; first registration binds USER tier) — a
        // chicken-and-egg gap. The password is the launcher-generated admin.password above, so
        // it is never a hardcoded default and is disclosed only in FIRST-RUN.txt (0600).
        cpEnv.put("XIHE_SEED_ADMIN", "true");
        cpEnv.put("XIHE_AGENT_URL", "http://127.0.0.1:" + agentPort + "/internal/v1/agent/chat");
        cpEnv.put("XIHE_AGENT_BASE_URL", "http://127.0.0.1:" + agentPort);
        cpEnv.put("XIHE_RUNTIME_URL", "http://127.0.0.1:" + runtimePort);
        cpEnv.put("XIHE_UI_STATIC_ROOT", appPayloadDir().resolve("ui").toString());
        cpEnv.put("XIHE_FILES_BASE_PATH", blobs.toString());
        cpEnv.put("XIHE_BLOB_STORAGE_ROOTS", storageRootsJson(instance));
        cpEnv.put("XIHE_WORKSPACE_HOST_ROOT", workspaces.toString());
        cpEnv.put("XIHE_RUNTIME_STATE_DIR", runtimeState.toString());
        cpEnv.put("XIHE_WORKSPACE_MXC_INSTALL_DIR", mxcRoot.toString());
        cpEnv.put("CP_MCP_PACKAGE_ROOT", mcpPackages.toString());
        cpEnv.put("CP_MCP_NODE_ROOT", nodeRoot.toString());
        cpEnv.put("CP_PLUGIN_PACKAGE_ROOT", plugins.toString());
        cpEnv.put("XIHE_WORKSPACE_DOCKER_BACKEND", "disabled");
        cpEnv.put("XIHE_CHANNEL_ENABLED", "true");
        cpEnv.put("XIHE_BROWSER_ALLOWED_ORIGINS", String.join(",", instance.browserAllowedOrigins));
        // PLAN-0758 (D-787): the retired local single-user mode is gone. D-1818 (task-205): the
        // packaged launcher seeds admin@xihe.local (XIHE_SEED_ADMIN above) with the generated
        // admin.password, so a fresh install boots WITH the instance owner named in FIRST-RUN.txt;
        // the normal register/login flow remains for additional users.
        services.put("cp", new ServiceSpec(
                "cp",
                jre,
                List.of("-XX:+ExitOnOutOfMemoryError", "-jar",
                        appPayloadDir().resolve("cp").resolve("xihe-control-plane.jar").toString()),
                appPayloadDir().resolve("cp"),
                cpPort,
                "/actuator/health",
                cpEnv,
                CP_TIMEOUT_MS));

        Map<String, String> agentEnv = new LinkedHashMap<>(common);
        agentEnv.put("XIHE_AGENT_PORT", String.valueOf(agentPort));
        agentEnv.put("XIHE_AGENT_API_TOKEN", agentServiceToken);
        services.put("agent", new ServiceSpec(
                "agent",
                appPayloadDir().resolve("agent").resolve("xihe-agent-onedir.exe"),
                List.of(),
                appPayloadDir().resolve("agent"),
                agentPort,
                "/internal/v1/agent/health",
                agentEnv,
                AGENT_TIMEOUT_MS));

        Map<String, String> runtimeEnv = new LinkedHashMap<>(common);
        runtimeEnv.put("XIHE_RUNTIME_PORT", String.valueOf(runtimePort));
        runtimeEnv.put("XIHE_RUNTIME_INBOUND_TOKEN", runtimeInboundToken);
        runtimeEnv.put("XIHE_RUNTIME_SERVICE_TOKEN", runtimeServiceToken);
        runtimeEnv.put("XIHE_CHANNEL_URL", cpUrl);
        runtimeEnv.put("XIHE_WORKSPACE_IMAGE", "xihe/workspace:latest");
        runtimeEnv.put("XIHE_WORKSPACE_HOST_ROOT", workspaces.toString());
        runtimeEnv.put("XIHE_RUNTIME_STATE_DIR", runtimeState.toString());
        runtimeEnv.put("XIHE_BROWSER_ALLOWED_ORIGINS", String.join(",", instance.browserAllowedOrigins));
        runtimeEnv.put("XIHE_WORKSPACE_MXC_INSTALL_DIR", mxcRoot.toString());
        services.put("runtime", new ServiceSpec(
                "runtime",
                appPayloadDir().resolve("runtime").resolve("xihe-runtime.exe"),
                List.of(),
                appPayloadDir().resolve("runtime"),
                runtimePort,
                "/health",
                runtimeEnv,
                RUNTIME_TIMEOUT_MS));

        // D32-06: the SPA is served by the CP, so the ui phase gates `GET /` on the CP port and
        // spawns nothing. A CP with a broken static mapping is a real failure of "double click ->
        // browser", so it must fail loudly here rather than after the browser opens.
        services.put("ui", new ServiceSpec(
                "ui",
                null,
                List.of(),
                null,
                cpPort,
                "/",
                Map.of(),
                UI_TIMEOUT_MS));
        return services;
    }

    /* ----------------------------------------------------------------- start */

    private int start() throws Exception {
        Files.createDirectories(dataRoot);
        enforceRunningVersionPolicy(instance);
        requireUniquePorts(instance);
        for (String key : List.of("blobs", "workspaces", "runtimeState", "mcpPackages", "mxcRoot", "nodeRoot", "plugins")) {
            Files.createDirectories(instance.path(key, dataDir.resolve(key)));
        }
        Files.createDirectories(dataDir.resolve("pg"));
        Files.createDirectories(configDir);
        Files.createDirectories(runDir);
        Files.createDirectories(dataRoot.resolve("secrets"));
        // PLAN-0650: the log is truncated BEFORE any work so the first-run lines (payload extract,
        // initdb) and the security attestation survive. Before this change truncation happened
        // after first-run and erased exactly the lines a failed first start needs (PLAN-0632
        // verify §9 #1, the "日志行被 truncateLauncherLog 清掉" debt).
        truncateLauncherLog();
        // A-3 must run before any spawn: a missing key has to be a named refusal (exit 4), never a
        // child that silently receives the literal string "null" as its secret.
        this.secrets = loadOrCreateSecrets();
        ensureFirstRunPendingMarker();
        requireAllSecrets(secrets);
        instance.desiredState = "running";
        writeInstanceManifest(instance);
        respectStartBackoff();
        // A-1 positive evidence: what we are about to hand the CP. The negative gate below is the
        // real proof, because only the CP's own log can say which mode it actually booted in.
        attestSecurity(SECURITY_ENV_CP, securityEnv(secrets));
        ensurePostgresPayload();
        ensurePostgresCluster();
        refreshRuntimeVersions(instance, args);
        int windowsSession = ManagerState.sessionId();
        if (windowsSession == 0 && knownVersion(instance.mxcVersion)) {
            throw new LauncherException("当前进程在 Windows Session 0；拒绝创建 MXC 交互式沙箱",
                    "从登录用户会话启动，或用 per-user session helper 把 start 投递到交互式会话");
        }
        writeInstanceManifest(instance);

        log("start instance=" + instance.id + " purpose=" + instance.purpose
                + " app=" + instance.appVersion + " pg=" + instance.pgVersion
                + " node=" + instance.nodeVersion + " mxc=" + instance.mxcVersion
                + " windowsSession=" + windowsSession
                + " install=" + installDir + " data=" + dataRoot
                + " ports ui=" + ports.get("ui") + " cp=" + ports.get("cp") + " agent=" + ports.get("agent")
                + " runtime=" + ports.get("runtime") + " pg=" + ports.get("pg"));
        log("order: " + String.join(" -> ", PHASE_ORDER) + " (gated)");

        Map<String, ServiceSpec> services = services();
        this.activeServices = services;
        Map<String, ProcessRecord> previous = readPidFile();
        for (Map.Entry<String, ServiceSpec> entry : services.entrySet()) {
            ProcessRecord prior = previous.get(entry.getKey());
            if (prior != null && prior.pid > 0 && isAlive(prior.pid)) {
                entry.getValue().pid = prior.pid;
                log("step=" + entry.getKey() + " already running pid=" + prior.pid + "; gating on readiness");
            }
        }

        List<ProcessRecord> started = new ArrayList<>();
        for (String name : PHASE_ORDER) {
            ServiceSpec spec = services.get(name);
            if (spec.exe == null) {
                log("step=" + name + " is not launch-owned (same-origin); gating only");
            } else if (spec.pid == 0) {
                if (!Files.isRegularFile(spec.exe)) {
                    return fail(name, "可执行文件不存在：" + spec.exe, PHASE_HINTS.get(name), started);
                }
                log("step=" + name + " spawning " + spec.exe);
                spec.pid = spawn(spec);
                log("step=" + name + " spawned pid=" + spec.pid + " port=" + spec.port
                        + " log=" + logsDir.resolve(name + ".out.log"));
                // Record pids as soon as they exist: if a later phase fails, `--stop` must still be
                // able to find the processes we already started (a failed start must not leak an
                // untracked PostgreSQL, which is exactly what a pid-file-at-the-end design does).
                writeRuntimeState(services, "starting", null, 0, null);
            }
            ProcessRecord record = new ProcessRecord(name, spec.pid, spec.port, spec.exe == null ? "" : spec.exe.toString(),
                    Instant.now().toString());
            started.add(record);
            long began = System.nanoTime();
            Probe probe = waitForPhase(spec);
            long elapsed = (System.nanoTime() - began) / 1_000_000;
            // PLAN-0650 A-1: the security gate runs on EVERY cp outcome — ready, process-exited and
            // timeout. The dangerous case reaches health 200 (a CP in non-prod mode accepts factory
            // defaults and looks healthy), so gating only on failure would miss it entirely.
            if ("cp".equals(name)) {
                String violation = scanCpSecurityLogs();
                if (violation != null) {
                    if (args.cleanupOnFailure) {
                        stopAll(services, false);
                    }
                    return fail("cp", CODE_SECURITY_DEFAULTS + ": " + violation, PHASE_HINTS.get("cp"),
                            started, EXIT_SECURITY);
                }
            }
            if (!probe.ready) {
                if (args.cleanupOnFailure) {
                    stopAll(services, false);
                }
                return fail(name, probe.state, PHASE_HINTS.get(name), started);
            }
            log("step=" + name + " ready in " + String.format(Locale.ROOT, "%.2f", elapsed / 1000.0) + "s");
            record.readyMs = elapsed;
            if ("pg".equals(name)) {
                // The TCP accept above proves "something listens"; it does not prove the role, the
                // database or the vector extension exist. Bootstrap over JDBC (real TCP + SELECT)
                // before the CP starts, so a broken cluster is a named launcher failure instead of a
                // Flyway stack trace 20 seconds later.
                try {
                    bootstrapDatabase();
                } catch (LauncherException error) {
                    if (args.cleanupOnFailure) {
                        stopAll(services, false);
                    }
                    return fail("pg", error.getMessage(), error.hint, started);
                }
            }
        }

        writeRuntimeState(services, "ready", null, 0, null);
        String url = "http://127.0.0.1:" + ports.get("cp") + "/";
        System.out.println("[launcher] XH is up");
        for (String name : PHASE_ORDER) {
            ServiceSpec spec = services.get(name);
            System.out.printf("  %-8s pid=%-7s port=%-6s ready in %.2fs%n", name,
                    spec.pid == 0 ? "-" : String.valueOf(spec.pid), String.valueOf(spec.port),
                    spec.lastReadyMs / 1000.0);
        }
        System.out.println("[launcher] URL: " + url);
        System.out.println("[launcher] logs: " + logsDir);
        System.out.println("[launcher] stop: 开始菜单 → 停止 XH（或 launcher --stop）");
        if (!args.noBrowser) {
            openBrowser(url);
        }
        return 0;
    }

    private long slowest(ServiceSpec spec) {
        return spec.lastReadyMs;
    }

    private int fail(String phase, String reason, String hint, List<ProcessRecord> started) throws IOException {
        return fail(phase, reason, hint, started, 2);
    }

    /**
     * PLAN-0650: {@code exitCode} separates a security-policy refusal (4, user ruling Q-2) from a
     * generic startup failure (2). Scripts must be able to tell "the secrets are wrong" from "the
     * CP did not come up" — the two have completely different remediations.
     */
    private int fail(String phase, String reason, String hint, List<ProcessRecord> started, int exitCode)
            throws IOException {

        StringBuilder message = new StringBuilder();
        message.append("step=").append(phase).append(" ").append(reason).append('\n');
        message.append("[launcher] services started before the failure: ");
        if (started.isEmpty()) {
            message.append("none");
        } else {
            List<String> names = new ArrayList<>();
            for (ProcessRecord record : started) {
                if (record.pid > 0) {
                    names.add(record.service + "(pid=" + record.pid + ")");
                }
            }
            message.append(names.isEmpty() ? "none" : String.join(", ", names));
        }
        message.append('\n');
        message.append("[launcher] logs: ").append(logsDir);
        System.err.println(message);
        if (!started.isEmpty()) {
            System.err.println("[launcher] 进程已保留供排查；排查完执行：开始菜单 → 停止 XH（或 launcher --stop）");
        }
        System.err.println("[launcher] next: " + hint);
        log("FAILED step=" + phase + " reason=" + reason);
        recordStartFailure(phase + ": " + reason);
        writeDiagnostic(phase, reason, hint, started);
        return exitCode;
    }

    /**
     * Make a failed start *visible*, not just logged.
     *
     * <p>The requirement is explicit: a first-run failure must not silently continue into a
     * half-started stack, and it must be readable when the UI never comes up (so there is no
     * "关于/诊断" page served by the CP to look at). The launcher therefore renders a static
     * {@code logs/diagnostic.html} — phase, reason, the exact hint, the processes it started, the
     * log directory, and the "not included in this version" list — and opens it in the default
     * browser. The console output stays as the second, always-available channel.
     */
    private void writeDiagnostic(String phase, String reason, String hint, List<ProcessRecord> started) {
        if (logsDir == null) {
            System.err.println("[launcher] diagnostic unavailable before instance paths were resolved: "
                    + phase + ": " + reason);
            return;
        }
        try {
            Files.createDirectories(logsDir);
            StringBuilder services = new StringBuilder();
            for (ProcessRecord record : started) {
                services.append("<li><code>").append(html(record.service)).append("</code> pid=")
                        .append(record.pid).append(" port=").append(record.port)
                        .append(" ").append(html(record.readyMs > 0 ? "ready" : "not-ready"))
                        .append("</li>\n");
            }
            if (services.isEmpty()) {
                services.append("<li>none</li>\n");
            }
            String notIncluded = "";
            Path notice = appDir.resolve("NOT-INCLUDED.txt");
            if (Files.isRegularFile(notice)) {
                notIncluded = "<pre>" + html(Files.readString(notice, StandardCharsets.UTF_8)) + "</pre>";
            }
            String page = """
                    <!doctype html>
                    <html lang="zh-CN"><head><meta charset="utf-8">
                    <title>XH 启动失败 — 诊断</title>
                    <style>
                      body{font:15px/1.6 "Segoe UI",sans-serif;margin:2.5rem auto;max-width:60rem;padding:0 1.2rem;color:#1f2328}
                      h1{font-size:1.5rem;color:#b42318} code{background:#f2f4f7;padding:.1rem .3rem;border-radius:3px}
                      .box{border:1px solid #e4e7ec;border-radius:8px;padding:1rem 1.2rem;margin:1rem 0}
                      pre{white-space:pre-wrap;background:#f8f9fb;padding:.8rem;border-radius:6px;font-size:13px}
                      .muted{color:#667085;font-size:13px}
                    </style></head><body>
                    <h1>XH 没有启动完成</h1>
                    <p>失败阶段：<code>%s</code></p>
                    <div class="box"><strong>原因</strong><pre>%s</pre></div>
                    <div class="box"><strong>怎么修</strong><pre>%s</pre></div>
                    <div class="box"><strong>已经启动的进程（保留供排查）</strong><ul>%s</ul>
                      <p class="muted">排查完请点开始菜单「停止 XH」，否则这些进程会一直占用本实例端口 %s。</p></div>
                    <div class="box"><strong>日志目录</strong><pre>%s</pre>
                      <p class="muted">先看 launcher.log（每个阶段的探针时间/URL/HTTP 状态），再看对应服务的 .err.log。</p></div>
                    <div class="box"><strong>本版本未包含的能力</strong>%s</div>
                    </body></html>
                    """.formatted(html(phase), html(reason), html(hint), services,
                    html(ports == null ? "<端口未加载>" : ports.values().toString()),
                    html(logsDir.toString()), notIncluded);
            Path file = logsDir.resolve("diagnostic.html");
            Files.writeString(file, page, StandardCharsets.UTF_8);
            log("diagnostic page: " + file);
            if (!args.noBrowser) {
                openBrowser(file.toUri().toString());
            }
        } catch (IOException error) {
            log("WARN: could not write diagnostic page: " + error.getMessage());
        }
    }

    private static String html(String value) {
        return value == null ? "" : value.replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;").replace("\"", "&quot;");
    }

    private int spawn(ServiceSpec spec) throws IOException {
        Files.createDirectories(logsDir);
        List<String> command = new ArrayList<>();
        command.add(spec.exe.toString());
        command.addAll(spec.args);
        ProcessBuilder builder = new ProcessBuilder(command);
        if (spec.cwd != null) {
            builder.directory(spec.cwd.toFile());
        }
        Map<String, String> env = builder.environment();
        String noProxy = env.get("NO_PROXY");
        if (noProxy != null && (noProxy.contains("[") || noProxy.contains("]"))) {
            // Bracketed IPv6 literals break httpx URLPatterns in the Agent (`Invalid port ':1]'`),
            // the same defect packages/xhkit/src/stack-run.mts and the Node supervisor already scrub.
            env.put("NO_PROXY", scrubNoProxy(noProxy));
            env.put("no_proxy", scrubNoProxy(env.getOrDefault("no_proxy", noProxy)));
        }
        // PLAN-0650 A-3 defence in depth: every secret now goes through requireSecret(), but a
        // future regression must fail HERE (named, exit 4) instead of quietly handing the child the
        // literal string "null" — which is what ProcessBuilder.environment().putAll() does with a
        // null value on this JDK (PLAN-0650 M0 probe, evidence/m0-null-env-probe.md).
        for (Map.Entry<String, String> entry : spec.env.entrySet()) {
            if (entry.getValue() == null) {
                throw new LauncherException(CODE_SECRETS_MISSING + ": 环境变量 " + entry.getKey()
                        + " 的值为 null，拒绝启动（子进程会把它当成字符串 \"null\"）",
                        "这是编码回归：该值必须经 requireSecret() 取得", true);
            }
        }
        env.putAll(spec.env);
        if ("agent".equals(spec.name) || "runtime".equals(spec.name)) {
            env.keySet().removeIf(Launcher::isUntrustedChildSecret);
        }
        // Fresh instance, fresh logs: the pg readiness gate greps this file, so an old
        // "ready to accept connections" line must not survive a restart.
        Path outLog = logsDir.resolve(spec.name + ".out.log");
        Path errLog = logsDir.resolve(spec.name + ".err.log");
        try {
            Files.deleteIfExists(outLog);
            Files.deleteIfExists(errLog);
        } catch (IOException truncateFailure) {
            log("WARN: could not truncate logs for " + spec.name + ": " + truncateFailure.getMessage());
        }
        builder.redirectOutput(ProcessBuilder.Redirect.appendTo(outLog.toFile()));
        builder.redirectError(ProcessBuilder.Redirect.appendTo(errLog.toFile()));
        Process process = builder.start();
        long pid = process.pid();
        // The launcher exits after the stack is up (D32-08); the children must outlive it. On
        // Windows a child process is not tied to the parent's lifetime unless a Job Object says so,
        // and we deliberately do not create one here.
        process.getOutputStream().close();
        return (int) pid;
    }

    private static boolean isUntrustedChildSecret(String key) {
        String normalized = key.toUpperCase(java.util.Locale.ROOT);
        return normalized.matches("(?:XIHE_)?(?:[A-Z0-9]+_)*API_KEY")
                || normalized.matches("XIHE_E2E_REAL_[A-Z0-9_]*KEY")
                || normalized.equals("XIHE_PG_DSN")
                || normalized.equals("DATABASE_URL")
                || normalized.startsWith("XIHE_CP_DATASOURCE_")
                || normalized.startsWith("SPRING_DATASOURCE_")
                || normalized.startsWith("SPRING_FLYWAY_");
    }

    static String scrubNoProxy(String value) {
        List<String> kept = new ArrayList<>();
        for (String part : value.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty() && !trimmed.contains("[") && !trimmed.contains("]")) {
                kept.add(trimmed);
            }
        }
        return String.join(",", kept);
    }

    /* ---------------------------------------------------------------- probes */

    private static final class Probe {
        boolean ready;
        String state = "not-ready";
        Integer httpStatus;
        boolean listening;
        long elapsedMs;
    }

    private Probe waitForPhase(ServiceSpec spec) {
        long startedAt = System.currentTimeMillis();
        long deadline = startedAt + spec.timeoutMs;
        Probe last = new Probe();
        int attempt = 0;
        while (true) {
            attempt++;
            last = probe(spec);
            last.elapsedMs = System.currentTimeMillis() - startedAt;
            logProbe(spec, attempt, last);
            if (last.ready) {
                spec.lastReadyMs = last.elapsedMs;
                return last;
            }
            if (spec.pid > 0 && !isAlive(spec.pid)) {
                last.state = "process exited (pid " + spec.pid + ")";
                log("step=" + spec.name + " process exited before becoming ready");
                return last;
            }
            if (System.currentTimeMillis() >= deadline) {
                return last;
            }
            sleep(POLL_MS);
        }
    }

    private Probe probe(ServiceSpec spec) {
        Probe probe = new Probe();
        if (spec.healthPath == null) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", spec.port), 1500);
                probe.listening = true;
                // A TCP accept is necessary but not sufficient: PostgreSQL opens the socket before
                // it finishes crash recovery and then answers every connection with
                // "the database system is not yet accepting connections" (measured: the CP's
                // Hikari fail-fast died on exactly that, after a launcher-killed cluster).
                // The payload has no psql/pg_isready (D32-15), so the second gate is PostgreSQL's
                // own readiness line in the log we started with an empty file.
                String readyLine = postgresReadyLine(spec);
                if (readyLine != null) {
                    probe.ready = true;
                    probe.state = "tcp accept + ready to accept connections";
                } else {
                    probe.ready = false;
                    probe.state = "tcp accept; waiting for PostgreSQL 'ready to accept connections'";
                }
            } catch (IOException error) {
                probe.state = "tcp " + error.getMessage();
            }
            return probe;
        }
        String url = "http://127.0.0.1:" + spec.port + spec.healthPath;
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", spec.port), 2000);
            socket.setSoTimeout(4000);
            OutputStream out = socket.getOutputStream();
            String request = "GET " + spec.healthPath + " HTTP/1.0\r\nHost: 127.0.0.1\r\n"
                    + "Connection: close\r\nAccept: text/html,*/*\r\n\r\n";
            out.write(request.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            probe.listening = true;
            Matcher status = Pattern.compile("^HTTP/\\d\\.\\d (\\d{3})").matcher(response);
            if (status.find()) {
                int code = Integer.parseInt(status.group(1));
                probe.httpStatus = code;
                // The UI phase asks for `/` and accepts 200 only; every other gate is exact too.
                probe.ready = code == 200;
                probe.state = "HTTP " + code;
                if (probe.ready && "/".equals(spec.healthPath) && !response.toLowerCase(Locale.ROOT).contains("<html")) {
                    probe.ready = false;
                    probe.state = "HTTP 200 but body is not the SPA (static serving broken?)";
                }
            } else {
                probe.state = "no HTTP status line";
            }
        } catch (IOException error) {
            probe.state = "http " + error.getMessage();
        }
        return probe;
    }

    /**
     * PostgreSQL logs "database system is ready to accept connections" once recovery finishes.
     * The spawn path truncates pg.err.log, so a match can only come from the instance we started.
     */
    private String postgresReadyLine(ServiceSpec spec) {
        Path log = logsDir.resolve(spec.name + ".err.log");
        if (!Files.isRegularFile(log)) {
            return null;
        }
        try {
            String text = Files.readString(log, StandardCharsets.UTF_8);
            int index = text.lastIndexOf("ready to accept connections");
            if (index < 0) {
                return null;
            }
            return text.substring(Math.max(0, index - 80), Math.min(text.length(), index + 40));
        } catch (IOException error) {
            return null;
        }
    }

    private void logProbe(ServiceSpec spec, int attempt, Probe probe) {
        appendLog("probe step=" + spec.name + " attempt=" + attempt + " url=http://127.0.0.1:" + spec.port
                + (spec.healthPath == null ? "" : spec.healthPath)
                + " http=" + (probe.httpStatus == null ? "-" : probe.httpStatus)
                + " listen=" + probe.listening + " state=" + probe.state
                + " elapsed=" + String.format(Locale.ROOT, "%.2fs", probe.elapsedMs / 1000.0));
    }

    /* ----------------------------------------------------------- runtime state */

    private Path runtimeFile() {
        return dataRoot.resolve(RUNTIME_FILE);
    }

    private RuntimeSnapshot readRuntimeState() {
        RuntimeSnapshot state = new RuntimeSnapshot();
        Path file = runtimeFile();
        if (!Files.isRegularFile(file)) {
            return state;
        }
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            state.phase = firstNonBlank(jsonString(text, "phase"), "unknown");
            state.lastError = jsonString(text, "lastError");
            state.failureCount = jsonInt(text, "failureCount", 0);
            state.backoffUntil = jsonString(text, "backoffUntil");
            state.startedAt = jsonString(text, "startedAt");
        } catch (IOException error) {
            log("runtime state unreadable: " + error.getMessage());
        }
        return state;
    }

    private Map<String, ProcessRecord> readPidFile() {
        Map<String, ProcessRecord> records = new LinkedHashMap<>();
        Path file = runtimeFile();
        if (!Files.isRegularFile(file)) {
            return records;
        }
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            Matcher matcher = Pattern.compile(
                    "\"(pg|cp|agent|runtime|ui)\"\\s*:\\s*\\{[^}]*?\"pid\"\\s*:\\s*(\\d+)").matcher(text);
            while (matcher.find()) {
                ProcessRecord record = new ProcessRecord();
                record.service = matcher.group(1);
                record.pid = Integer.parseInt(matcher.group(2));
                records.put(record.service, record);
            }
        } catch (IOException error) {
            log("runtime state unreadable: " + error.getMessage());
        }
        return records;
    }

    private void writeRuntimeState(Map<String, ServiceSpec> services, String phase, String lastError,
            int failureCount, Instant backoffUntil) throws IOException {
        RuntimeSnapshot previous = readRuntimeState();
        String startedAt = firstNonBlank(previous.startedAt, Instant.now().toString());
        StringBuilder json = new StringBuilder();
        json.append("{\n");
        json.append("  \"schemaVersion\": ").append(INSTANCE_SCHEMA_VERSION).append(",\n");
        json.append("  \"instanceId\": ").append(quote(instance.id)).append(",\n");
        json.append("  \"phase\": ").append(quote(phase)).append(",\n");
        json.append("  \"startedAt\": ").append(quote(startedAt)).append(",\n");
        json.append("  \"updatedAt\": ").append(quote(Instant.now().toString())).append(",\n");
        json.append("  \"failureCount\": ").append(failureCount).append(",\n");
        if (lastError != null && !lastError.isBlank()) {
            json.append("  \"lastError\": ").append(quote(lastError)).append(",\n");
        }
        if (backoffUntil != null) {
            json.append("  \"backoffUntil\": ").append(quote(backoffUntil.toString())).append(",\n");
        }
        json.append("  \"services\": {\n");
        List<String> entries = new ArrayList<>();
        for (String name : PHASE_ORDER) {
            ServiceSpec spec = services.get(name);
            if (spec == null) {
                continue;
            }
            entries.add("    " + quote(name) + ": {\"pid\": " + spec.pid + ", \"port\": " + spec.port
                    + ", \"exe\": " + quote(spec.exe == null ? "" : spec.exe.toString())
                    + ", \"startedAt\": " + quote(Instant.now().toString()) + "}");
        }
        json.append(String.join(",\n", entries)).append('\n');
        json.append("  }\n}\n");
        atomicWriteUtf8(runtimeFile(), json.toString());
    }

    private void recordStartFailure(String reason) {
        RuntimeSnapshot previous = readRuntimeState();
        int failures = Math.max(0, previous.failureCount) + 1;
        long exponent = Math.min(5, Math.max(0, failures - 1));
        long delayMs = Math.min(MAX_BACKOFF_MS, 1_000L << exponent);
        try {
            writeRuntimeState(activeServices == null ? Map.of() : activeServices, "failed", reason,
                    failures, Instant.now().plusMillis(delayMs));
        } catch (IOException error) {
            log("WARN: could not write runtime failure state: " + error.getMessage());
        }
    }

    private void respectStartBackoff() {
        RuntimeSnapshot previous = readRuntimeState();
        if (!"failed".equals(previous.phase) || previous.backoffUntil == null) {
            return;
        }
        try {
            long remaining = Duration.between(Instant.now(), Instant.parse(previous.backoffUntil)).toMillis();
            if (remaining <= 0) {
                return;
            }
            if (remaining > 10_000) {
                throw new LauncherException("实例 " + instance.id + " 启动退避中，剩余 "
                        + (remaining / 1000) + "s",
                        "等待退避结束再启动；运行时状态见 " + runtimeFile());
            }
            log("start backoff: waiting " + remaining + "ms after previous failure");
            sleep(remaining);
        } catch (java.time.format.DateTimeParseException error) {
            log("WARN: ignoring invalid runtime backoffUntil: " + previous.backoffUntil);
        }
    }

    /* ------------------------------------------------------------------ stop */

    private int stop() throws Exception {
        instance.desiredState = "stopped";
        instance.lastExit = Instant.now().toString();
        writeInstanceManifest(instance);
        Map<String, ProcessRecord> records = readPidFile();
        if (records.isEmpty()) {
            System.out.println("[launcher] no runtime state at " + runtimeFile() + " (nothing to stop)");
        }
        // PostgreSQL first, and gracefully: `taskkill` on postgres.exe is a crash and forces WAL
        // recovery on the next start. pg_ctl exists in the zonky payload (postgres/initdb/pg_ctl).
        gracefulPostgresStop();
        int failures = 0;
        if (!records.isEmpty()) {
            for (String name : List.of("ui", "runtime", "agent", "cp", "pg")) {
                ProcessRecord record = records.get(name);
                if (record == null || record.pid <= 0) {
                    continue;
                }
                if (!isAlive(record.pid)) {
                    System.out.println("  stop " + pad(name) + " pid=" + pad(String.valueOf(record.pid)) + " already gone");
                    continue;
                }
                int code = killTree(record.pid);
                System.out.println("  stop " + pad(name) + " pid=" + pad(String.valueOf(record.pid))
                        + " tree exit=" + code);
                if (code != 0 && isAlive(record.pid)) {
                    failures++;
                }
            }
        }
        writeRuntimeState(Map.of(), "stopped", null, 0, null);
        List<String> residual = residualListeners(records);
        System.out.println("[launcher] residual listeners on our ports: "
                + (residual.isEmpty() ? "none" : String.join(" ", residual)));
        System.out.println("[launcher] runtime state: " + runtimeFile() + " (stopped)");
        log("stop residual=" + residual);
        return residual.isEmpty() && failures == 0 ? 0 : 1;
    }

    private void gracefulPostgresStop() {
        Path pgData = dataDir.resolve("pg");
        Path pgCtl = pgPayloadDir().resolve("bin").resolve("pg_ctl.exe");
        if (!Files.isRegularFile(pgCtl) || !Files.isRegularFile(pgData.resolve("PG_VERSION"))) {
            return;
        }
        ProcessResult result = runProcess(
                List.of(pgCtl.toString(), "stop", "-D", pgData.toString(), "-m", "fast", "-w", "-t", "30"),
                pgCtl.getParent(), "pg_ctl stop");
        log("pg_ctl stop exit=" + result.exitCode + " " + tail(result.output));
    }

    private int killTree(int pid) {
        ProcessResult result = runProcess(List.of("taskkill", "/PID", String.valueOf(pid), "/T", "/F"),
                null, "taskkill");
        return result.exitCode;
    }

    /** Reverse-order teardown used by --cleanup-on-failure. */
    private void stopAll(Map<String, ServiceSpec> services, boolean graceful) {
        for (String name : List.of("ui", "runtime", "agent", "cp", "pg")) {
            ServiceSpec spec = services.get(name);
            if (spec.pid > 0 && isAlive(spec.pid)) {
                killTree(spec.pid);
                System.out.println("[launcher] cleanup-on-failure: killed " + name + " pid=" + spec.pid);
            }
        }
        // The failed start records its terminal runtime state after cleanup; no separate pid file.
    }

    private List<String> residualListeners(Map<String, ProcessRecord> records) {
        List<String> residual = new ArrayList<>();
        Set<Integer> ownedPids = new HashSet<>();
        for (ProcessRecord record : records.values()) {
            if (record != null && record.pid > 0) {
                ownedPids.add(record.pid);
            }
        }
        String output = runProcess(List.of("netstat", "-ano", "-p", "tcp"), null, "netstat").output;
        for (String line : output.split("\r?\n")) {
            String[] parts = line.trim().split("\\s+");
            if (parts.length < 5 || !"TCP".equalsIgnoreCase(parts[0])) {
                continue;
            }
            if (!"LISTENING".equalsIgnoreCase(parts[parts.length - 2])) {
                continue;
            }
            Matcher portMatcher = Pattern.compile(":(\\d+)$").matcher(parts[1]);
            if (!portMatcher.find()) {
                continue;
            }
            int port = Integer.parseInt(portMatcher.group(1));
            boolean ours = ports.values().contains(port);
            if (!ours) {
                continue;
            }
            int pid = Integer.parseInt(parts[parts.length - 1]);
            if (ownedPids.contains(pid)) {
                continue;
            }
            residual.add(port + "(pid=" + pid + ")");
        }
        return residual;
    }

    /* ---------------------------------------------------------------- status */

    private int status() throws Exception {
        this.secrets = loadOrCreateSecrets();
        Map<String, ProcessRecord> records = readPidFile();
        RuntimeSnapshot runtime = readRuntimeState();
        boolean ok = true;
        System.out.println("[launcher] status instance=" + instance.id + " purpose=" + instance.purpose
                + " app=" + instance.appVersion + " pg=" + instance.pgVersion
                + " node=" + instance.nodeVersion + " mxc=" + instance.mxcVersion
                + " stack=" + instance.stackId + " desired=" + instance.desiredState
                + " revision=" + instance.revision + " sha256=" + instance.manifestSha256
                + " phase=" + runtime.phase + " windowsSession=" + ManagerState.sessionId());
        System.out.println("[launcher] install=" + installDir + " data=" + dataRoot);
        Map<String, ServiceSpec> services = services();
        for (String name : PHASE_ORDER) {
            ServiceSpec spec = services.get(name);
            ProcessRecord record = records.get(name);
            Probe probe = probe(spec);
            boolean alive = record != null && isAlive(record.pid);
            System.out.printf("  %-8s pid=%-7s alive=%-5s port=%-6s ready=%-5s state=%s%n",
                    name, record == null ? "-" : String.valueOf(record.pid), alive,
                    String.valueOf(spec.port), probe.ready, probe.state);
            ok &= probe.ready;
        }
        List<String> residual = residualListeners(records);
        System.out.println("[launcher] ports held by processes this launcher does not own: "
                + (residual.isEmpty() ? "none" : String.join(" ", residual)));
        System.out.println("[launcher] " + (ok ? "stack is up" : "stack is not fully up"));
        return ok && residual.isEmpty() ? 0 : 1;
    }

    /* ----------------------------------------------------------------- about */

    private void printAbout() {
        Path notice = appDir.resolve("NOT-INCLUDED.txt");
        System.out.println("XH (Xihe) — 本地 Agent 运行时平台");
        System.out.println("安装目录: " + installDir);
        try {
            System.out.println();
            System.out.println(Files.readString(notice, StandardCharsets.UTF_8));
        } catch (IOException error) {
            System.out.println("本版本未包含：自动更新 / 开机自启与托盘常驻 / 代码签名 / 静默安装 / 卸载数据清理策略 /"
                    + " 多架构 / 端口冲突自动改号 / 崩溃自动重启 / 日志上报（详见 installer-scope）");
        }
    }

    /* --------------------------------------------------------------- helpers */

    private static boolean isAlive(int pid) {
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    private void openBrowser(String url) {
        try {
            new ProcessBuilder("cmd.exe", "/c", "start", "", url).start();
            log("opened browser " + url);
        } catch (IOException error) {
            System.err.println("[launcher] 无法自动打开浏览器（" + error.getMessage() + "），请手动访问 " + url);
        }
    }

    private static void pauseForDiagnosis() {
        if (System.console() == null) {
            return;
        }
        System.out.print("按回车退出...");
        try {
            System.in.read();
        } catch (IOException ignored) {
            // best effort only: the diagnostic text is already on screen and in the log
        }
    }

    private Path logFile() {
        return logsDir.resolve("launcher.log");
    }

    private void truncateLauncherLog() {
        try {
            Files.createDirectories(logsDir);
            Files.writeString(logFile(), "", StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            // logging must never break supervision
        }
    }

    private void log(String line) {
        String entry = LocalDateTime.now(ZoneOffset.systemDefault()) + " " + line;
        appendLog(entry);
        if (args != null && args.quiet) {
            return;
        }
        System.out.println("[launcher] " + line);
    }

    private void appendLog(String line) {
        try {
            Files.createDirectories(logsDir);
            String scope = instance == null ? "" : "instance=" + instance.id + " ";
            Files.writeString(logFile(), scope + line + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {
            // logging must never break supervision
        }
    }

    private static String indent(String text) {
        return text.lines().map(line -> "  | " + line).reduce("", (a, b) -> a + b + System.lineSeparator());
    }

    private static String tail(String text) {
        String[] lines = text.split("\r?\n");
        int from = Math.max(0, lines.length - 6);
        return String.join(" / ", List.of(lines).subList(from, lines.length));
    }

    private static String quote(String value) {
        return '"' + value.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }

    private static String pad(String value) {
        return (value + "        ").substring(0, 8);
    }

    private static ProcessResult runProcess(List<String> command, Path cwd, String label) {
        return runProcess(command, cwd, label, Map.of());
    }

    /** Same, with extra environment (credentials must travel here, never in argv). */
    private static ProcessResult runProcess(List<String> command, Path cwd, String label,
            Map<String, String> extraEnv) {
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            if (cwd != null) {
                builder.directory(cwd.toFile());
            }
            if (!extraEnv.isEmpty()) {
                builder.environment().putAll(extraEnv);
            }
            builder.redirectErrorStream(true);
            Process process = builder.start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int code = process.waitFor();
            return new ProcessResult(code, output);
        } catch (IOException error) {
            return new ProcessResult(-1, label + " failed: " + error.getMessage());
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return new ProcessResult(-1, label + " interrupted");
        }
    }

    private static ProcessResult runProcessToFile(List<String> command, Path cwd, String label,
            Path outputFile) {
        try {
            Files.createDirectories(outputFile.getParent());
            Files.writeString(outputFile, "", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            ProcessBuilder builder = new ProcessBuilder(command);
            if (cwd != null) {
                builder.directory(cwd.toFile());
            }
            builder.redirectErrorStream(true);
            builder.redirectOutput(ProcessBuilder.Redirect.appendTo(outputFile.toFile()));
            Process process = builder.start();
            int code = process.waitFor();
            return new ProcessResult(code, Files.readString(outputFile, StandardCharsets.UTF_8));
        } catch (IOException error) {
            return new ProcessResult(-1, label + " failed: " + error.getMessage());
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return new ProcessResult(-1, label + " interrupted");
        }
    }

    private static final class ProcessResult {
        final int exitCode;
        final String output;

        ProcessResult(int exitCode, String output) {
            this.exitCode = exitCode;
            this.output = output == null ? "" : output;
        }
    }

    private static final class InstanceManifest {
        int schemaVersion = INSTANCE_SCHEMA_VERSION;
        String id = "";
        String slug = "default";
        String name = "";
        String description = "";
        String purpose = "production";
        Path dataRoot;
        Path runtimeCacheRoot;
        String stackId = "";
        String databaseName = "";
        Map<String, Integer> ports = new LinkedHashMap<>();
        String appVersion = "unknown";
        String gitCommit = "unknown";
        String pgVersion = "bundled";
        String nodeVersion = "unknown";
        String mxcVersion = "unknown";
        String dbSchemaVersion = "unknown";
        boolean autoStart;
        String desiredState = "stopped";
        String lastExit;
        long revision;
        String createdAt = "";
        String updatedAt = "";
        List<String> browserAllowedOrigins = new ArrayList<>();
        Map<String, String> paths = new LinkedHashMap<>();
        List<StorageRoot> storageRoots = new ArrayList<>();
        Map<String, String> labels = new LinkedHashMap<>();
        List<Note> notes = new ArrayList<>();
        String manifestSha256 = "";
        Path source;

        Path path(String key, Path fallback) {
            String raw = paths.get(key);
            if (raw == null || raw.isBlank()) {
                return fallback.toAbsolutePath().normalize();
            }
            Path value = Path.of(raw);
            if (!value.isAbsolute()) {
                value = dataRoot.resolve(value);
            }
            return value.toAbsolutePath().normalize();
        }
    }

    private record StorageRoot(String rootId, String kind, Path path, long quotaBytes, int priority,
            boolean enabled) {
    }

    private record Note(String id, String path, String text, String author, String createdAt) {
    }

    private static final class RuntimeSnapshot {
        String phase = "unknown";
        String lastError = null;
        int failureCount;
        String backoffUntil = null;
        String startedAt = null;
    }

    private static final class ServiceSpec {
        final String name;
        final Path exe;
        final List<String> args;
        final Path cwd;
        final int port;
        final String healthPath;
        final Map<String, String> env;
        final long timeoutMs;
        int pid;
        long lastReadyMs;

        ServiceSpec(String name, Path exe, List<String> args, Path cwd, int port, String healthPath,
                Map<String, String> env, long timeoutMs) {
            this.name = name;
            this.exe = exe;
            this.args = args;
            this.cwd = cwd;
            this.port = port;
            this.healthPath = healthPath;
            this.env = env;
            this.timeoutMs = timeoutMs;
        }
    }

    private static final class ProcessRecord {
        String service = "";
        int pid;
        int port;
        String exe = "";
        String startedAt = "";
        long readyMs;

        ProcessRecord() {
        }

        ProcessRecord(String service, int pid, int port, String exe, String startedAt) {
            this.service = service;
            this.pid = pid;
            this.port = port;
            this.exe = exe;
            this.startedAt = startedAt;
        }
    }

    private static final class LauncherException extends RuntimeException {
        final String hint;
        /**
         * PLAN-0650: a security-policy refusal maps to exit 4 (user ruling Q-2) so a script can
         * tell "the secrets are wrong / the CP accepts factory defaults" from "a service did not
         * come up". Never set this for an ordinary startup failure.
         */
        final boolean security;

        LauncherException(String message, String hint) {
            this(message, hint, false);
        }

        LauncherException(String message, String hint, boolean security) {
            super(message);
            this.hint = hint;
            this.security = security;
        }
    }
}
