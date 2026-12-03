package com.cc01cc.p.xihe.cp.harness;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class HarnessFileTreeTest {

    @TempDir
    Path temp;

    @Test
    void rejectsParentTraversal() throws Exception {
        Path root = Files.createDirectory(temp.resolve("root"));
        Files.writeString(temp.resolve("outside.txt"), "outside");

        assertThrows(IOException.class, () -> HarnessFileTree.contained(root, "../outside.txt"));
    }

    @Test
    void doesNotFollowSymlinkedFiles() throws Exception {
        Path root = Files.createDirectory(temp.resolve("root"));
        Path real = root.resolve("real.txt");
        Files.writeString(real, "real");
        Path outside = temp.resolve("outside.txt");
        Files.writeString(outside, "outside");
        Path link = root.resolve("link.txt");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (IOException | UnsupportedOperationException error) {
            Assumptions.assumeTrue(false, "Symbolic links are unavailable");
        }

        List<Path> files = HarnessFileTree.files(root, path -> true, 10);

        assertEquals(List.of(real.toRealPath()), files);
    }
}
