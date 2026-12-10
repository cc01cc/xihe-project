package com.cc01cc.p.xihe.cp.policy.service;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.policy.AccessScope;
import com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer;
import com.cc01cc.p.xihe.cp.policy.SystemGrantPresetCatalog;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * After the approval-guard retirement (task-1907), the instance template read path must remain
 * readable and must no longer list the retired guard template/preset pair (...a2/...a1).
 *
 * <p>V271 removes both entries from the instance document. The exact ids are asserted absent so
 * the retirement cannot be mistaken for a "template still exists, just unused" state.</p>
 */
class GuardTemplateReadPathIntegrationTest extends AbstractReusableIntegrationTest {

    private static final String GUARD_ROLE_ID = "00000000-0000-4000-8000-0000000000a1";
    private static final String GUARD_TEMPLATE_ID = "00000000-0000-4000-8000-0000000000a2";

    @Autowired
    private UserRepository userRepository;
    @Autowired
    private GrantPresetRepository accessRoleRepository;
    @Autowired
    private GrantPresetBindingRepository bindingRepository;
    @Autowired
    private AuthorizationGrantRepository grantRepository;
    @Autowired
    private PresetGrantMaterializer materializer;

    private UUID adminUserId;

    @AfterEach
    void cleanFixtures() {
        if (adminUserId != null) {
            bindingRepository.deleteAll(bindingRepository.findBySubjectTypeAndSubjectIdAndScopeType(
                    "user", adminUserId, AccessScope.INSTANCE));
            grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId(
                    GrantPrincipalPathResolver.USER, adminUserId));
            userRepository.deleteById(adminUserId);
        }
    }

    @Test
    void guardTemplateIsGoneAndTheInstanceLayerStaysReadable() {
        User admin = userRepository.saveAndFlush(new User(
                "guard-read-admin-" + UUID.randomUUID() + "@test.com", "hash", "Guard read admin"));
        adminUserId = admin.getId();
        GrantPreset adminRole = accessRoleRepository.findByName(SystemGrantPresetCatalog.ADMIN)
                .orElseThrow();
        bindingRepository.deleteAll(bindingRepository.findBySubjectTypeAndSubjectIdAndScopeType(
                "user", adminUserId, AccessScope.INSTANCE));
        bindingRepository.save(new GrantPresetBinding(adminRole.getId(), "user", adminUserId,
                AccessScope.INSTANCE, null, adminUserId));
        materializer.materializeSubject("user", adminUserId, adminUserId, null);

        String adminGlobal = TestDataFactory.createGlobalToken(
                adminUserId.toString(), admin.getEmail(), "ADMIN", 0);
        ResponseEntity<String> response = restClient.exchange(
                url("/api/v1/agent-templates?layer=instance"), HttpMethod.GET,
                new HttpEntity<>(bearerHeaders(adminGlobal)), String.class);

        assertEquals(HttpStatus.OK, response.getStatusCode(),
                "Gap E regression guard: mis-keyed seed made every instance read 409 "
                        + "AGENT_TEMPLATE_CONFIG_INVALID");
        assertTrue(response.getBody() != null, "the instance template read still returns a body");
        assertFalse(response.getBody().contains(GUARD_TEMPLATE_ID),
                "V271 removes the retired approval-guard template");
        assertFalse(response.getBody().contains(GUARD_ROLE_ID),
                "V271 removes the retired approval-guard preset");
    }

    private HttpHeaders bearerHeaders(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return headers;
    }
}
