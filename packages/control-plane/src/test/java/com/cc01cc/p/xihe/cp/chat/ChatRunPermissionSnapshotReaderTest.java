package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ChatRunPermissionSnapshotReaderTest {

    @Test
    void workingRootComesFromTheFrozenRunSnapshot() {
        UUID runId = UUID.randomUUID();
        UUID rootId = UUID.randomUUID();
        ChatRun run = new ChatRun();
        run.setId(runId);
        run.getWorkingRoot().setRootId(rootId);
        ChatRunRepository runs = mock(ChatRunRepository.class);
        when(runs.findById(runId)).thenReturn(Optional.of(run));

        ChatRunPermissionSnapshotReader reader = new ChatRunPermissionSnapshotReader(runs);

        assertEquals(Optional.of(rootId.toString()), reader.workingRootIdForRun(runId.toString()));
        assertEquals(Optional.empty(), reader.workingRootIdForRun("not-a-uuid"));
    }
}
