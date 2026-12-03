package com.cc01cc.p.xihe.cp.files;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Local content-addressed blob store.
 *
 * <p>A write is staged in the same filesystem, fsynced, and atomically moved
 * to {@code objects/ab/cd/<sha256>}. The database is written by the caller
 * after this method returns; a failed database transaction can therefore
 * leave only a GC-eligible object, never a row pointing at missing bytes.</p>
 */
public final class LocalBlobStore implements BlobStore {

    private static final int BUFFER_SIZE = 64 * 1024;
    private static final Pattern SHA256 = Pattern.compile("^[0-9a-f]{64}$");
    private static final Pattern STORAGE_KEY =
            Pattern.compile("^[0-9a-f]{2}/[0-9a-f]{2}/[0-9a-f]{64}$");

    private final Path root;
    private final Path staging;
    private final Path objects;
    private final Path derived;
    private final Path quarantine;
    private final long totalQuotaBytes;
    private final String rootId;

    public LocalBlobStore(Path basePath) {
        this(BlobStorageRoot.DEFAULT_ROOT_ID, basePath, Long.MAX_VALUE);
    }

    public LocalBlobStore(Path basePath, long totalQuotaBytes) {
        this(BlobStorageRoot.DEFAULT_ROOT_ID, basePath, totalQuotaBytes);
    }

    public LocalBlobStore(String rootId, Path basePath, long totalQuotaBytes) {
        this(rootId, basePath, totalQuotaBytes, true);
    }

    public LocalBlobStore(
            String rootId, Path basePath, long totalQuotaBytes, boolean createRoot) {
        if (basePath == null) {
            throw new IllegalArgumentException("Blob base path is required");
        }
        if (totalQuotaBytes <= 0) {
            throw new IllegalArgumentException("Blob quota must be positive");
        }
        if (rootId == null || rootId.isBlank()) {
            throw new IllegalArgumentException("Blob root id is required");
        }
        this.rootId = rootId;
        this.root = prepareDirectory(basePath, createRoot);
        this.staging = prepareChild(root, "staging");
        this.objects = prepareChild(root, "objects");
        this.derived = prepareChild(root, "derived");
        this.quarantine = prepareChild(root, "quarantine");
        this.totalQuotaBytes = totalQuotaBytes;
    }

    @Override
    public String rootId() {
        return rootId;
    }

    @Override
    public boolean available() {
        return Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)
                && !Files.isSymbolicLink(root);
    }

    @Override
    public long remainingCapacityBytes() {
        if (!available()) {
            return 0;
        }
        long used = usedBytes();
        if (used >= totalQuotaBytes) {
            return 0;
        }
        long quotaRemaining = totalQuotaBytes - used;
        try {
            long diskRemaining = Files.getFileStore(staging).getUsableSpace();
            return Math.min(quotaRemaining, diskRemaining);
        } catch (IOException e) {
            return 0;
        }
    }

    @Override
    public StoredBlob put(InputStream input, long maxBytes) {
        if (input == null) {
            throw new BlobStoreException(BlobStoreException.Code.INPUT_REQUIRED,
                    "Blob input is required");
        }
        if (maxBytes < 0) {
            throw new IllegalArgumentException("Blob size limit cannot be negative");
        }
        Path staged = createStagingFile();
        try {
            DigestResult result = writeStaged(input, staged, maxBytes);
            String storageKey = keyFor(result.sha256);
            Path target = objectPath(storageKey);
            ensureObjectParent(target);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                verifyObject(target, result.size);
                return new StoredBlob(result.sha256, result.size, rootId, storageKey);
            }
            ensureQuota(result.size);
            moveIntoPlace(staged, target, result.size);
            return new StoredBlob(result.sha256, result.size, rootId, storageKey);
        } catch (BlobStoreException e) {
            throw e;
        } catch (IOException e) {
            throw new BlobStoreException(BlobStoreException.Code.IO_FAILED,
                    "Could not write blob content", e);
        } finally {
            deleteQuietly(staged);
        }
    }

    @Override
    public Optional<BlobStat> stat(String storageKey) {
        Path path = objectPath(storageKey);
        try {
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                return Optional.empty();
            }
            requireRegularFile(path);
            return Optional.of(new BlobStat(storageKey, Files.size(path),
                    Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toInstant()));
        } catch (IOException e) {
            throw new BlobStoreException(BlobStoreException.Code.IO_FAILED,
                    "Could not read blob metadata", e);
        }
    }

    @Override
    public InputStream open(String storageKey) throws IOException {
        Path path = objectPath(storageKey);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new BlobStoreException(BlobStoreException.Code.MISSING,
                    "Blob content is missing");
        }
        requireRegularFile(path);
        return Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS);
    }

    @Override
    public byte[] readRange(String storageKey, long offset, int length) throws IOException {
        if (offset < 0 || length < 0) {
            throw new BlobStoreException(BlobStoreException.Code.INVALID_KEY,
                    "Blob range is invalid");
        }
        Path path = objectPath(storageKey);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new BlobStoreException(BlobStoreException.Code.MISSING,
                    "Blob content is missing");
        }
        requireRegularFile(path);
        long size = Files.size(path);
        if (offset > size || length > size - offset) {
            throw new BlobStoreException(BlobStoreException.Code.CORRUPT,
                    "Blob range is outside the object");
        }
        byte[] result = new byte[length];
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            channel.position(offset);
            ByteBuffer bytes = ByteBuffer.wrap(result);
            while (bytes.hasRemaining()) {
                if (channel.read(bytes) < 0) {
                    throw new BlobStoreException(BlobStoreException.Code.CORRUPT,
                            "Blob ended before the requested range");
                }
            }
        }
        return result;
    }

    @Override
    public boolean delete(String storageKey) throws IOException {
        Path path = objectPath(storageKey);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new BlobStoreException(BlobStoreException.Code.CORRUPT,
                    "Blob object is not a regular file");
        }
        Files.delete(path);
        return true;
    }

    @Override
    public List<String> listObjectKeys() {
        try (Stream<Path> paths = Files.walk(objects)) {
            return paths.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .map(path -> objects.relativize(path).toString().replace('\\', '/'))
                    .filter(key -> STORAGE_KEY.matcher(key).matches())
                    .sorted()
                    .toList();
        } catch (IOException e) {
            throw new BlobStoreException(BlobStoreException.Code.IO_FAILED,
                    "Could not enumerate blob objects", e);
        }
    }

    @Override
    public int sweepOrphans(Set<String> referencedKeys, Instant modifiedBefore) throws IOException {
        if (modifiedBefore == null) {
            throw new IllegalArgumentException("Orphan cutoff is required");
        }
        Set<String> referenced = referencedKeys == null
                ? Set.of() : new HashSet<>(referencedKeys);
        int removed = 0;
        for (String key : listObjectKeys()) {
            Path path = objectPath(key);
            if (!referenced.contains(key) && olderThan(path, modifiedBefore)) {
                Files.delete(path);
                removed++;
            }
        }
        return removed;
    }

    @Override
    public int sweepStaging(Instant modifiedBefore) throws IOException {
        if (modifiedBefore == null) {
            throw new IllegalArgumentException("Staging cutoff is required");
        }
        int removed = 0;
        try (Stream<Path> paths = Files.list(staging)) {
            List<Path> candidates = paths
                    .filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .toList();
            for (Path candidate : candidates) {
                if (olderThan(candidate, modifiedBefore)) {
                    Files.deleteIfExists(candidate);
                    removed++;
                }
            }
        }
        return removed;
    }

    private DigestResult writeStaged(InputStream input, Path staged, long maxBytes)
            throws IOException {
        MessageDigest digest = sha256();
        long total = 0;
        try (FileChannel channel = FileChannel.open(staged, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            byte[] buffer = new byte[BUFFER_SIZE];
            int read;
            while ((read = input.read(buffer)) != -1) {
                if (read == 0) {
                    continue;
                }
                if (total > maxBytes - read) {
                    throw new BlobStoreException(BlobStoreException.Code.TOO_LARGE,
                            "Blob exceeds its configured size limit");
                }
                total += read;
                digest.update(buffer, 0, read);
                ByteBuffer bytes = ByteBuffer.wrap(buffer, 0, read);
                while (bytes.hasRemaining()) {
                    channel.write(bytes);
                }
            }
            channel.force(true);
        }
        return new DigestResult(HexFormat.of().formatHex(digest.digest()), total);
    }

    private void moveIntoPlace(Path staged, Path target, long expectedSize) throws IOException {
        try {
            Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (FileAlreadyExistsException e) {
            verifyObject(target, expectedSize);
            return;
        } catch (AtomicMoveNotSupportedException e) {
            throw new BlobStoreException(BlobStoreException.Code.IO_FAILED,
                    "Atomic blob moves are not supported for the configured root", e);
        }
        verifyObject(target, expectedSize);
    }

    private void ensureQuota(long additionalBytes) {
        long used = usedBytes();
        if (used > totalQuotaBytes - additionalBytes) {
            throw new BlobStoreException(BlobStoreException.Code.QUOTA_EXCEEDED,
                    "Blob storage quota would be exceeded");
        }
    }

    private long usedBytes() {
        try (Stream<Path> paths = Files.walk(objects)) {
            return paths.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .mapToLong(this::fileSize)
                    .sum();
        } catch (IOException e) {
            throw new BlobStoreException(BlobStoreException.Code.IO_FAILED,
                    "Could not measure blob storage usage", e);
        }
    }

    private long fileSize(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            throw new BlobStoreException(BlobStoreException.Code.IO_FAILED,
                    "Could not measure a blob object", e);
        }
    }

    private Path createStagingFile() {
        try {
            return Files.createTempFile(staging, "blob-", ".part");
        } catch (IOException e) {
            throw new BlobStoreException(BlobStoreException.Code.IO_FAILED,
                    "Could not create a staging blob", e);
        }
    }

    private void ensureObjectParent(Path target) throws IOException {
        Path parent = target.getParent();
        if (Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(parent)
                    || !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
                throw new BlobStoreException(BlobStoreException.Code.CORRUPT,
                        "Blob object parent is not a real directory");
            }
        } else {
            Files.createDirectories(parent);
        }
        requireContained(parent.toRealPath(), objects);
    }

    private void verifyObject(Path path, long expectedSize) throws IOException {
        requireRegularFile(path);
        if (Files.size(path) != expectedSize) {
            throw new BlobStoreException(BlobStoreException.Code.CORRUPT,
                    "Blob object size does not match its digest");
        }
    }

    private static void requireRegularFile(Path path) throws IOException {
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new BlobStoreException(BlobStoreException.Code.CORRUPT,
                    "Blob object is not a regular file");
        }
    }

    private Path objectPath(String storageKey) {
        if (storageKey == null || !STORAGE_KEY.matcher(storageKey).matches()) {
            throw new BlobStoreException(BlobStoreException.Code.INVALID_KEY,
                    "Blob storage key is invalid");
        }
        Path path = objects.resolve(storageKey).normalize();
        requireContained(path, objects);
        requireNoLinkedSegments(path);
        return path;
    }

    private void requireNoLinkedSegments(Path path) {
        Path relative = objects.relativize(path);
        Path current = objects;
        for (Path part : relative) {
            current = current.resolve(part);
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            try {
                BasicFileAttributes attributes = Files.readAttributes(
                        current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attributes.isSymbolicLink() || attributes.isOther()) {
                    throw new BlobStoreException(BlobStoreException.Code.INVALID_KEY,
                            "Blob path contains a link or reparse point");
                }
            } catch (IOException e) {
                throw new BlobStoreException(BlobStoreException.Code.IO_FAILED,
                        "Could not inspect a blob path", e);
            }
        }
    }

    private static String keyFor(String sha256) {
        if (sha256 == null || !SHA256.matcher(sha256).matches()) {
            throw new IllegalArgumentException("SHA-256 digest is invalid");
        }
        return sha256.substring(0, 2) + "/" + sha256.substring(2, 4) + "/" + sha256;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static boolean olderThan(Path path, Instant cutoff) throws IOException {
        return Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS)
                .toInstant().isBefore(cutoff);
    }

    private static void requireContained(Path candidate, Path base) {
        String child = candidate.toAbsolutePath().normalize().toString()
                .replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
        String parent = base.toAbsolutePath().normalize().toString()
                .replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
        if (!child.equals(parent) && !child.startsWith(parent + "/")) {
            throw new BlobStoreException(BlobStoreException.Code.INVALID_KEY,
                    "Blob path escapes its configured root");
        }
    }

    private static Path prepareDirectory(Path raw, boolean createRoot) {
        Path absolute = raw.toAbsolutePath().normalize();
        try {
            if (!createRoot && !Files.exists(absolute, LinkOption.NOFOLLOW_LINKS)) {
                throw new BlobStoreException(BlobStoreException.Code.IO_FAILED,
                        "Blob root is unavailable");
            }
            if (createRoot) {
                Files.createDirectories(absolute);
            }
            if (Files.isSymbolicLink(absolute)
                    || !Files.isDirectory(absolute, LinkOption.NOFOLLOW_LINKS)) {
                throw new BlobStoreException(BlobStoreException.Code.IO_FAILED,
                        "Blob root is not a real directory");
            }
            return absolute.toRealPath();
        } catch (IOException e) {
            throw new BlobStoreException(BlobStoreException.Code.IO_FAILED,
                    "Could not prepare the blob root", e);
        }
    }

    private static Path prepareChild(Path root, String name) {
        Path child = root.resolve(name).normalize();
        try {
            Files.createDirectories(child);
            if (Files.isSymbolicLink(child)
                    || !Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                throw new BlobStoreException(BlobStoreException.Code.IO_FAILED,
                        "Blob child path is not a real directory");
            }
            Path real = child.toRealPath();
            requireContained(real, root);
            return real;
        } catch (IOException e) {
            throw new BlobStoreException(BlobStoreException.Code.IO_FAILED,
                    "Could not prepare a blob child directory", e);
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            if (path != null) {
                Files.deleteIfExists(path);
            }
        } catch (IOException ignored) {
            // A failed cleanup is a staging orphan; the staging GC owns it.
        }
    }

    private record DigestResult(String sha256, long size) {
    }
}
