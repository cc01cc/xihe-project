package com.cc01cc.p.xihe.cp.harness;

import org.junit.jupiter.api.Assumptions;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;

/** Test-only zstd compressor used to build multi-frame DSH fixtures. */
final class HarnessZstdFixture {

    private static final Linker LINKER = Linker.nativeLinker();

    private HarnessZstdFixture() {
    }

    static byte[] compress(byte[] input) throws Throwable {
        Assumptions.assumeTrue(HarnessZstd.available(), "zstd native library is unavailable");
        SymbolLookup lookup = lookup();
        MethodHandle bound = handle(lookup, "ZSTD_compressBound",
                FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG));
        MethodHandle compress = handle(lookup, "ZSTD_compress",
                FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS,
                        ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_INT));
        long capacity = (long) bound.invoke((long) input.length);
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment source = arena.allocate(input.length);
            source.asSlice(0, input.length).copyFrom(MemorySegment.ofArray(input));
            MemorySegment output = arena.allocate(capacity);
            long size = (long) compress.invoke(
                    output, capacity, source, input.length, 3);
            if (size <= 0 || size > capacity) {
                throw new IllegalStateException("zstd fixture compression failed");
            }
            return output.asSlice(0, size).toArray(ValueLayout.JAVA_BYTE);
        }
    }

    static void write(Path path, String... lines) throws Throwable {
        Files.createDirectories(path.getParent());
        byte[] first = compress(lines[0].getBytes(java.nio.charset.StandardCharsets.UTF_8));
        byte[] rest = compress(String.join("\n", java.util.Arrays.copyOfRange(
                lines, 1, lines.length)).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        byte[] all = new byte[first.length + rest.length];
        System.arraycopy(first, 0, all, 0, first.length);
        System.arraycopy(rest, 0, all, first.length, rest.length);
        Files.write(path, all);
    }

    private static SymbolLookup lookup() {
        String os = System.getProperty("os.name", "").toLowerCase();
        java.util.List<String> candidates = os.contains("win")
                ? java.util.List.of("libzstd", "zstd",
                        "C:\\Program Files\\Git\\mingw64\\bin\\libzstd.dll",
                        "C:\\Program Files\\Git\\mingw64\\libexec\\git-core\\libzstd.dll")
                : java.util.List.of("libzstd.so.1", "libzstd.so");
        for (String candidate : candidates) {
            try {
                SymbolLookup lookup = SymbolLookup.libraryLookup(candidate, Arena.global());
                if (lookup.find("ZSTD_compress").isPresent()) {
                    return lookup;
                }
            } catch (Throwable ignored) {
                // Try the next candidate.
            }
        }
        throw new IllegalStateException("zstd native library is unavailable");
    }

    private static MethodHandle handle(
            SymbolLookup lookup, String name, FunctionDescriptor descriptor) {
        return LINKER.downcallHandle(lookup.find(name).orElseThrow(
                () -> new IllegalStateException("missing zstd export: " + name)),
                descriptor);
    }
}
