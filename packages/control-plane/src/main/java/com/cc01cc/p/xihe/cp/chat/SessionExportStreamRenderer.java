package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.Iterator;
import java.util.Map;
import java.util.stream.Stream;

@Service
public class SessionExportStreamRenderer {
    private final MessageReadService messageReadService;
    private final SessionExportService exportService;
    public SessionExportStreamRenderer(MessageReadService messageReadService,
                                       SessionExportService exportService) {
        this.messageReadService = messageReadService;
        this.exportService = exportService;
    }
    @Transactional(readOnly = true)
    public SessionExportService.ExportResult render(String sessionId, String workspaceId,
                                                     String rootBranchId,
                                                     BranchPathService.BranchVisibility visibility) {
        try (Stream<com.cc01cc.p.xihe.cp.chat.entity.Message> messages =
                     messageReadService.streamSessionMessages(sessionId)) {
            Iterator<Map<String, Object>> visible = messageReadService.visibleMessageIterator(
                    messages.iterator(), sessionId, workspaceId, rootBranchId, visibility, "export");
            return exportService.render(sessionId, visible);
        }
    }
}
