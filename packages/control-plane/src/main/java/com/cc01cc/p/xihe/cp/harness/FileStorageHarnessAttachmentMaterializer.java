package com.cc01cc.p.xihe.cp.harness;

import com.cc01cc.p.xihe.cp.files.FileStorageService;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.util.Map;
import java.util.UUID;

/** Materializes imported bytes through the existing CP file/blob service. */
@Service
public class FileStorageHarnessAttachmentMaterializer implements HarnessAttachmentMaterializer {

    private final FileStorageService files;

    public FileStorageHarnessAttachmentMaterializer(FileStorageService files) {
        this.files = files;
    }

    @Override
    public UUID materialize(
            UUID workspaceId,
            UUID ownerUserId,
            String filename,
            String mimeType,
            long sizeBytes,
            InputStream content) {
        return files.store(
                content,
                new FileStorageService.NewFile(
                        ownerUserId,
                        workspaceId,
                        filename,
                        "harness_attachment",
                        mimeType,
                        Map.of("source", "harness_import")),
                Math.max(1, sizeBytes))
                .id();
    }

    @Override
    public void discard(UUID workspaceId, UUID ownerUserId, UUID fileId) {
        files.softDelete(fileId, ownerUserId);
    }
}
