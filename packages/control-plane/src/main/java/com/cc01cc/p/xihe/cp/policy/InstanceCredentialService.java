package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.credentials.CredentialService;
import com.cc01cc.p.xihe.cp.credentials.entity.Credential;
import com.cc01cc.p.xihe.cp.credentials.repository.CredentialRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import java.util.UUID;

@Service
public class InstanceCredentialService {
    private final CredentialAdminService adminService;
    private final CredentialRevealService revealService;
    private final CredentialRepository credentialRepository;
    public InstanceCredentialService(CredentialAdminService adminService,
            CredentialRevealService revealService,
            CredentialRepository credentialRepository) {
        this.adminService = adminService;
        this.revealService = revealService;
        this.credentialRepository = credentialRepository;
    }
    @Transactional(readOnly = true)
    public List<CredentialAdminService.CredentialSummary> list(String actorUserId) {
        return adminService.list(actorUserId, Credential.OWNER_INSTANCE, null);
    }
    @Transactional
    public Credential create(String actorUserId, CreateInstanceCredentialRequest request) {
        if (present(request.ownerType()) || present(request.ownerId())) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "an instance credential has no ownerType/ownerId; omit both fields");
        }
        return adminService.create(actorUserId, Credential.OWNER_INSTANCE, null, request.label(),
                request.kind(), request.deliveryTier(), request.toSecret());
    }
    @Transactional(readOnly = true)
    public Credential requireInstanceRow(UUID credentialId) {
        Credential credential = credentialRepository.findByIdAndDeletedAtIsNull(credentialId)
                .orElseThrow(InstanceCredentialService::notFound);
        if (!Credential.OWNER_INSTANCE.equals(credential.getOwnerType())) {
            throw notFound();
        }
        return credential;
    }
    @Transactional
    public CredentialAdminService.DeleteReport delete(String actorUserId, UUID credentialId) {
        requireInstanceRow(credentialId);
        return adminService.delete(actorUserId, credentialId);
    }
    public CredentialRevealService.RevealedCredential reveal(String actorUserId, UUID credentialId,
            String password) {
        return revealService.revealInstance(actorUserId, credentialId, password);
    }
    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }
    private static CpApiException notFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, "CREDENTIAL_NOT_FOUND", "Credential not found");
    }
    public record CreateInstanceCredentialRequest(String ownerType, String ownerId, String label,
            String kind, String deliveryTier, String token, String accessKey, String secretKey) {
        CredentialService.SecretPayload toSecret() {
            if (token != null && !token.isBlank()) {
                return CredentialService.SecretPayload.ofToken(token);
            }
            return CredentialService.SecretPayload.ofKeyPair(accessKey, secretKey);
        }
    }
}
