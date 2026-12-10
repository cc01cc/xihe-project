package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.llm.LlmRunSnapshot;
import com.cc01cc.p.xihe.cp.llm.LlmRunSnapshotPort;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

/** Chat-owned adapter from the run aggregate to the LLM transport snapshot contract. */
@Component
public class ChatRunLlmRunSnapshotAdapter implements LlmRunSnapshotPort {

    private final ChatRunRepository runs;

    public ChatRunLlmRunSnapshotAdapter(ChatRunRepository runs) {
        this.runs = runs;
    }

    @Override
    public Optional<LlmRunSnapshot> findById(UUID runId) {
        return runs.findById(runId).map(ChatRunLlmRunSnapshotAdapter::snapshot);
    }

    private static LlmRunSnapshot snapshot(ChatRun run) {
        return new LlmRunSnapshot(
                run.getId(),
                run.getSessionId(),
                run.getWorkspaceId(),
                run.getUserId(),
                run.getProviderConnectionId(),
                run.getConnectionRevision());
    }
}
