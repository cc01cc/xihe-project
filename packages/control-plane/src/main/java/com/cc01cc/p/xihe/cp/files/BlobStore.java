package com.cc01cc.p.xihe.cp.files;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Physical storage boundary for immutable CP-owned file content. */
public interface BlobStore {

    String rootId();

    StoredBlob put(InputStream input, long maxBytes);

    boolean available();

    long remainingCapacityBytes();

    Optional<BlobStat> stat(String storageKey);

    InputStream open(String storageKey) throws IOException;

    byte[] readRange(String storageKey, long offset, int length) throws IOException;

    boolean delete(String storageKey) throws IOException;

    List<String> listObjectKeys();

    int sweepOrphans(Set<String> referencedKeys, Instant modifiedBefore) throws IOException;

    int sweepStaging(Instant modifiedBefore) throws IOException;
}
