package com.cc01cc.p.xihe.cp.harness;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HarnessZstdTest {

    @TempDir
    Path temp;

    @Test
    void decodesEveryFrameAndPreservesCompressedOffsets() throws Exception {
        byte[] first = HarnessZstdFixture.compress(bytes("first"));
        byte[] second = HarnessZstdFixture.compress(bytes("second"));
        byte[] input = concat(first, second);

        List<HarnessZstd.Frame> frames = HarnessZstd.frames(input, 128);

        assertEquals(2, frames.size());
        assertEquals(0, frames.get(0).byteOffset());
        assertEquals(first.length, frames.get(1).byteOffset());
        assertArrayEquals(first, frames.get(0).compressed());
        assertArrayEquals(second, frames.get(1).compressed());
        assertArrayEquals(bytes("first"), frames.get(0).uncompressed());
        assertArrayEquals(bytes("second"), frames.get(1).uncompressed());
        assertEquals("first\nsecond", new String(
                HarnessZstd.decompressBytes(input, 128), StandardCharsets.UTF_8));
    }

    @Test
    void readsOnlyTheFirstFrameFromAConcatenatedFile() throws Exception {
        byte[] first = HarnessZstdFixture.compress(bytes("first"));
        byte[] second = HarnessZstdFixture.compress(bytes("second"));
        Path file = temp.resolve("session.v4.jsonl.zstd");
        Files.write(file, concat(first, second));

        assertArrayEquals(bytes("first"),
                HarnessZstd.decompressFirstFrame(file, 128));
        assertEquals("first\nsecond",
                new String(HarnessZstd.decompressAll(file, 1024, 128),
                        StandardCharsets.UTF_8));
    }

    @Test
    void rejectsEmptyTruncatedAndOversizedInput() throws Exception {
        IOException empty = assertThrows(IOException.class,
                () -> HarnessZstd.decompressBytes(new byte[0], 128));
        assertEquals("ZSTD_SOURCE_EMPTY", empty.getMessage());

        byte[] frame = HarnessZstdFixture.compress(bytes("payload"));
        IOException truncated = assertThrows(IOException.class,
                () -> HarnessZstd.decompressBytes(
                        Arrays.copyOf(frame, frame.length - 1), 128));
        assertTrue(truncated.getMessage().startsWith("ZSTD_"));

        IOException limit = assertThrows(IOException.class,
                () -> HarnessZstd.decompressBytes(frame, 1));
        assertEquals("ZSTD_OUTPUT_LIMIT", limit.getMessage());
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] all = new byte[first.length + second.length];
        System.arraycopy(first, 0, all, 0, first.length);
        System.arraycopy(second, 0, all, first.length, second.length);
        return all;
    }
}
