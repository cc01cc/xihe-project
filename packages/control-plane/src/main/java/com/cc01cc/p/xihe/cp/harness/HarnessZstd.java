package com.cc01cc.p.xihe.cp.harness;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdInputStream;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Bounded multi-frame zstd reader for DeepSeek Harness session logs.
 *
 * <p>DSH appends one independent zstd frame per event batch. zstd-jni ships
 * its own Windows/Linux natives in the application jar, so this class never
 * probes host libraries or assumes that Git for Windows is installed.</p>
 */
final class HarnessZstd {

    private static final int PREFIX_BYTES = 64 * 1024;
    private static final int RETRY_BYTES = 4 * 1024 * 1024;
    private static final int BUFFER_BYTES = 8 * 1024;

    private HarnessZstd() {
    }

    static boolean available() {
        try {
            Zstd.defaultCompressionLevel();
            return true;
        } catch (Throwable error) {
            return false;
        }
    }

    static String unavailableReason() {
        return "ZSTD_LIBRARY_UNAVAILABLE";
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
        requireAvailable();
        requireSource(path);
        long size = Files.size(path);
        if (size > maxCompressedBytes) {
            throw new IOException("ZSTD_SOURCE_TOO_LARGE");
        }
        byte[] input = Files.readAllBytes(path);
        List<byte[]> frames = new ArrayList<>();
        int offset = 0;
        long output = 0;
        while (offset < input.length) {
            int frameSize = frameSize(input, offset);
            byte[] frame = decompressFrame(input, offset, frameSize, maxOutputBytes);
            output += frame.length;
            if (output > maxOutputBytes) {
                throw new IOException("ZSTD_OUTPUT_LIMIT");
            }
            frames.add(frame);
            offset += frameSize;
        }
        return List.copyOf(frames);
    }

    static byte[] decompressBytes(byte[] input, long maxOutputBytes) throws IOException {
        return decompress(input, maxOutputBytes, false);
    }

    /** Returns compressed frame ranges and their decompressed payloads. */
    static List<Frame> frames(byte[] input, long maxOutputBytes) throws IOException {
        requireAvailable();
        List<Frame> frames = new ArrayList<>();
        int offset = 0;
        int frameNo = 1;
        long output = 0;
        while (offset < input.length) {
            int frameSize = frameSize(input, offset);
            byte[] compressed = new byte[frameSize];
            System.arraycopy(input, offset, compressed, 0, frameSize);
            byte[] uncompressed = decompressFrame(input, offset, frameSize, maxOutputBytes);
            output += uncompressed.length;
            if (output > maxOutputBytes) {
                throw new IOException("ZSTD_OUTPUT_LIMIT");
            }
            frames.add(new Frame(frameNo++, offset, compressed, uncompressed));
            offset += frameSize;
        }
        return List.copyOf(frames);
    }

    record Frame(int frameNo, int byteOffset, byte[] compressed, byte[] uncompressed) {
    }

    private static byte[] decompress(byte[] input, long maxOutputBytes, boolean firstFrameOnly)
            throws IOException {
        requireAvailable();
        if (input.length == 0) {
            throw new IOException("ZSTD_SOURCE_EMPTY");
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int offset = 0;
        while (offset < input.length) {
            int frameSize = frameSize(input, offset);
            byte[] frame = decompressFrame(input, offset, frameSize, maxOutputBytes);
            if (bytes.size() + frame.length > maxOutputBytes) {
                throw new IOException("ZSTD_OUTPUT_LIMIT");
            }
            // DSH frames are concatenated JSONL batches. A frame can end
            // without a newline, so preserve the record boundary explicitly.
            if (bytes.size() > 0) {
                bytes.write('\n');
            }
            bytes.write(frame);
            offset += frameSize;
            if (firstFrameOnly) {
                return frame;
            }
        }
        return bytes.toByteArray();
    }

    private static byte[] decompressFrame(
            byte[] input, int offset, int frameSize, long maxOutputBytes) throws IOException {
        try (InputStream source = new ByteArrayInputStream(input, offset, frameSize);
                ZstdInputStream zstd = new ZstdInputStream(source)) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[BUFFER_BYTES];
            long total = 0;
            int read;
            while ((read = zstd.read(buffer)) >= 0) {
                if (read == 0) {
                    continue;
                }
                total += read;
                if (total > maxOutputBytes) {
                    throw new IOException("ZSTD_OUTPUT_LIMIT");
                }
                output.write(buffer, 0, read);
            }
            return output.toByteArray();
        } catch (IOException error) {
            if ("ZSTD_OUTPUT_LIMIT".equals(error.getMessage())) {
                throw error;
            }
            throw new IOException("ZSTD_DECOMPRESS_FAILED", error);
        } catch (Throwable error) {
            throw new IOException("ZSTD_DECOMPRESS_FAILED", error);
        }
    }

    private static int frameSize(byte[] input, int offset) throws IOException {
        try {
            long size = Zstd.findFrameCompressedSize(input, offset);
            if (size <= 0 || size > Integer.MAX_VALUE
                    || (long) offset + size > input.length) {
                throw new IOException("ZSTD_FRAME_BOUNDARY_INVALID");
            }
            return (int) size;
        } catch (IOException error) {
            throw error;
        } catch (RuntimeException error) {
            throw new IOException("ZSTD_FRAME_SIZE_FAILED", error);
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

    private static void requireAvailable() throws IOException {
        if (!available()) {
            throw new IOException(unavailableReason());
        }
    }

}
