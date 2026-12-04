package com.cc01cc.p.xihe.cp.harness;

import org.junit.jupiter.api.Assumptions;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Path;
import java.util.List;

/** Test-only SQLite writer used to build tiny read-only adapter fixtures. */
final class HarnessSqliteFixture {

    private static final Linker LINKER = Linker.nativeLinker();

    private HarnessSqliteFixture() {
    }

    static void create(Path path, String... statements) throws Exception {
        try {
            createInternal(path, statements);
        } catch (Exception error) {
            throw error;
        } catch (Throwable error) {
            throw new IllegalStateException(error);
        }
    }

    private static void createInternal(Path path, String... statements) throws Throwable {
        Assumptions.assumeTrue(HarnessSqlite.available(),
                "SQLite native library is unavailable");
        SymbolLookup lookup = lookup();
        MethodHandle open = handle(lookup, "sqlite3_open_v2",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
        MethodHandle exec = handle(lookup, "sqlite3_exec",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS));
        MethodHandle close = handle(lookup, "sqlite3_close_v2",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
        MethodHandle error = handle(lookup, "sqlite3_errmsg",
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS));
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment handleOut = arena.allocate(ValueLayout.ADDRESS);
            int opened = (int) open.invoke(
                    arena.allocateFrom(path.toAbsolutePath().toString()), handleOut,
                    0x2 | 0x4 | 0x10000, MemorySegment.NULL);
            MemorySegment database = handleOut.get(ValueLayout.ADDRESS, 0);
            if (opened != 0) {
                throw new IllegalStateException("Could not create fixture SQLite: "
                        + message(error, database));
            }
            try {
                for (String statement : statements) {
                    int result = (int) exec.invoke(database,
                            arena.allocateFrom(statement), MemorySegment.NULL,
                            MemorySegment.NULL, MemorySegment.NULL);
                    if (result != 0) {
                        throw new IllegalStateException("Fixture SQL failed: "
                                + message(error, database));
                    }
                }
            } finally {
                close.invoke(database);
            }
        }
    }

    static String q(String value) {
        return "'" + (value == null ? "" : value.replace("'", "''")) + "'";
    }

    private static String message(MethodHandle error, MemorySegment database) throws Throwable {
        MemorySegment pointer = (MemorySegment) error.invoke(database);
        return pointer.address() == 0 ? "unknown"
                : pointer.reinterpret(4096).getString(0);
    }

    private static SymbolLookup lookup() {
        String os = System.getProperty("os.name", "").toLowerCase();
        List<String> candidates = os.contains("win")
                ? List.of("winsqlite3", "sqlite3")
                : List.of("libsqlite3.so.0", "libsqlite3.so", "sqlite3");
        for (String candidate : candidates) {
            try {
                SymbolLookup lookup = SymbolLookup.libraryLookup(candidate, Arena.global());
                if (lookup.find("sqlite3_open_v2").isPresent()) {
                    return lookup;
                }
            } catch (Throwable ignored) {
                // Try the next candidate.
            }
        }
        throw new IllegalStateException("SQLite native library is unavailable");
    }

    private static MethodHandle handle(
            SymbolLookup lookup, String name, FunctionDescriptor descriptor) {
        return LINKER.downcallHandle(lookup.find(name).orElseThrow(
                () -> new IllegalStateException("missing SQLite export: " + name)),
                descriptor);
    }
}
