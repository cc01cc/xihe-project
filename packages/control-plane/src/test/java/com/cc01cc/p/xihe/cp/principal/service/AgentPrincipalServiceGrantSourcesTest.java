package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.policy.GrantSources;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentPrincipalServiceGrantSourcesTest {
    static Stream<String> persistedSources() {
        return GrantSources.EVALUATION_SOURCES.stream();
    }
    @ParameterizedTest(name = "source={0} keeps its own label")
    @MethodSource("persistedSources")
    void persistedRowKeepsItsOwnLabel(String source) {
        UUID id = UUID.randomUUID();
        Map<String, String> labels = AgentPrincipalService.grantSources(List.of(row(source, id)), List.of());
        assertEquals(Map.of(id.toString(), source), labels,
                "a persisted row must be labelled with its own source, never with a fallback");
    }
    @Test
    void orgUnitLabelIsPreservedWhenSuchARowEverCarriesAnId() {
        UUID id = UUID.randomUUID();
        Map<String, String> labels = AgentPrincipalService.grantSources(List.of(row(GrantSources.ORG_UNIT, id)), List.of());
        assertEquals(Map.of(id.toString(), GrantSources.ORG_UNIT), labels);
    }
    @Test
    void outOfVocabularyAndNullSourcesAnswerUnknown() {
        UUID unknownId = UUID.randomUUID();
        UUID tempId = UUID.randomUUID();
        UUID nullId = UUID.randomUUID();
        Map<String, String> labels = AgentPrincipalService.grantSources(
                List.of(row("mystery", unknownId), row(GrantSources.SESSION_TEMP, tempId),
                        row(null, nullId)), List.of());
        assertEquals(GrantSources.UNKNOWN, labels.get(unknownId.toString()));
        assertEquals(GrantSources.UNKNOWN, labels.get(tempId.toString()));
        assertEquals(GrantSources.UNKNOWN, labels.get(nullId.toString()));
        assertEquals(3, labels.size());
        assertFalse(labels.containsValue(GrantSources.PRESET),
                "unknown 必须是 unknown，不是任何真实来源的默认回落");
    }
    @Test
    void emptyListsAnswerEmptyMapNotNull() {
        Map<String, String> labels = AgentPrincipalService.grantSources(List.of(), List.of());
        assertNotNull(labels, "契约：grantSources 恒在，空态是 {}，不是 null");
        assertTrue(labels.isEmpty());
    }
    @Test
    void nullIdRowIsSkippedWhileSiblingsSurvive() {
        UUID kept = UUID.randomUUID();
        Map<String, String> labels = AgentPrincipalService.grantSources(
                List.of(row(GrantSources.PRESET, null), row(GrantSources.TEMPLATE, kept)),
                List.of(row(GrantSources.ORG_UNIT, null)));
        assertEquals(Map.of(kept.toString(), GrantSources.TEMPLATE), labels);
        assertEquals(1, labels.size(), "null-id 合成行不得贡献任何键");
    }
    @Test
    void duplicateRowKeepsOneKeyFirstLabelWins() {
        UUID id = UUID.randomUUID();
        Map<String, String> labels = AgentPrincipalService.grantSources(
                List.of(row(GrantSources.PRESET, id)), List.of(row(GrantSources.TEMPLATE, id)));
        assertEquals(Map.of(id.toString(), GrantSources.PRESET), labels);
        assertEquals(1, labels.size());
    }
    @Test
    void keySetEqualsTheUnionOfBothIdListsDroppingNullIds() {
        UUID principalA = UUID.randomUUID();
        UUID principalB = UUID.randomUUID();
        UUID bindingA = UUID.randomUUID();
        List<AuthorizationGrant> rows = List.of(row(GrantSources.PRESET, principalA),
                row(GrantSources.AGENT_DEFAULT, principalB), row(GrantSources.PRESET, null));
        List<AuthorizationGrant> expanded = List.of(row(GrantSources.ORG_UNIT, null),
                row(GrantSources.SPAWN, bindingA));
        Map<String, String> labels = AgentPrincipalService.grantSources(rows, expanded);
        Set<String> expected = new LinkedHashSet<>();
        expected.add(principalA.toString());
        expected.add(principalB.toString());
        expected.add(bindingA.toString());
        assertEquals(expected, labels.keySet(),
                "grantSources 的键集必须恰好是两数组去 null 后的并集（缺键=漏标、多键=drift）");
        assertEquals(3, labels.size());
        Set<String> vocabulary = new LinkedHashSet<>(GrantSources.PROVENANCE_SOURCES);
        vocabulary.add(GrantSources.UNKNOWN);
        assertTrue(vocabulary.containsAll(labels.values()),
                () -> "labels escaped the vocabulary: " + labels.values());
    }
    private static AuthorizationGrant row(String source, UUID id) {
        AuthorizationGrant grant = new AuthorizationGrant();
        grant.setId(id);
        grant.setSource(source);
        return grant;
    }
}
