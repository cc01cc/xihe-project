package com.cc01cc.p.xihe.cp.harness;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Bounded multi-frame zstd reader for DeepSeek Harness session logs.
 *
 * <p>DSH appends one independent zstd frame per event batch. The JDK has no
 * zstd API, so this bridge uses the platform native library (normally
 * {@code libzstd.so.1} on Linux and Git for Windows' {@code libzstd.dll}).
 * The library is optional: a missing native library only disables the DSH
 * adapter and never changes the importer into a fake/empty source.</p>
 */
final class HarnessZstd {

    private static final Linker LINKER = Linker.nativeLinker();
    private static final Library LIBRARY = Library.load();
    private static final int PREFIX_BYTES = 64 * 1024;
    private static final int RETRY_BYTES = 4 * 1024 * 1024;

    private HarnessZstd() {
    }

    static boolean available() {
        return LIBRARY.available();
    }

    static String unavailableReason() {
        return LIBRARY.reason();
    }

    static byte[] decompressAll(Path path, long maxCompressedBytes, long maxOutputBytes)
            throws IOException {
        requireSource(path);
        long size = Files.size(path);
        if (size > maxCompressedBytes) {
            throw new IOException("ZSTD_SOURCE_TOO_LARGE");
        }
        return decompress(Files.readAllBytes(path), maxOutputBytes, false);
    }

    static byte[] decompressFirstFrame(Path path, long maxOutputBytes) throws IOException {
        requireSource(path);
        long size = Files.size(path);
        IOException failure = null;
        for (int limit : new int[] {PREFIX_BYTES, RETRY_BYTES, (int) Math.min(size,
                Integer.MAX_VALUE)}) {
            byte[] input = readPrefix(path, Math.min((int) size, limit));
            try {
                return decompress(input, maxOutputBytes, true);
            } catch (IOException error) {
                failure = error;
                if (input.length >= size) {
                    break;
                }
            }
        }
        throw failure == null
                ? new IOException("ZSTD_FRAME_UNAVAILABLE") : failure;
    }

    /** Decompresses every concatenated frame and keeps frame boundaries. */
    static List<byte[]> decompressFrames(
            Path path, long maxCompressedBytes, long maxOutputBytes) throws IOException {
        requireSource(path);
        long size = Files.size(path);
        if (size > maxCompressedBytes) {
            throw new IOException("ZSTD_SOURCE_TOO_LARGE");
        }
        if (!LIBRARY.available()) {
            throw new IOException(LIBRARY.reason());
        }
        byte[] input = Files.readAllBytes(path);
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment source = arena.allocate(input.length);
            source.asSlice(0, input.length).copyFrom(MemorySegment.ofArray(input));
            List<byte[]> frames = new ArrayList<>();
            int offset = 0;
            long output = 0;
            while (offset < input.length) {
                long frameSize = (long) LIBRARY.frameSize.invoke(
                        source.asSlice(offset), input.length - offset);
                check(frameSize, "ZSTD_FRAME_SIZE_FAILED");
                if (frameSize <= 0 || offset + frameSize > input.length) {
                    throw new IOException("ZSTD_FRAME_BOUNDARY_INVALID");
                }
                byte[] frame = decompressFrame(
                        source.asSlice(offset), frameSize, maxOutputBytes);
                output += frame.length;
                if (output > maxOutputBytes) {
                    throw new IOException("ZSTD_OUTPUT_LIMIT");
                }
                frames.add(frame);
                offset += (int) frameSize;
            }
            return List.copyOf(frames);
        } catch (IOException error) {
            throw error;
        } catch (Throwable error) {
            throw new IOException("ZSTD_DECOMPRESS_FAILED", error);
        }
    }

    static byte[] decompressBytes(byte[] input, long maxOutputBytes) throws IOException {
        return decompress(input, maxOutputBytes, false);
    }

    /** Returns compressed frame ranges and their decompressed payloads. */
    static List<Frame> frames(byte[] input, long maxOutputBytes) throws IOException {
        if (!LIBRARY.available()) {
            throw new IOException(LIBRARY.reason());
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment source = arena.allocate(input.length);
            source.asSlice(0, input.length).copyFrom(MemorySegment.ofArray(input));
            List<Frame> frames = new ArrayList<>();
            int offset = 0;
            int frameNo = 1;
            long output = 0;
            while (offset < input.length) {
                long frameSize = (long) LIBRARY.frameSize.invoke(
                        source.asSlice(offset), input.length - offset);
                check(frameSize, "ZSTD_FRAME_SIZE_FAILED");
                if (frameSize <= 0 || offset + frameSize > input.length) {
                    throw new IOException("ZSTD_FRAME_BOUNDARY_INVALID");
                }
                byte[] compressed = new byte[(int) frameSize];
                System.arraycopy(input, offset, compressed, 0, (int) frameSize);
                byte[] uncompressed = decompressFrame(
                        source.asSlice(offset), frameSize, maxOutputBytes);
                output += uncompressed.length;
                if (output > maxOutputBytes) {
                    throw new IOException("ZSTD_OUTPUT_LIMIT");
                }
                frames.add(new Frame(frameNo++, offset, compressed, uncompressed));
                offset += (int) frameSize;
            }
            return List.copyOf(frames);
        } catch (IOException error) {
            throw error;
        } catch (Throwable error) {
            throw new IOException("ZSTD_DECOMPRESS_FAILED", error);
        }
    }

    record Frame(int frameNo, int byteOffset, byte[] compressed, byte[] uncompressed) {
    }

    private static byte[] decompress(byte[] input, long maxOutputBytes, boolean firstFrameOnly)
            throws IOException {
        if (!LIBRARY.available()) {
            throw new IOException(LIBRARY.reason());
        }
        if (input.length == 0) {
            throw new IOException("ZSTD_SOURCE_EMPTY");
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment source = arena.allocate(input.length);
            source.asSlice(0, input.length).copyFrom(MemorySegment.ofArray(input));
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            int offset = 0;
            while (offset < input.length) {
                long frameSize = (long) LIBRARY.frameSize.invoke(
                        source.asSlice(offset), input.length - offset);
                check(frameSize, "ZSTD_FRAME_SIZE_FAILED");
                if (frameSize <= 0 || offset + frameSize > input.length) {
                    throw new IOException("ZSTD_FRAME_BOUNDARY_INVALID");
                }
                byte[] frame = decompressFrame(
                        source.asSlice(offset), frameSize, maxOutputBytes);
                if (bytes.size() + frame.length > maxOutputBytes) {
                    throw new IOException("ZSTD_OUTPUT_LIMIT");
                }
                // DSH frames are concatenated JSONL batches. A frame can end
                // without a newline, so preserve the record boundary explicitly.
                if (bytes.size() > 0) {
                    bytes.write('\n');
                }
                bytes.write(frame);
                offset += (int) frameSize;
                if (firstFrameOnly) {
                    return frame;
                }
            }
            return bytes.toByteArray();
        } catch (IOException error) {
            throw error;
        } catch (Throwable error) {
            throw new IOException("ZSTD_DECOMPRESS_FAILED", error);
        }
    }

    private static byte[] decompressFrame(
            MemorySegment source, long frameSize, long maxOutputBytes) throws IOException {
        int initial = (int) Math.min(16L * 1024 * 1024, Math.max(1_024, maxOutputBytes));
        byte[] output = attempt(source, frameSize, initial);
        if (output != null) {
            return output;
        }
        if (initial >= maxOutputBytes) {
            throw new IOException("ZSTD_OUTPUT_LIMIT");
        }
        output = attempt(source, frameSize,
                (int) Math.min(maxOutputBytes, Integer.MAX_VALUE));
        if (output == null) {
            throw new IOException("ZSTD_DECOMPRESS_FAILED");
        }
        return output;
    }

    private static byte[] attempt(
            MemorySegment source, long frameSize, int capacity) throws IOException {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment output = arena.allocate(capacity);
            long size = (long) LIBRARY.decompress.invoke(
                    output, capacity, source, frameSize);
            if (isError(size)) {
                return null;
            }
            return output.asSlice(0, size).toArray(ValueLayout.JAVA_BYTE);
        } catch (IOException error) {
            throw error;
        } catch (Throwable error) {
            throw new IOException("ZSTD_DECOMPRESS_FAILED", error);
        }
    }

    private static void check(long code, String message) throws IOException {
        if (isError(code)) {
            throw new IOException(message);
        }
    }

    private static boolean isError(long code) throws IOException {
        try {
            return ((int) (long) LIBRARY.isError.invoke(code)) != 0;
        } catch (Throwable error) {
            throw new IOException("ZSTD_STATUS_CHECK_FAILED", error);
        }
    }

    private static byte[] readPrefix(Path path, int limit) throws IOException {
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            return input.readNBytes(limit);
        }
    }

    private static void requireSource(Path path) throws IOException {
        if (path == null || Files.isSymbolicLink(path)
                || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("ZSTD source is not a regular file");
        }
    }

    private record Library(
            boolean available,
            String reason,
            MethodHandle frameSize,
            MethodHandle decompress,
            MethodHandle isError) {

        static Library load() {
            for (String candidate : candidates()) {
                try {
                    SymbolLookup lookup = SymbolLookup.libraryLookup(candidate, Arena.global());
                    if (lookup.find("ZSTD_decompress").isEmpty()) {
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
            return new Library(false, "ZSTD_LIBRARY_UNAVAILABLE",
                    null, null, null);
        }

        private static Library create(SymbolLookup lookup) {
            try {
                return new Library(true, "",
                        handle(lookup, "ZSTD_findFrameCompressedSize",
                                FunctionDescriptor.of(ValueLayout.JAVA_LONG,
                                        ValueLayout.ADDRESS, ValueLayout.JAVA_LONG)),
                        handle(lookup, "ZSTD_decompress", FunctionDescriptor.of(
                                ValueLayout.JAVA_LONG, ValueLayout.ADDRESS,
                                ValueLayout.JAVA_LONG, ValueLayout.ADDRESS,
                                ValueLayout.JAVA_LONG)),
                        handle(lookup, "ZSTD_isError", FunctionDescriptor.of(
                                ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG)));
            } catch (Throwable error) {
                return new Library(false, "ZSTD_LIBRARY_INCOMPLETE",
                        null, null, null);
            }
        }

        private static MethodHandle handle(
                SymbolLookup lookup, String name, FunctionDescriptor descriptor) {
            return LINKER.downcallHandle(lookup.find(name).orElseThrow(
                    () -> new IllegalStateException("zstd missing export: " + name)),
                    descriptor);
        }

        private static List<String> candidates() {
            List<String> names = new ArrayList<>();
            String explicit = System.getenv("XIHE_ZSTD_LIBRARY");
            if (explicit != null && !explicit.isBlank()) {
                names.add(explicit.trim());
            }
            String os = System.getProperty("os.name", "").toLowerCase();
            if (os.contains("win")) {
                names.add("libzstd");
                names.add("zstd");
                names.add("C:\\Program Files\\Git\\mingw64\\bin\\libzstd.dll");
                names.add("C:\\Program Files\\Git\\mingw64\\libexec\\git-core\\libzstd.dll");
            } else {
                names.add("libzstd.so.1");
                names.add("libzstd.so");
            }
            return List.copyOf(names);
        }
    }
}
