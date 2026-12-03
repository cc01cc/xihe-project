package com.cc01cc.p.xihe.cp.harness;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Predicate;

/** Read-only, symlink-safe traversal helpers for harness source trees. */
final class HarnessFileTree {

    private HarnessFileTree() {
    }

    static Path realRoot(Path configured) throws IOException {
        if (configured == null) {
            throw new IOException("Harness source root is not configured");
        }
        Path absolute = configured.toAbsolutePath().normalize();
        if (!Files.isDirectory(absolute, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(absolute)) {
            throw new IOException("Harness source root is not a regular directory");
        }
        return absolute.toRealPath();
    }

    static List<Path> files(Path root, Predicate<Path> filter, int maxFiles)
            throws IOException {
        Path realRoot = realRoot(root);
        List<Path> files = new ArrayList<>();
        Files.walkFileTree(
                realRoot,
                EnumSet.noneOf(FileVisitOption.class),
                Integer.MAX_VALUE,
                new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(
                            Path directory, BasicFileAttributes attributes) {
                        if (!directory.equals(realRoot)
                                && (attributes.isSymbolicLink()
                                || Files.isSymbolicLink(directory))) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(
                            Path file, BasicFileAttributes attributes) throws IOException {
                        if (files.size() >= maxFiles) {
                            return FileVisitResult.TERMINATE;
                        }
                        if (attributes.isSymbolicLink() || Files.isSymbolicLink(file)
                                || !attributes.isRegularFile()
                                || !filter.test(file)) {
                            return FileVisitResult.CONTINUE;
                        }
                        Path realFile = file.toRealPath();
                        if (!realFile.startsWith(realRoot)) {
                            return FileVisitResult.CONTINUE;
                        }
                        files.add(realFile);
                        return FileVisitResult.CONTINUE;
                    }
                });
        return List.copyOf(files);
    }

    static Path contained(Path root, String relative) throws IOException {
        if (relative == null || relative.isBlank()) {
            throw new IOException("Source path is empty");
        }
        Path realRoot = realRoot(root);
        Path candidate = realRoot.resolve(relative).normalize();
        if (!candidate.startsWith(realRoot) || Files.isSymbolicLink(candidate)) {
            throw new IOException("Source path escapes its configured root");
        }
        if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Source path is missing");
        }
        Path real = candidate.toRealPath();
        if (!real.startsWith(realRoot)) {
            throw new IOException("Source path escapes its configured root");
        }
        return real;
    }

    static String metadataHash(Path root, List<Path> files) {
        Path realRoot;
        try {
            realRoot = realRoot(root);
        } catch (IOException error) {
            throw new IllegalArgumentException("Harness source root is unavailable", error);
        }
        StringBuilder value = new StringBuilder();
        for (Path file : files) {
            try {
                BasicFileAttributes attributes = Files.readAttributes(
                        file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                value.append(realRoot.relativize(file).toString().replace('\\', '/'))
                        .append('|')
                        .append(attributes.size())
                        .append('|')
                        .append(attributes.lastModifiedTime().toMillis())
                        .append('\n');
            } catch (IOException error) {
                throw new IllegalArgumentException("Harness source file disappeared", error);
            }
        }
        return sha256(value.toString());
    }

    static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }
}
