package com.cc01cc.xihe.pkg;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal manager state store backed by Windows' in-box winsqlite3.dll.
 *
 * <p>D-2001 keeps recoverable management state out of instance.json. The packaged product has no
 * Node or JDBC driver requirement, and Windows 10/11 ships winsqlite3.dll, so the launcher uses the
 * JDK FFM API instead of adding a second runtime or a bundled native driver. The database is
 * intentionally small: one row per instance plus an append-only audit trail.</p>
 */
final class ManagerState {

    private static final Linker LINKER = Linker.nativeLinker();
    private static final SymbolLookup SQLITE = SymbolLookup.libraryLookup("winsqlite3", Arena.global());
    private static final SymbolLookup KERNEL32 = SymbolLookup.libraryLookup("kernel32", Arena.global());
    private static final MethodHandle OPEN = handle("sqlite3_open",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
    private static final MethodHandle CLOSE = handle("sqlite3_close",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
    private static final MethodHandle EXEC = handle("sqlite3_exec",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
    private static final MethodHandle PREPARE = handle("sqlite3_prepare_v2",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
    private static final MethodHandle STEP = handle("sqlite3_step",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
    private static final MethodHandle COLUMN_TEXT = handle("sqlite3_column_text",
            FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
    private static final MethodHandle FINALIZE = handle("sqlite3_finalize",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
    private static final MethodHandle ERRMSG = handle("sqlite3_errmsg",
            FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS));
    private static final MethodHandle CHANGES = handle("sqlite3_changes",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
    private static final MethodHandle PROCESS_ID_TO_SESSION_ID;

    static {
        try {
            PROCESS_ID_TO_SESSION_ID = LINKER.downcallHandle(
                    KERNEL32.find("ProcessIdToSessionId")
                            .orElseThrow(() -> new IllegalStateException(
                                    "kernel32 missing export: ProcessIdToSessionId")),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.ADDRESS));
        } catch (RuntimeException error) {
            throw new ExceptionInInitializerError(error);
        }
    }

    private static final int ROW = 100;
    private static final int DONE = 101;

    private final Path dbPath;

    ManagerState(Path dbPath) {
        this.dbPath = dbPath.toAbsolutePath().normalize();
        try {
            Files.createDirectories(this.dbPath.getParent());
        } catch (IOException error) {
            throw new IllegalStateException("无法创建 manager 状态目录：" + this.dbPath.getParent()
                    + "（确认 LOCALAPPDATA 可写；manager 状态不能放安装目录）", error);
        }
        exec("PRAGMA busy_timeout=5000;");
        exec("PRAGMA journal_mode=WAL;");
        exec("PRAGMA synchronous=FULL;");
        exec("""
                CREATE TABLE IF NOT EXISTS instances (
                  instance_id TEXT PRIMARY KEY,
                  slug TEXT NOT NULL UNIQUE,
                  display_name TEXT NOT NULL,
                  auto_start INTEGER NOT NULL,
                  desired_state TEXT NOT NULL,
                  last_exit TEXT,
                  revision INTEGER NOT NULL,
                  created_at TEXT NOT NULL,
                  updated_at TEXT NOT NULL,
                  data_root TEXT NOT NULL UNIQUE,
                  purpose TEXT NOT NULL,
                  app_version TEXT NOT NULL,
                  pg_version TEXT NOT NULL,
                  node_version TEXT NOT NULL,
                  mxc_version TEXT NOT NULL,
                  db_schema_version TEXT NOT NULL,
                  git_commit TEXT NOT NULL,
                  stack_id TEXT NOT NULL,
                  database_name TEXT NOT NULL,
                  runtime_cache_root TEXT NOT NULL,
                  browser_origins TEXT NOT NULL,
                  manifest_sha256 TEXT NOT NULL
                );
                """);
        exec("""
                CREATE TABLE IF NOT EXISTS instance_audit (
                  id INTEGER PRIMARY KEY AUTOINCREMENT,
                  instance_id TEXT NOT NULL,
                  actor TEXT NOT NULL,
                  at TEXT NOT NULL,
                  before_hash TEXT,
                  after_hash TEXT,
                  reason TEXT NOT NULL
                );
                """);
    }

    static Path defaultDbPath() {
        String explicit = System.getenv("XIHE_MANAGER_DB");
        if (explicit != null && !explicit.isBlank()) {
            return Path.of(explicit.trim()).toAbsolutePath().normalize();
        }
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData != null && !localAppData.isBlank()) {
            return Path.of(localAppData).resolve("Xihe").resolve("manager").resolve("manager.db");
        }
        return Path.of(System.getProperty("user.home", "."))
                .resolve(".xihe").resolve("manager").resolve("manager.db");
    }

    Path path() {
        return dbPath;
    }

    State get(String instanceId) {
        List<State> rows = query("SELECT " + State.COLUMNS + " FROM instances WHERE instance_id="
                + q(instanceId));
        return rows.isEmpty() ? null : rows.get(0);
    }

    State getByDataRoot(Path dataRoot) {
        List<State> rows = query("SELECT " + State.COLUMNS + " FROM instances WHERE data_root="
                + q(portable(dataRoot)));
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<State> list() {
        return query("SELECT " + State.COLUMNS + " FROM instances ORDER BY slug");
    }

    /**
     * Writes one manager row with optimistic concurrency. {@code expectedRevision == null} inserts
     * a new row; otherwise the UPDATE only succeeds when the stored revision still matches.
     */
    void put(State state, Long expectedRevision) {
        String values = "("
                + q(state.instanceId()) + "," + q(state.slug()) + "," + q(state.displayName()) + ","
                + (state.autoStart() ? 1 : 0) + "," + q(state.desiredState()) + ","
                + nullable(state.lastExit()) + "," + state.revision() + ","
                + q(state.createdAt()) + "," + q(state.updatedAt()) + "," + q(state.dataRoot()) + ","
                + q(state.purpose()) + "," + q(state.appVersion()) + "," + q(state.pgVersion()) + ","
                + q(state.nodeVersion()) + "," + q(state.mxcVersion()) + ","
                + q(state.dbSchemaVersion()) + "," + q(state.gitCommit()) + "," + q(state.stackId()) + ","
                + q(state.databaseName()) + "," + q(portable(state.runtimeCacheRoot())) + ","
                + q(String.join("\n", state.browserOrigins())) + "," + q(state.manifestSha256()) + ")";
        String sql;
        if (expectedRevision == null) {
            sql = "INSERT INTO instances (" + State.COLUMNS + ") VALUES " + values;
        } else {
            List<String> assignments = new ArrayList<>();
            for (String column : State.COLUMNS.split(",")) {
                String trimmed = column.trim();
                if (!"instance_id".equals(trimmed)) {
                    assignments.add(trimmed + "=" + valueAt(values, trimmed));
                }
            }
            sql = "UPDATE instances SET " + String.join(",", assignments)
                    + " WHERE instance_id=" + q(state.instanceId())
                    + " AND revision=" + expectedRevision;
        }
        int changed = execChanges(sql);
        if (changed != 1) {
            throw new IllegalStateException("manager state revision conflict for " + state.instanceId()
                    + " (expected revision " + expectedRevision + ", changed=" + changed + ")");
        }
    }

    void delete(String instanceId) {
        exec("DELETE FROM instances WHERE instance_id=" + q(instanceId));
    }

    void audit(String instanceId, String actor, String beforeHash, String afterHash, String reason) {
        exec("INSERT INTO instance_audit(instance_id,actor,at,before_hash,after_hash,reason) VALUES("
                + q(instanceId) + "," + q(actor) + "," + q(Instant.now().toString()) + ","
                + nullable(beforeHash) + "," + nullable(afterHash) + "," + q(reason) + ")");
    }

    private static String portable(Path path) {
        return path == null ? "" : path.toString().replace('\\', '/');
    }

    private List<State> query(String sql) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment db = open(arena);
            try {
                MemorySegment statement = arena.allocate(ValueLayout.ADDRESS);
                int prepared = (int) PREPARE.invoke(db, arena.allocateFrom(sql), -1, statement,
                        MemorySegment.NULL);
                if (prepared != 0) {
                    throw failure(db, "manager SQL prepare failed");
                }
                MemorySegment stmt = statement.get(ValueLayout.ADDRESS, 0);
                List<State> states = new ArrayList<>();
                try {
                    while (true) {
                        int step = (int) STEP.invoke(stmt);
                        if (step == DONE) {
                            return states;
                        }
                        if (step != ROW) {
                            throw failure(db, "manager SQL step failed");
                        }
                        List<String> values = new ArrayList<>();
                        for (int i = 0; i < State.COLUMNS.split(",").length; i++) {
                            MemorySegment text = (MemorySegment) COLUMN_TEXT.invoke(stmt, i);
                            values.add(text.address() == 0 ? null
                                    : text.reinterpret(65_536).getString(0));
                        }
                        states.add(State.from(values));
                    }
                } finally {
                    FINALIZE.invoke(stmt);
                }
            } finally {
                CLOSE.invoke(db);
            }
        } catch (RuntimeException error) {
            throw error;
        } catch (Throwable error) {
            throw new IllegalStateException("manager SQLite 查询失败：" + error
                    + "（确认 Windows winsqlite3.dll 可用，且 manager.db 未被占用）", error);
        }
    }

    private void exec(String sql) {
        execChanges(sql);
    }

    private int execChanges(String sql) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment db = open(arena);
            try {
                int code = (int) EXEC.invoke(db, arena.allocateFrom(sql), MemorySegment.NULL,
                        MemorySegment.NULL, MemorySegment.NULL);
                if (code != 0) {
                    throw failure(db, "manager SQL exec failed");
                }
                return (int) CHANGES.invoke(db);
            } finally {
                CLOSE.invoke(db);
            }
        } catch (RuntimeException error) {
            throw error;
        } catch (Throwable error) {
            throw new IllegalStateException("manager SQLite 写入失败：" + error
                    + "（确认 Windows winsqlite3.dll 可用，且 manager.db 未被占用）", error);
        }
    }

    private MemorySegment open(Arena arena) throws Throwable {
        MemorySegment dbPointer = arena.allocate(ValueLayout.ADDRESS);
        int code = (int) OPEN.invoke(arena.allocateFrom(dbPath.toString()), dbPointer);
        if (code != 0) {
            throw new IllegalStateException("无法打开 manager SQLite：" + dbPath
                    + "（确认目录可写且 winsqlite3.dll 存在）");
        }
        return dbPointer.get(ValueLayout.ADDRESS, 0);
    }

    private IllegalStateException failure(MemorySegment db, String prefix) throws Throwable {
        MemorySegment message = (MemorySegment) ERRMSG.invoke(db);
        String detail = message.address() == 0 ? "unknown"
                : message.reinterpret(65_536).getString(0);
        return new IllegalStateException(prefix + "：" + detail + "（检查 manager.db 和 winsqlite3.dll）");
    }

    private static MethodHandle handle(String name, FunctionDescriptor descriptor) {
        return LINKER.downcallHandle(SQLITE.find(name)
                .orElseThrow(() -> new IllegalStateException("winsqlite3 missing export: " + name)),
                descriptor);
    }

    private static String q(String value) {
        return "'" + (value == null ? "" : value.replace("'", "''")) + "'";
    }

    private static String nullable(String value) {
        return value == null || value.isBlank() ? "NULL" : q(value);
    }

    static int sessionId() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment out = arena.allocate(ValueLayout.JAVA_INT);
            int ok = (int) PROCESS_ID_TO_SESSION_ID.invoke((int) ProcessHandle.current().pid(), out);
            return ok == 0 ? -1 : out.get(ValueLayout.JAVA_INT, 0);
        } catch (RuntimeException error) {
            throw error;
        } catch (Throwable error) {
            return -1;
        }
    }

    /*
     * The row values are assembled once above so INSERT and UPDATE cannot disagree. The tiny
     * parser here maps a column back to its value; all values are SQL literals, never raw input.
     */
    private static String valueAt(String values, String column) {
        String[] parts = splitLiteralTuple(values);
        List<String> columns = List.of(State.COLUMNS.split(","));
        int index = columns.indexOf(column);
        if (index < 0 || index >= parts.length) {
            throw new IllegalStateException("manager column not found: " + column);
        }
        return parts[index];
    }

    private static String[] splitLiteralTuple(String values) {
        String body = values.substring(1, values.length() - 1);
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '\'') {
                quoted = !quoted;
                current.append(c);
            } else if (c == ',' && !quoted) {
                parts.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        parts.add(current.toString());
        return parts.toArray(String[]::new);
    }

    record State(
            String instanceId,
            String slug,
            String displayName,
            boolean autoStart,
            String desiredState,
            String lastExit,
            long revision,
            String createdAt,
            String updatedAt,
            String dataRoot,
            String purpose,
            String appVersion,
            String pgVersion,
            String nodeVersion,
            String mxcVersion,
            String dbSchemaVersion,
            String gitCommit,
            String stackId,
            String databaseName,
            Path runtimeCacheRoot,
            List<String> browserOrigins,
            String manifestSha256) {

        static final String COLUMNS = "instance_id,slug,display_name,auto_start,desired_state,last_exit,"
                + "revision,created_at,updated_at,data_root,purpose,app_version,pg_version,node_version,"
                + "mxc_version,db_schema_version,git_commit,stack_id,database_name,runtime_cache_root,"
                + "browser_origins,manifest_sha256";

        static State from(List<String> v) {
            return new State(v.get(0), v.get(1), v.get(2), "1".equals(v.get(3)), v.get(4), v.get(5),
                    Long.parseLong(v.get(6)), v.get(7), v.get(8), v.get(9), v.get(10), v.get(11),
                    v.get(12), v.get(13), v.get(14), v.get(15), v.get(16), v.get(17), v.get(18),
                    v.get(19) == null || v.get(19).isBlank()
                            ? Path.of(System.getProperty("java.io.tmpdir")).resolve("xihe-runtimes")
                            : Path.of(v.get(19)),
                    v.get(20) == null || v.get(20).isBlank()
                            ? List.of() : List.of(v.get(20).split("\\n")), v.get(21));
        }
    }
}
