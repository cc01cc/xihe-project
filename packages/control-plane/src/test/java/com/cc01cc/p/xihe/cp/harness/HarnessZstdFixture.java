package com.cc01cc.p.xihe.cp.harness;

import com.github.luben.zstd.Zstd;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/** Test-only zstd compressor used to build multi-frame DSH fixtures. */
final class HarnessZstdFixture {

    private HarnessZstdFixture() {
    }

    static byte[] compress(byte[] input) {
        return Zstd.compress(input, 3);
    }

    static void write(Path path, String... lines) throws Exception {
        Files.createDirectories(path.getParent());
        byte[] first = compress(lines[0].getBytes(StandardCharsets.UTF_8));
        byte[] rest = compress(String.join("\n", Arrays.copyOfRange(
                lines, 1, lines.length)).getBytes(StandardCharsets.UTF_8));
        byte[] all = new byte[first.length + rest.length];
        System.arraycopy(first, 0, all, 0, first.length);
        System.arraycopy(rest, 0, all, first.length, rest.length);
        Files.write(path, all);
    }
}
