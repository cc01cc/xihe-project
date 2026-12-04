package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.files.FileRecord;
import com.cc01cc.p.xihe.cp.files.FileStorageService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JdbcHarnessRawSnapshotStoreTest {

    @Test
    void writesBytesToBlobStoreAndOnlyMetadataToPostgres() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        FileStorageService files = mock(FileStorageService.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(new SimpleTransactionStatus());
        });
        UUID fileId = UUID.randomUUID();
        when(files.store(any(InputStream.class), any(FileStorageService.NewFile.class),
                anyLong())).thenReturn(new FileRecord(
                fileId, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "raw.zstd", "harness_raw_snapshot", "active", "{}", Instant.now(), null));
        when(jdbc.queryForObject(anyString(), eq(UUID.class), any(Object[].class)))
                .thenReturn(UUID.randomUUID());
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        JdbcHarnessRawSnapshotStore store = new JdbcHarnessRawSnapshotStore(jdbc, tx, files);
        byte[] bytes = "raw-zstd-bytes".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        HarnessSourceAdapter.RawSnapshot raw = new HarnessSourceAdapter.RawSnapshot(
                bytes, HarnessProjectionHash.sha256(bytes), "{\"type\":\"session\"}",
                List.of(
                        new HarnessSourceAdapter.RawFrame(1, 0, 5, "h1", 10, 1),
                        new HarnessSourceAdapter.RawFrame(2, 5, 4, "h2", 8, 1)));

        store.save(new HarnessRawSnapshotStore.SaveRequest(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "root",
                HarnessFormatRegistry.of(List.of(HarnessImportFixture.single()))
                        .matrix().getFirst(),
                raw, 3, 1, 2, 2, 1, "projection-hash"));

        ArgumentCaptor<FileStorageService.NewFile> newFile =
                ArgumentCaptor.forClass(FileStorageService.NewFile.class);
        verify(files).store(any(InputStream.class), newFile.capture(), eq((long) bytes.length));
        assertEquals("harness_raw_snapshot", newFile.getValue().kind());
        assertEquals("application/zstd", newFile.getValue().mimeType());

        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).queryForObject(anyString(), eq(UUID.class), args.capture());
        assertTrue(java.util.Arrays.stream(args.getValue())
                .anyMatch(value -> "root".equals(value)));
        assertTrue(java.util.Arrays.stream(args.getValue())
                .anyMatch(value -> HarnessProjectionHash.sha256(bytes).equals(value)));
        assertFalse(java.util.Arrays.stream(args.getValue())
                .anyMatch(value -> value instanceof byte[]));
        verify(jdbc, times(3)).update(anyString(), any(Object[].class));
    }
}
