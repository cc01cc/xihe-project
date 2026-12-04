package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class HarnessReplayServiceTest {

    @TempDir
    Path temp;

    @Test
    void replaysFromRawBytesAndReportsCounts() throws Throwable {
        Fixture fixture = fixture();
        RecordingDomainStore domains = new RecordingDomainStore();
        AuditLogger audit = mock(AuditLogger.class);
        HarnessReplayService service = new HarnessReplayService(
                fixture.rawStore(), domains, audit);

        HarnessReplayService.ReplayResult result =
                service.replay(fixture.workspace(), "root", "actor");

        assertEquals("root", result.sourceSessionId());
        assertEquals(fixture.domain().events().size(), result.events());
        assertEquals(fixture.domain().tasks().size(), result.tasks());
        assertEquals(fixture.domain().todos().size(), result.todos());
        assertEquals(2, result.frameCount());
        assertEquals(fixture.hash(), result.projectionHash());
        assertEquals(1, domains.applied);
        verify(audit).record(isNull(), eq("harness.replay"),
                eq("harness.replay.snapshot"), anyString(), anyString(), eq("actor"));
    }

    @Test
    void missingRawFailsClosed() throws Throwable {
        Fixture fixture = fixture();
        fixture.rawStore().remove(fixture.workspace(), "root");
        HarnessReplayService service = new HarnessReplayService(
                fixture.rawStore(), new RecordingDomainStore(), mock(AuditLogger.class));

        HarnessReplayException error = assertThrows(HarnessReplayException.class,
                () -> service.replay(fixture.workspace(), "root", "actor"));

        assertEquals("HARNESS_RAW_MISSING", error.code());
    }

    @Test
    void tamperedRawBytesFailClosed() throws Throwable {
        Fixture fixture = fixture();
        Path other = temp.resolve("other");
        HarnessZstdFixture.write(other.resolve("session.v4.jsonl.zstd"),
                "{\"type\":\"session\",\"version\":4,\"id\":\"root\"}");
        fixture.rawStore().replaceBytes(fixture.workspace(), "root",
                Files.readAllBytes(other.resolve("session.v4.jsonl.zstd")));
        HarnessReplayService service = new HarnessReplayService(
                fixture.rawStore(), new RecordingDomainStore(), mock(AuditLogger.class));

        HarnessReplayException error = assertThrows(HarnessReplayException.class,
                () -> service.replay(fixture.workspace(), "root", "actor"));

        assertEquals("HARNESS_REPLAY_MISMATCH", error.code());
    }

    @Test
    void existingCountDivergenceFailsBeforeWriting() throws Throwable {
        Fixture fixture = fixture();
        RecordingDomainStore domains = new RecordingDomainStore();
        domains.current = new HarnessDomainStore.ProjectionStats(1, 0, 1, 0, 0, 0);
        HarnessReplayService service = new HarnessReplayService(
                fixture.rawStore(), domains, mock(AuditLogger.class));

        HarnessReplayException error = assertThrows(HarnessReplayException.class,
                () -> service.replay(fixture.workspace(), "root", "actor"));

        assertEquals("HARNESS_REPLAY_MISMATCH", error.code());
        assertEquals(0, domains.applied);
    }

    @Test
    void missingFrameMetadataFailsBeforeWriting() throws Throwable {
        Fixture fixture = fixture();
        fixture.rawStore().removeFrames(fixture.workspace(), "root");
        RecordingDomainStore domains = new RecordingDomainStore();
        HarnessReplayService service = new HarnessReplayService(
                fixture.rawStore(), domains, mock(AuditLogger.class));

        HarnessReplayException error = assertThrows(HarnessReplayException.class,
                () -> service.replay(fixture.workspace(), "root", "actor"));

        assertEquals("HARNESS_REPLAY_MISMATCH", error.code());
        assertTrue(error.getMessage().contains("frame count mismatch"));
        assertEquals(0, domains.applied);
    }

    @Test
    void tamperedFrameHashFailsBeforeWriting() throws Throwable {
        Fixture fixture = fixture();
        HarnessRawSnapshotStore.Snapshot snapshot = fixture.rawStore()
                .snapshot(fixture.workspace(), "root");
        List<HarnessRawSnapshotStore.Frame> frames = new ArrayList<>(
                fixture.rawStore().frames(fixture.workspace(), snapshot.id()));
        HarnessRawSnapshotStore.Frame first = frames.getFirst();
        frames.set(0, new HarnessRawSnapshotStore.Frame(
                first.frameNo(), first.byteOffset(), first.compressedSize(),
                "tampered-hash", first.uncompressedSize(), first.recordCount()));
        fixture.rawStore().replaceFrames(fixture.workspace(), "root", frames);
        RecordingDomainStore domains = new RecordingDomainStore();
        HarnessReplayService service = new HarnessReplayService(
                fixture.rawStore(), domains, mock(AuditLogger.class));

        HarnessReplayException error = assertThrows(HarnessReplayException.class,
                () -> service.replay(fixture.workspace(), "root", "actor"));

        assertEquals("HARNESS_REPLAY_MISMATCH", error.code());
        assertTrue(error.getMessage().contains("compressed hash mismatch"));
        assertEquals(0, domains.applied);
    }

    private Fixture fixture() throws Throwable {
        UUID workspace = UUID.randomUUID();
        Path file = temp.resolve("raw/session.v4.jsonl.zstd");
        HarnessZstdFixture.write(file,
                "{\"type\":\"session\",\"version\":4,\"id\":\"root\","
                        + "\"delegationDepth\":0,\"createdAt\":1000}",
                "{\"type\":\"team/task\",\"seq\":1,\"data\":{\"version\":2,"
                        + "\"teamId\":\"team-1\",\"task\":{\"id\":\"t1\","
                        + "\"revision\":1,\"subject\":\"S\",\"status\":\"in_progress\","
                        + "\"blockedBy\":[],\"writeScopes\":[]}}}",
                "{\"type\":\"todo/write\",\"seq\":2,\"data\":{\"todos\":["
                        + "{\"content\":\"todo\",\"status\":\"pending\"}]}}",
                "{\"type\":\"subagent/catalog\",\"seq\":3,\"data\":{"
                        + "\"childId\":\"child\",\"label\":\"W\"}}");
        byte[] bytes = Files.readAllBytes(file);
        List<HarnessZstd.Frame> frames = HarnessZstd.frames(
                bytes, DshHarnessSourceAdapter.MAX_OUTPUT_BYTES);
        List<byte[]> uncompressed = frames.stream().map(HarnessZstd.Frame::uncompressed).toList();
        DshV4Domain domain = new DshV4DomainReader().readFrames(uncompressed, "root");
        String hash = HarnessProjectionHash.dshV4(domain);
        HarnessSourceAdapter.RawSnapshot raw = new HarnessSourceAdapter.RawSnapshot(
                bytes, HarnessProjectionHash.sha256(bytes),
                "{\"type\":\"session\",\"version\":4,\"id\":\"root\"}",
                frames.stream().map(frame -> new HarnessSourceAdapter.RawFrame(
                        frame.frameNo(), frame.byteOffset(), frame.compressed().length,
                        HarnessProjectionHash.sha256(frame.compressed()),
                        frame.uncompressed().length, recordCount(frame))).toList());
        InMemoryHarnessRawSnapshotStore rawStore = new InMemoryHarnessRawSnapshotStore();
        rawStore.save(new HarnessRawSnapshotStore.SaveRequest(
                workspace, UUID.randomUUID(), UUID.randomUUID(), "root",
                HarnessFormatRegistry.of(List.of(new DshHarnessSourceAdapter(temp)))
                        .matrix().getFirst(),
                raw, domain.events().size(), domain.edges().size(), domain.tasks().size(),
                domain.todos().size(), domain.subagents().size(), hash));
        return new Fixture(workspace, rawStore, domain, hash);
    }

    private record Fixture(
            UUID workspace,
            InMemoryHarnessRawSnapshotStore rawStore,
            DshV4Domain domain,
            String hash) {
    }

    private static int recordCount(HarnessZstd.Frame frame) {
        return (int) Arrays.stream(new String(frame.uncompressed(), StandardCharsets.UTF_8)
                        .split("\n", -1))
                .map(String::stripTrailing)
                .filter(line -> !line.isBlank())
                .count();
    }

    private static final class RecordingDomainStore implements HarnessDomainStore {
        private int applied;
        private ProjectionStats current = new ProjectionStats(0, 0, 0, 0, 0, 0);

        @Override
        public void apply(UUID workspaceId, UUID sourceRowId, HarnessDomainPayload payload) {
            applied++;
        }

        @Override
        public ProjectionStats stats(UUID workspaceId, String sourceSessionId) {
            return current;
        }

        @Override
        public void deleteDshV4(UUID workspaceId, String sourceSessionId) {
        }
    }
}
