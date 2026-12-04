package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * Rebuilds one DSH v4 projection from the CP-owned original zstd snapshot.
 *
 * <p>The source directory is never read. A missing snapshot, a byte-hash
 * mismatch, a recorded projection-hash mismatch or a count divergence fails
 * closed before any projection row is replaced.</p>
 */
@Service
public class HarnessReplayService {

    private final HarnessRawSnapshotStore rawSnapshots;
    private final HarnessDomainStore domains;
    private final AuditLogger audit;

    public HarnessReplayService(
            HarnessRawSnapshotStore rawSnapshots,
            HarnessDomainStore domains,
            AuditLogger audit) {
        this.rawSnapshots = rawSnapshots;
        this.domains = domains;
        this.audit = audit;
    }

    public ReplayResult replay(UUID workspaceId, String sourceSessionId, String actor) {
        HarnessRawSnapshotStore.Snapshot snapshot = rawSnapshots
                .find(workspaceId, sourceSessionId)
                .orElseThrow(() -> missing(sourceSessionId));
        byte[] bytes = rawSnapshots.readBytes(workspaceId, snapshot.storageFileId());
        if (!HarnessProjectionHash.sha256(bytes).equals(snapshot.byteHash())) {
            throw failed("raw snapshot byte hash does not match", sourceSessionId);
        }
        List<HarnessZstd.Frame> frames;
        try {
            frames = HarnessZstd.frames(bytes, DshHarnessSourceAdapter.MAX_OUTPUT_BYTES);
        } catch (java.io.IOException error) {
            throw new HarnessReplayException(
                    "HARNESS_REPLAY_MISMATCH", "raw snapshot frames cannot be decoded");
        }
        verifyFrames(sourceSessionId, snapshot, bytes, frames);
        List<byte[]> uncompressed = frames.stream()
                .map(HarnessZstd.Frame::uncompressed)
                .toList();
        DshV4Domain domain;
        try {
            domain = new DshV4DomainReader().readFrames(uncompressed, sourceSessionId);
        } catch (java.io.IOException error) {
            throw failed("raw snapshot cannot rebuild the projection", sourceSessionId);
        }
        String projectionHash = HarnessProjectionHash.dshV4(domain);
        if (snapshot.projectionHash() != null
                && !snapshot.projectionHash().equals(projectionHash)) {
            throw failed("replayed projection hash differs from the recorded hash",
                    sourceSessionId);
        }
        HarnessDomainStore.ProjectionStats expected = expected(domain);
        HarnessDomainStore.ProjectionStats existing =
                domains.stats(workspaceId, sourceSessionId);
        if (existing.sessions() > 0 && !sameCounts(existing, expected)) {
            throw failed("existing projection counts differ from raw", sourceSessionId);
        }
        domains.deleteDshV4(workspaceId, sourceSessionId);
        domains.apply(workspaceId, snapshot.sourceId(), domain);
        rawSnapshots.markReplayed(workspaceId, sourceSessionId, Instant.now());
        audit.record(null, "harness.replay", "harness.replay.snapshot",
                "outcome=replayed source=" + snapshot.harnessKind()
                        + " session=" + sourceSessionId
                        + " events=" + expected.events()
                        + " hash=" + projectionHash,
                workspaceId.toString(), actor);
        return new ReplayResult(
                sourceSessionId, snapshot.formatFamily(), snapshot.formatVersion(),
                projectionHash, expected.sessions(), expected.edges(), expected.events(),
                expected.tasks(), expected.todos(), expected.subagents(), snapshot.frameCount());
    }

    private static HarnessDomainStore.ProjectionStats expected(DshV4Domain domain) {
        return new HarnessDomainStore.ProjectionStats(
                1, domain.edges().size(), domain.events().size(),
                domain.tasks().size(), domain.todos().size(), domain.subagents().size());
    }

    /**
     * Re-derives every compressed frame boundary from the stored bytes and
     * compares it with the metadata recorded at import time. A missing frame
     * row, a truncated frame, or a single-frame mismatch stops the replay
     * before the existing projection is touched.
     */
    private void verifyFrames(
            String sourceSessionId,
            HarnessRawSnapshotStore.Snapshot snapshot,
            byte[] bytes,
            List<HarnessZstd.Frame> decoded) {
        List<HarnessRawSnapshotStore.Frame> recorded =
                rawSnapshots.frames(snapshot.workspaceId(), snapshot.id());
        if (snapshot.frameCount() != decoded.size() || recorded.size() != decoded.size()) {
            throw failed("frame count mismatch: recorded=" + snapshot.frameCount()
                    + " metadata=" + recorded.size() + " decoded=" + decoded.size(),
                    sourceSessionId);
        }
        long expectedOffset = 0;
        for (int index = 0; index < decoded.size(); index++) {
            HarnessZstd.Frame actual = decoded.get(index);
            HarnessRawSnapshotStore.Frame meta = recorded.get(index);
            String prefix = "frame " + actual.frameNo() + " ";
            if (meta.frameNo() != actual.frameNo()) {
                throw failed(prefix + "number mismatch: recorded=" + meta.frameNo(),
                        sourceSessionId);
            }
            if (meta.byteOffset() != actual.byteOffset()) {
                throw failed(prefix + "offset mismatch: recorded=" + meta.byteOffset()
                        + " actual=" + actual.byteOffset(), sourceSessionId);
            }
            if (meta.compressedSize() != actual.compressed().length) {
                throw failed(prefix + "compressed size mismatch: recorded="
                        + meta.compressedSize() + " actual=" + actual.compressed().length,
                        sourceSessionId);
            }
            String compressedHash = HarnessProjectionHash.sha256(actual.compressed());
            if (!compressedHash.equals(meta.compressedHash())) {
                throw failed(prefix + "compressed hash mismatch: recorded="
                        + meta.compressedHash() + " actual=" + compressedHash,
                        sourceSessionId);
            }
            if (meta.uncompressedSize() != actual.uncompressed().length) {
                throw failed(prefix + "uncompressed size mismatch: recorded="
                        + meta.uncompressedSize() + " actual="
                        + actual.uncompressed().length, sourceSessionId);
            }
            int records = recordCount(actual.uncompressed());
            if (meta.recordCount() != records) {
                throw failed(prefix + "record count mismatch: recorded="
                        + meta.recordCount() + " actual=" + records, sourceSessionId);
            }
            expectedOffset += actual.compressed().length;
        }
        if (expectedOffset != bytes.length) {
            throw failed("frame offsets cover " + expectedOffset
                    + " bytes but snapshot has " + bytes.length, sourceSessionId);
        }
    }

    private static int recordCount(byte[] uncompressed) {
        String text = new String(uncompressed, StandardCharsets.UTF_8);
        return (int) Arrays.stream(text.split("\n", -1))
                .map(String::stripTrailing)
                .filter(line -> !line.isBlank())
                .count();
    }

    private static boolean sameCounts(
            HarnessDomainStore.ProjectionStats left,
            HarnessDomainStore.ProjectionStats right) {
        return left.sessions() == right.sessions()
                && left.edges() == right.edges()
                && left.events() == right.events()
                && left.tasks() == right.tasks()
                && left.todos() == right.todos()
                && left.subagents() == right.subagents();
    }

    private static HarnessReplayException missing(String sourceSessionId) {
        return new HarnessReplayException(
                "HARNESS_RAW_MISSING",
                "no raw snapshot for session " + sourceSessionId);
    }

    private static HarnessReplayException failed(String detail, String sourceSessionId) {
        return new HarnessReplayException(
                "HARNESS_REPLAY_MISMATCH", detail + " (session " + sourceSessionId + ")");
    }

    public record ReplayResult(
            String sourceSessionId,
            String formatFamily,
            int formatVersion,
            String projectionHash,
            int sessions,
            int edges,
            int events,
            int tasks,
            int todos,
            int subagents,
            int frameCount) {
    }
}
