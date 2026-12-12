package com.cc01cc.p.xihe.cp.credentials;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/v1/credentials/rotation")
public class CredentialRotationController {
    private final CredentialRotationService rotation;
    public CredentialRotationController(CredentialRotationService rotation) {
        this.rotation = rotation;
    }
    @GetMapping("/status")
    public CredentialRotationService.RotationStatus status() {
        return rotation.status();
    }
    @PostMapping("/runs")
    public CredentialRotationService.BatchResult runBatch(
            @Valid @RequestBody(required = false) BatchRunRequest request) {
        int batchSize = request == null || request.batchSize() == null
                ? CredentialRotationService.DEFAULT_BATCH_SIZE
                : request.batchSize();
        return rotation.rotateBatch(batchSize);
    }
    public record BatchRunRequest(@Min(1) @Max(500) Integer batchSize) {}
}
