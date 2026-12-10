package com.cc01cc.p.xihe.cp.provider.service;


import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * The request template is the single owner of its component manifest.
 *
 * <p>These cases pin the old second axis removal: no independent context-template default is
 * merged at admission; a revision either carries its own {@code components} or carries none.</p>
 */
class ApiRequestTemplateComponentsTest {

    private final ObjectMapper json = new ObjectMapper();
    private final ApiRequestTemplateService service = new ApiRequestTemplateService(
            null, null, null, null, json,
            new com.cc01cc.p.xihe.cp.provider.ApiInputTypeService(json), null, null, null,
            mock(RequesterAuthority.class),
            com.cc01cc.p.xihe.cp.support.TestInstanceIdentity.mock());

    private ObjectNode component(String type) {
        ObjectNode component = json.createObjectNode();
        component.put("instanceId", java.util.UUID.randomUUID().toString());
        component.put("type", type);
        component.put("enabled", true);
        component.set("config", json.createObjectNode());
        return component;
    }

    @Test
    void templateWithoutComponentsGetsTheCodeDefaultManifest() {
        ObjectNode template = json.createObjectNode();
        template.put("bodySource", "{\"model\":\"${xh.model}\"}");

        service.validateContextComponents(template);

        assertThat(template.path("components").isArray()).isTrue();
        assertThat(template.path("components")).hasSize(4);
        assertThat(template.path("bodySource").asText()).isEqualTo("{\"model\":\"${xh.model}\"}");
    }

    @Test
    void templateComponentsAreAcceptedAsIs() {
        ObjectNode template = json.createObjectNode();
        ArrayNode components = json.createArrayNode();
        components.add(component("system_prompt"));
        components.add(component("conversation_history"));
        template.set("components", components);

        service.validateContextComponents(template);

        assertThat(template.path("components")).hasSize(2);
        assertThat(template.path("components").get(0).path("type").asText()).isEqualTo("system_prompt");
    }

    @Test
    void duplicateTypeWithinOneManifestIsStillAConflict() {
        ObjectNode template = json.createObjectNode();
        ArrayNode components = json.createArrayNode();
        components.add(component("skill_catalog"));
        components.add(component("skill_catalog"));
        template.set("components", components);

        assertThatThrownBy(() -> service.validateContextComponents(template))
                .isInstanceOf(CpApiException.class)
                .satisfies(thrown -> {
                    CpApiException conflict = (CpApiException) thrown;
                    assertThat(conflict.getCode()).isEqualTo("CONTEXT_TEMPLATE_COMPONENTS_CONFLICT");
                    assertThat(conflict.getStatus().value()).isEqualTo(409);
                    assertThat(conflict.getMessage()).contains("Duplicate component type in apiRequestTemplate");
                });
    }

    @Test
    void nonArrayComponentsAreRejected() {
        ObjectNode template = json.createObjectNode();
        template.set("components", json.createObjectNode());

        assertThatThrownBy(() -> service.validateContextComponents(template))
                .isInstanceOf(CpApiException.class)
                .satisfies(thrown -> assertThat(((CpApiException) thrown).getCode())
                        .isEqualTo("INVALID_CONTEXT_COMPONENTS"));
    }

    @Test
    void builtinRevisionTwoCarriesTheContextManifest() {
        ObjectNode revision2 = service.builtins().stream()
                .filter(node -> node.path("version").asInt() == 2)
                .findFirst()
                .map(node -> (ObjectNode) node)
                .orElseThrow();

        assertThat(revision2.path("components").isArray()).isTrue();
        assertThat(revision2.path("components")).hasSize(4);
    }
}
