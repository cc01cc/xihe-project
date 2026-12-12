package com.cc01cc.p.xihe.cp.chat;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

class ChatRequestHashTest {
    private final ObjectMapper objectMapper = new ObjectMapper();
    private String hash(List<String> to) {
        return ChatRequestHash.calculate(objectMapper, "hello", "openai", "fake-openai", "none",
                List.of(), Map.of(), "principal-1", "branch-1", to);
    }
    @Test
    void differentTargetSets_produceDifferentHashes() {
        String single = hash(List.of("p-alpha"));
        String pair = hash(List.of("p-alpha", "p-beta"));
        String otherPair = hash(List.of("p-alpha", "p-gamma"));
        assertThat(pair).isNotEqualTo(single);
        assertThat(pair).isNotEqualTo(otherPair);
    }
    @Test
    void targetSetOrder_doesNotForkIdentity() {
        assertThat(hash(List.of("p-alpha", "p-beta")))
                .isEqualTo(hash(List.of("p-beta", "p-alpha")));
    }
    @Test
    void duplicateTargets_collapseToTheSameIdentity() {
        assertThat(hash(List.of("p-alpha", "p-alpha")))
                .isEqualTo(hash(List.of("p-alpha")));
    }
    @Test
    void emptyOrNullTargetSet_isTreatedAsAbsent() {
        assertThat(hash(List.of())).isEqualTo(hash(null));
        assertThat(hash(List.of("  "))).isEqualTo(hash(null));
    }
    @Test
    void legacyOverloads_keepTheirExactHash() {
        String legacy = ChatRequestHash.calculate(objectMapper, "hello", "openai", "fake-openai",
                "none", List.of(), Map.of(), "principal-1", "branch-1");
        assertThat(legacy).isEqualTo(hash(null));
    }
    @Test
    void canonicalToTargets_sortsDeduplicatesAndFiltersBlanks() {
        assertThat(ChatRequestHash.canonicalToTargets(List.of("b", "a", "b", "  ", "c")))
                .containsExactly("a", "b", "c");
        assertThat(ChatRequestHash.canonicalToTargets(null)).isEmpty();
        assertThat(ChatRequestHash.canonicalToTargets(List.of())).isEmpty();
    }
    private static final String V16_PRINCIPAL = "11111111-1111-1111-1111-111111111111";
    private static final String V16_BRANCH = "22222222-2222-2222-2222-222222222222";
    private static final String V16_V2_WITH_PRINCIPAL =
            "6b4ef24474584aa3fbe4aca62dd9cc5a18adce6cb4f89292cbfac745bb7ee751";
    private static final String V16_NO_PRINCIPAL =
            "e59dc6fee74caa3779344b48e1454c6da3c9fd149aa2497bacf87285cc3de67e";
    private static final String V16_V3_MAIN_PATH =
            "42228392df6371f6fd0689b58e9aa2517d5e63c6e2a58d0b9972c2b7c3d38352";
    @Test
    void v2_withPrincipal_keepsItsExactHash() {
        String hash = ChatRequestHash.calculate(objectMapper, "hello", "openai", "gpt-4o", "none",
                List.of(), Map.of(), V16_PRINCIPAL, V16_BRANCH);
        assertThat(hash).isEqualTo(V16_V2_WITH_PRINCIPAL);
    }
    @Test
    void v2_wideOverload_withSameInputs_matchesTheNarrowOne() {
        String hash = ChatRequestHash.calculate(objectMapper, "hello", "openai", "gpt-4o", "none",
                List.of(), Map.of(), V16_PRINCIPAL, V16_BRANCH, List.of());
        assertThat(hash).isEqualTo(V16_V2_WITH_PRINCIPAL);
    }
    @Test
    void v3_mainPath_passesNullPrincipal_andDropsTheKey() {
        String hash = ChatRequestHash.calculate(objectMapper, "hello", "openai", "gpt-4o", "none",
                List.of(), Map.of(), null, V16_BRANCH, List.of());
        assertThat(hash).isEqualTo(V16_V3_MAIN_PATH);
        assertThat(hash).isNotEqualTo(V16_V2_WITH_PRINCIPAL);
    }
    @Test
    void v3_dropsTheKey_withoutDisturbingTheBareOverload() {
        String hash = ChatRequestHash.calculate(objectMapper, "hello", "openai", "gpt-4o", "none",
                List.of(), Map.of());
        assertThat(hash).isEqualTo(V16_NO_PRINCIPAL);
    }
}
