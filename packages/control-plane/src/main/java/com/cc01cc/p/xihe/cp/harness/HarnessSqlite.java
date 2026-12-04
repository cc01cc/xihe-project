package com.cc01cc.p.xihe.cp.harness;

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
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Read-only SQLite access through the platform's in-box native library.
 *
 * <p>CP deliberately does not add a JDBC SQLite driver for an importer that
 * only needs bounded reads. Windows ships {@code winsqlite3.dll}; Linux
 * distributions normally ship {@code libsqlite3.so.0}. The FFM bridge keeps
 * the importer dependency-free and the connection is opened with
 * {@code SQLITE_OPEN_READONLY}, so source stores cannot be mutated.</p>
 */
final class HarnessSqlite {

    private static final Linker LINKER = Linker.nativeLinker();
    private static final Library LIBRARY = Library.load();
    private static final int OK = 0;
    private static final int ROW = 100;
    private static final int DONE = 101;
    private static final int TYPE_INTEGER = 1;
    private static final int TYPE_FLOAT = 2;
    private static final int TYPE_TEXT = 3;
    private static final int TYPE_BLOB = 4;
    private static final int TYPE_NULL = 5;
    private static final int OPEN_READONLY = 0x00000001;

    private HarnessSqlite() {
    }

    static boolean available() {
        return LIBRARY.available();
    }

    static String unavailableReason() {
        return LIBRARY.reason();
    }

    static Database openReadOnly(Path path) throws IOException {
        if (!LIBRARY.available()) {
            throw new IOException(LIBRARY.reason());
        }
        if (path == null) {
            throw new IOException("SQLite source path is empty");
        }
        Path absolute = path.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(absolute)
                || !Files.isRegularFile(absolute, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("SQLite source is not a regular file");
        }
        return LIBRARY.open(absolute);
    }

    static final class Database implements AutoCloseable {

        private final Library library;
        private final MemorySegment handle;
        private boolean closed;

        private Database(Library library, MemorySegment handle) {
            this.library = library;
            this.handle = handle;
        }

        List<Map<String, Object>> query(String sql, Object... parameters) throws IOException {
            if (closed) {
                throw new IOException("SQLite connection is closed");
            }
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment statementOut = arena.allocate(ValueLayout.ADDRESS);
                int result = library.prepare(handle, arena.allocateFrom(sql), statementOut);
                if (result != OK) {
                    throw failure("SQLite prepare failed");
                }
                MemorySegment statement = statementOut.get(ValueLayout.ADDRESS, 0);
                try {
                    bind(statement, parameters, arena);
                    List<Map<String, Object>> rows = new ArrayList<>();
                    while ((result = library.step(statement)) == ROW) {
                        rows.add(readRow(statement));
                    }
                    if (result != DONE) {
                        throw failure("SQLite step failed");
                    }
                    return List.copyOf(rows);
                } finally {
                    library.finalizeStatement(statement);
                }
            } catch (IOException error) {
                throw error;
            } catch (Throwable error) {
                throw new IOException("SQLite read failed", error);
            }
        }

        private void bind(MemorySegment statement, Object[] parameters, Arena arena)
                throws Throwable {
            if (parameters == null) {
                return;
            }
            for (int index = 0; index < parameters.length; index++) {
                Object value = parameters[index];
                int position = index + 1;
                int result;
                if (value == null) {
                    result = library.bindNull(statement, position);
                } else if (value instanceof Integer || value instanceof Long) {
                    result = library.bindLong(
                            statement, position, ((Number) value).longValue());
                } else if (value instanceof Number number) {
                    result = library.bindDouble(statement, position, number.doubleValue());
                } else {
                    MemorySegment text = arena.allocateFrom(String.valueOf(value));
                    result = library.bindText(statement, position, text);
                }
                if (result != OK) {
                    throw failure("SQLite bind failed");
                }
            }
        }

        private Map<String, Object> readRow(MemorySegment statement) throws Throwable {
            int columns = library.columnCount(statement);
            Map<String, Object> row = new LinkedHashMap<>();
            for (int index = 0; index < columns; index++) {
                String name = columnName(statement, index);
                int type = library.columnType(statement, index);
                Object value = switch (type) {
                    case TYPE_NULL -> null;
                    case TYPE_INTEGER -> library.columnLong(statement, index);
                    case TYPE_FLOAT -> library.columnDouble(statement, index);
                    case TYPE_TEXT -> columnText(statement, index);
                    case TYPE_BLOB -> columnBlob(statement, index);
                    default -> null;
                };
                row.put(name, value);
            }
            return row;
        }

        private String columnName(MemorySegment statement, int index) throws Throwable {
            MemorySegment pointer = library.columnName(statement, index);
            return pointer.address() == 0 ? "" : pointer.reinterpret(256).getString(0);
        }

        private String columnText(MemorySegment statement, int index) throws Throwable {
            MemorySegment pointer = library.columnText(statement, index);
            if (pointer.address() == 0) {
                return "";
            }
            int bytes = library.columnBytes(statement, index);
            if (bytes <= 0) {
                return "";
            }
            return new String(pointer.reinterpret(bytes).toArray(ValueLayout.JAVA_BYTE),
                    StandardCharsets.UTF_8);
        }

        private byte[] columnBlob(MemorySegment statement, int index) throws Throwable {
            MemorySegment pointer = library.columnBlob(statement, index);
            int bytes = library.columnBytes(statement, index);
            if (pointer.address() == 0 || bytes <= 0) {
                return new byte[0];
            }
            return pointer.reinterpret(bytes).toArray(ValueLayout.JAVA_BYTE);
        }

        private IOException failure(String prefix) throws Throwable {
            MemorySegment message = library.errorMessage(handle);
            String detail = message.address() == 0 ? "unknown"
                    : message.reinterpret(4096).getString(0);
            return new IOException(prefix + ": " + detail);
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            library.close(handle);
        }
    }

    private static final class Library {

        private final boolean available;
        private final String reason;
        private final MethodHandle openHandle;
        private final MethodHandle closeHandle;
        private final MethodHandle busyTimeoutHandle;
        private final MethodHandle prepareHandle;
        private final MethodHandle bindTextHandle;
        private final MethodHandle bindLongHandle;
        private final MethodHandle bindDoubleHandle;
        private final MethodHandle bindNullHandle;
        private final MethodHandle stepHandle;
        private final MethodHandle columnCountHandle;
        private final MethodHandle columnNameHandle;
        private final MethodHandle columnTypeHandle;
        private final MethodHandle columnTextHandle;
        private final MethodHandle columnBytesHandle;
        private final MethodHandle columnLongHandle;
        private final MethodHandle columnDoubleHandle;
        private final MethodHandle columnBlobHandle;
        private final MethodHandle finalizeHandle;
        private final MethodHandle errorMessageHandle;

        private Library(
                boolean available,
                String reason,
                MethodHandle openHandle,
                MethodHandle closeHandle,
                MethodHandle busyTimeoutHandle,
                MethodHandle prepareHandle,
                MethodHandle bindTextHandle,
                MethodHandle bindLongHandle,
                MethodHandle bindDoubleHandle,
                MethodHandle bindNullHandle,
                MethodHandle stepHandle,
                MethodHandle columnCountHandle,
                MethodHandle columnNameHandle,
                MethodHandle columnTypeHandle,
                MethodHandle columnTextHandle,
                MethodHandle columnBytesHandle,
                MethodHandle columnLongHandle,
                MethodHandle columnDoubleHandle,
                MethodHandle columnBlobHandle,
                MethodHandle finalizeHandle,
                MethodHandle errorMessageHandle) {
            this.available = available;
            this.reason = reason;
            this.openHandle = openHandle;
            this.closeHandle = closeHandle;
            this.busyTimeoutHandle = busyTimeoutHandle;
            this.prepareHandle = prepareHandle;
            this.bindTextHandle = bindTextHandle;
            this.bindLongHandle = bindLongHandle;
            this.bindDoubleHandle = bindDoubleHandle;
            this.bindNullHandle = bindNullHandle;
            this.stepHandle = stepHandle;
            this.columnCountHandle = columnCountHandle;
            this.columnNameHandle = columnNameHandle;
            this.columnTypeHandle = columnTypeHandle;
            this.columnTextHandle = columnTextHandle;
            this.columnBytesHandle = columnBytesHandle;
            this.columnLongHandle = columnLongHandle;
            this.columnDoubleHandle = columnDoubleHandle;
            this.columnBlobHandle = columnBlobHandle;
            this.finalizeHandle = finalizeHandle;
            this.errorMessageHandle = errorMessageHandle;
        }

        boolean available() {
            return available;
        }

        String reason() {
            return reason;
        }

        int prepare(MemorySegment database, MemorySegment sql, MemorySegment statement)
                throws Throwable {
            return (int) prepareHandle.invoke(database, sql, -1, statement, MemorySegment.NULL);
        }

        int bindText(MemorySegment statement, int index, MemorySegment text) throws Throwable {
            return (int) bindTextHandle.invoke(
                    statement, index, text, -1, MemorySegment.NULL);
        }

        int bindLong(MemorySegment statement, int index, long value) throws Throwable {
            return (int) bindLongHandle.invoke(statement, index, value);
        }

        int bindDouble(MemorySegment statement, int index, double value) throws Throwable {
            return (int) bindDoubleHandle.invoke(statement, index, value);
        }

        int bindNull(MemorySegment statement, int index) throws Throwable {
            return (int) bindNullHandle.invoke(statement, index);
        }

        int step(MemorySegment statement) throws Throwable {
            return (int) stepHandle.invoke(statement);
        }

        int columnCount(MemorySegment statement) throws Throwable {
            return (int) columnCountHandle.invoke(statement);
        }

        MemorySegment columnName(MemorySegment statement, int index) throws Throwable {
            return (MemorySegment) columnNameHandle.invoke(statement, index);
        }

        int columnType(MemorySegment statement, int index) throws Throwable {
            return (int) columnTypeHandle.invoke(statement, index);
        }

        MemorySegment columnText(MemorySegment statement, int index) throws Throwable {
            return (MemorySegment) columnTextHandle.invoke(statement, index);
        }

        int columnBytes(MemorySegment statement, int index) throws Throwable {
            return (int) columnBytesHandle.invoke(statement, index);
        }

        long columnLong(MemorySegment statement, int index) throws Throwable {
            return (long) columnLongHandle.invoke(statement, index);
        }

        double columnDouble(MemorySegment statement, int index) throws Throwable {
            return (double) columnDoubleHandle.invoke(statement, index);
        }

        MemorySegment columnBlob(MemorySegment statement, int index) throws Throwable {
            return (MemorySegment) columnBlobHandle.invoke(statement, index);
        }

        void finalizeStatement(MemorySegment statement) throws Throwable {
            finalizeHandle.invoke(statement);
        }

        MemorySegment errorMessage(MemorySegment database) throws Throwable {
            return (MemorySegment) errorMessageHandle.invoke(database);
        }

        static Library load() {
            for (String candidate : candidates()) {
                try {
                    SymbolLookup lookup = SymbolLookup.libraryLookup(candidate, Arena.global());
                    if (lookup.find("sqlite3_open_v2").isEmpty()) {
                        continue;
                    }
                    Library library = create(lookup);
                    if (library.available()) {
                        return library;
                    }
                } catch (Throwable ignored) {
                    // Try the next platform-specific library name.
                }
            }
            return new Library(false, "SQLITE_LIBRARY_UNAVAILABLE",
                    null, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null);
        }

        private static Library create(SymbolLookup lookup) {
            try {
                return new Library(true, "",
                        handle(lookup, "sqlite3_open_v2", FunctionDescriptor.of(
                                ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                                ValueLayout.JAVA_INT, ValueLayout.ADDRESS)),
                        handle(lookup, "sqlite3_close_v2", FunctionDescriptor.of(
                                ValueLayout.JAVA_INT, ValueLayout.ADDRESS)),
                        handle(lookup, "sqlite3_busy_timeout", FunctionDescriptor.of(
                                ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)),
                        handle(lookup, "sqlite3_prepare_v2", FunctionDescriptor.of(
                                ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                                ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS)),
                        handle(lookup, "sqlite3_bind_text", FunctionDescriptor.of(
                                ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                                ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS)),
                        handle(lookup, "sqlite3_bind_int64", FunctionDescriptor.of(
                                ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                                ValueLayout.JAVA_LONG)),
                        handle(lookup, "sqlite3_bind_double", FunctionDescriptor.of(
                                ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                                ValueLayout.JAVA_DOUBLE)),
                        handle(lookup, "sqlite3_bind_null", FunctionDescriptor.of(
                                ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)),
                        handle(lookup, "sqlite3_step", FunctionDescriptor.of(
                                ValueLayout.JAVA_INT, ValueLayout.ADDRESS)),
                        handle(lookup, "sqlite3_column_count", FunctionDescriptor.of(
                                ValueLayout.JAVA_INT, ValueLayout.ADDRESS)),
                        handle(lookup, "sqlite3_column_name", FunctionDescriptor.of(
                                ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)),
                        handle(lookup, "sqlite3_column_type", FunctionDescriptor.of(
                                ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)),
                        handle(lookup, "sqlite3_column_text", FunctionDescriptor.of(
                                ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)),
                        handle(lookup, "sqlite3_column_bytes", FunctionDescriptor.of(
                                ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)),
                        handle(lookup, "sqlite3_column_int64", FunctionDescriptor.of(
                                ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)),
                        handle(lookup, "sqlite3_column_double", FunctionDescriptor.of(
                                ValueLayout.JAVA_DOUBLE, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)),
                        handle(lookup, "sqlite3_column_blob", FunctionDescriptor.of(
                                ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)),
                        handle(lookup, "sqlite3_finalize", FunctionDescriptor.of(
                                ValueLayout.JAVA_INT, ValueLayout.ADDRESS)),
                        handle(lookup, "sqlite3_errmsg", FunctionDescriptor.of(
                                ValueLayout.ADDRESS, ValueLayout.ADDRESS)));
            } catch (Throwable error) {
                return new Library(false, "SQLITE_LIBRARY_INCOMPLETE",
                        null, null, null, null, null, null, null, null, null,
                        null, null, null, null, null, null, null, null, null, null);
            }
        }

        private Database open(Path path) throws IOException {
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment handleOut = arena.allocate(ValueLayout.ADDRESS);
                int result = (int) openHandle.invoke(
                        arena.allocateFrom(path.toString()), handleOut, OPEN_READONLY,
                        MemorySegment.NULL);
                MemorySegment handle = handleOut.get(ValueLayout.ADDRESS, 0);
                if (result != OK) {
                    String detail = error(handle);
                    close(handle);
                    throw new IOException("Could not open SQLite source: " + detail);
                }
                busyTimeoutHandle.invoke(handle, 3_000);
                return new Database(this, handle);
            } catch (IOException error) {
                throw error;
            } catch (Throwable error) {
                throw new IOException("Could not open SQLite source", error);
            }
        }

        private String error(MemorySegment handle) {
            try {
                if (handle == null || handle.address() == 0) {
                    return "unknown";
                }
                MemorySegment message = (MemorySegment) errorMessageHandle.invoke(handle);
                return message.address() == 0 ? "unknown"
                        : message.reinterpret(4096).getString(0);
            } catch (Throwable ignored) {
                return "unknown";
            }
        }

        private void close(MemorySegment handle) {
            try {
                if (handle != null && handle.address() != 0) {
                    closeHandle.invoke(handle);
                }
            } catch (Throwable ignored) {
                // Closing is best effort after a failed open.
            }
        }

        private static MethodHandle handle(
                SymbolLookup lookup, String name, FunctionDescriptor descriptor) {
            Optional<MemorySegment> symbol = lookup.find(name);
            if (symbol.isEmpty()) {
                throw new IllegalStateException("SQLite missing export: " + name);
            }
            return LINKER.downcallHandle(symbol.get(), descriptor);
        }

        private static List<String> candidates() {
            List<String> names = new ArrayList<>();
            String explicit = System.getenv("XIHE_SQLITE_LIBRARY");
            if (explicit != null && !explicit.isBlank()) {
                names.add(explicit.trim());
            }
            String os = System.getProperty("os.name", "").toLowerCase();
            if (os.contains("win")) {
                names.add("winsqlite3");
                names.add("sqlite3");
            } else {
                names.add("libsqlite3.so.0");
                names.add("libsqlite3.so");
                names.add("sqlite3");
            }
            return List.copyOf(names);
        }
    }
}
