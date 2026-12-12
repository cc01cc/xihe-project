package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRunProviderRequest;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunProviderRequestRepository;
import org.springframework.stereotype.Service;
import java.util.List;

@Service
public class RunProviderRequestReadService {
    private final ChatRunProviderRequestRepository providerRequestRepository;
    public RunProviderRequestReadService(ChatRunProviderRequestRepository providerRequestRepository) {
        this.providerRequestRepository = providerRequestRepository;
    }
    public ProviderRequestFingerprintReadService.View viewFor(ChatRun run) {
        List<ChatRunProviderRequest> rows =
                providerRequestRepository.findByRunIdOrderByProviderStepAsc(run.getId());
        if (rows.isEmpty()) {
            return ProviderRequestFingerprintReadService.absent(
                    run.getId().toString(), run.getSessionId());
        }
        ChatRunProviderRequest first = rows.stream()
                .filter(row -> row.getProviderStep() != null
                        && row.getProviderStep() == ChatRunProviderRequest.V1_PROVIDER_STEP)
                .findFirst()
                .orElse(rows.get(0));
        List<ProviderRequestFingerprintReadService.Step> steps = rows.stream()
                .map(RunProviderRequestReadService::stepOf)
                .toList();
        return ProviderRequestFingerprintReadService.captured(
                run.getId().toString(),
                run.getSessionId(),
                first.getFingerprint(),
                metadataOf(first),
                steps);
    }
    private static ProviderRequestFingerprintReadService.Step stepOf(ChatRunProviderRequest row) {
        return new ProviderRequestFingerprintReadService.Step(
                row.getProviderStep(),
                metadataOf(row),
                new ProviderRequestFingerprintReadService.Audit(
                        row.getTier(),
                        row.getHttpStatus(),
                        row.getStreamed(),
                        row.getFinishReason(),
                        row.getTtftMs(),
                        row.getTotalMs(),
                        row.getRequestSha256(),
                        row.getRequestBytes(),
                        row.getResponseSha256(),
                        row.getResponseBytes(),
                        row.getErrorSha256(),
                        row.getErrorBytes(),
                        row.getCacheReadInputTokens(),
                        row.getCacheWriteInputTokens(),
                        row.getRequestParams(),
                        row.getToolSurface()));
    }
    private static ProviderRequestFingerprintReadService.Metadata metadataOf(ChatRunProviderRequest row) {
        return new ProviderRequestFingerprintReadService.Metadata(
                row.getApiTypeId(),
                row.getApiTypeVersion(),
                row.getModel(),
                row.getMessageCount(),
                row.getToolCount(),
                row.getBytesTotal(),
                row.getRoleHistogram(),
                row.getSystemSources(),
                row.getDispatchAttempt(),
                row.getProviderStep());
    }
}
