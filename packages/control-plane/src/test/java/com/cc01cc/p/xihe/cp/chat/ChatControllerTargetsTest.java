package com.cc01cc.p.xihe.cp.chat;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.LoggerFactory;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

class ChatControllerTargetsTest extends ChatControllerTestBase {
    @Test
    void chat_mentioningOnlyThePrimary_doesNotSuppress() {
        AgentPrincipal primary = primaryPrincipal();
        seedAgentParticipant(primary, SessionParticipant.ROLE_MEMBER,
                SessionParticipant.RESPOND_ALWAYS, 0, true);
        AgentPrincipal member = seedMentionablePrincipal("MentionTargetC");
        seedAgentParticipant(member, SessionParticipant.ROLE_MEMBER,
                SessionParticipant.RESPOND_WHEN_MENTIONED, 1);
        Mockito.when(wakeFanOutService.fanOut(Mockito.any(), Mockito.anyString(),
                        Mockito.anyString(), Mockito.anyString(), Mockito.anyString(), Mockito.any(),
                        Mockito.any()))
                .thenReturn(WakeFanOutService.WakeHandoff.enqueued("wake:mention:test", 1, 0));
        ResponseEntity<Map> response = postChat("@ChatControllerTestPrincipal 你来说");
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        assertNull(body.get("terminalOutcome"), "an answer addressed to the PRIMARY is not suppressed");
        String runId = (String) body.get("runId");
        assertNull(jdbcTemplate.queryForObject(
                        "SELECT terminal_outcome FROM chat_runs WHERE CAST(id AS VARCHAR) = ?",
                        String.class, runId),
                "the Run must keep its normal, non-suppressed lifecycle");
    }

    @Test
    void chat_explicitEmptyTo_persistsMessageOnlyWithoutFanOutOrDispatch() {
        seedAgentParticipant(primaryPrincipal(), SessionParticipant.ROLE_MEMBER,
                SessionParticipant.RESPOND_ALWAYS, 0, true);
        ResponseEntity<Map> response = postChatWithTo("这条谁都不通知", List.of());
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        assertEquals("message_only", body.get("status"));
        assertNull(body.get("runId"), "an explicitly cleared TO creates no Run");
        assertNull(body.get("terminalOutcome"));
        assertEquals(0, sessionRunCount(), "nobody answers: an empty TO creates no Run");
        assertEquals(1, sessionMessageCount(), "the message itself is still persisted");
        Mockito.verify(wakeFanOutService, Mockito.never()).fanOut(Mockito.any(), Mockito.anyString(),
                Mockito.anyString(), Mockito.anyString(), Mockito.anyString(), Mockito.any(), Mockito.any());
    }

    @Test
    void chat_twoTargets_carriesNotifiedBucketIn202Body() {
        String[] pair = seedMentionPair("NotifiedTargetE");
        stubAgentSuccessReply();
        WakeFanOutService.TargetedWake wake = new WakeFanOutService.TargetedWake(List.of(), List.of(),
                List.of(), List.of(new WakeFanOutService.TargetedFailure(pair[1], "notify")),
                List.of(), List.of(), 1);
        doReturn(wake).when(wakeFanOutService).targetedFanOut(Mockito.any(), anyString(), anyString(),
                anyString(), anyString(), Mockito.anyList());
        ResponseEntity<Map> response = postChatWithTo("两个目标，其中一个只发通知",
                List.of(pair[0], pair[1]));
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        @SuppressWarnings("unchecked")
        List<Map<String, String>> notified = (List<Map<String, String>>) body.get("notifiedTargets");
        assertNotNull(notified, "task-53: the 202 body must carry notifiedTargets[]");
        assertEquals(1, notified.size());
        assertEquals(pair[1], notified.get(0).get("participantId"));
        assertEquals("notify", notified.get(0).get("reason"));
        assertNull(body.get("failedTargets"),
                "a delivered notice must never be reported as a failure (task-53)");
        assertNull(body.get("deferredTargets"));
    }

    @Test
    void chat_twoTargets_carriesSuppressedBucketWithDetailIn202Body() {
        String[] pair = seedMentionPair("SuppressedTargetE");
        stubAgentSuccessReply();
        WakeFanOutService.TargetedWake wake = new WakeFanOutService.TargetedWake(List.of(), List.of(),
                List.of(), List.of(), List.of(new WakeFanOutService.TargetedFailure(pair[1],
                        "skipped_muted", "respond_policy_muted")), List.of(), 1);
        doReturn(wake).when(wakeFanOutService).targetedFanOut(Mockito.any(), anyString(), anyString(),
                anyString(), anyString(), Mockito.anyList());
        ch.qos.logback.classic.Logger controllerLogger =
                (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(ChatController.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        controllerLogger.addAppender(appender);
        ResponseEntity<Map> response;
        try {
            response = postChatWithTo("两个目标，其中一个处于免打扰", List.of(pair[0], pair[1]));
        } finally {
            controllerLogger.detachAppender(appender);
        }
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        @SuppressWarnings("unchecked")
        List<Map<String, String>> suppressed = (List<Map<String, String>>) body.get("suppressedTargets");
        assertNotNull(suppressed, "task-60: the 202 body must carry suppressedTargets[]");
        assertEquals(1, suppressed.size());
        assertEquals(pair[1], suppressed.get(0).get("participantId"));
        assertEquals("skipped_muted", suppressed.get(0).get("reason"),
                "reason keeps its task-53 meaning: the coarse outcome");
        assertEquals("respond_policy_muted", suppressed.get(0).get("detail"),
                "task-60: the detail token is the machine-readable cause");
        assertNull(body.get("failedTargets"),
                "a suppressed target must never be reported as a failure (task-60)");
        assertNull(body.get("deferredTargets"));
        assertNull(body.get("notifiedTargets"));
        List<String> messages = appender.list.stream()
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage).toList();
        assertTrue(messages.stream().anyMatch(message -> message.contains("event=to_fanout_suppressed")),
                () -> "task-60: the suppression must be greppable: " + messages);
        assertTrue(messages.stream().noneMatch(
                        message -> message.contains("event=to_fanout_accounting_mismatch")),
                () -> "the conservation identity must include suppressedTargets: " + messages);
        assertTrue(appender.list.stream()
                        .noneMatch(event -> event.getLevel()
                                .isGreaterOrEqual(ch.qos.logback.classic.Level.WARN)),
                () -> "task-60: a suppression is INFO, not an alarm: " + appender.list);
    }

    @Test
    void chat_deferredBucketOmitsAbsentDetailKey() {
        String[] pair = seedMentionPair("DeferredNoDetailE");
        stubAgentSuccessReply();
        WakeFanOutService.TargetedWake wake = new WakeFanOutService.TargetedWake(List.of(), List.of(),
                List.of(new WakeFanOutService.TargetedFailure(pair[1], "deferred")), List.of(),
                List.of(), List.of(), 1);
        doReturn(wake).when(wakeFanOutService).targetedFanOut(Mockito.any(), anyString(), anyString(),
                anyString(), anyString(), Mockito.anyList());
        ResponseEntity<Map> response = postChatWithTo("两个目标，其中一个排队", List.of(pair[0], pair[1]));
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        @SuppressWarnings("unchecked")
        List<Map<String, String>> deferred = (List<Map<String, String>>) body.get("deferredTargets");
        assertNotNull(deferred);
        assertEquals(1, deferred.size());
        assertFalse(deferred.get(0).containsKey("detail"),
                "an absent detail is omitted, not serialized as null");
    }

    @Test
    void chat_toAHumanTargetNotifiesWithoutARun_evenWhenMuted() {
        SessionParticipant human = seedHumanMember(SessionParticipant.RESPOND_MUTED);
        String[] pair = seedMentionPair("HumanToTargetE");
        stubAgentSuccessReply();
        ResponseEntity<Map> response = postChatWithTo("给同事的重要通知",
                List.of(pair[1], human.getId().toString()));
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(),
                "task-65: HUMAN TO is no longer 400 INVALID_REQUEST");
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        @SuppressWarnings("unchecked")
        List<Map<String, String>> notified = (List<Map<String, String>>) body.get("notifiedTargets");
        assertNotNull(notified, "task-65: a TO'd human lands in notifiedTargets[]");
        assertEquals(1, notified.size());
        assertEquals(human.getId().toString(), notified.get(0).get("participantId"));
        assertEquals("notify", notified.get(0).get("reason"));
        assertFalse(notified.get(0).containsKey("detail"),
                "the user-channel bean is wired here, so nothing was undeliverable");
        assertNull(body.get("failedTargets"), "a notified human is never a failure");
        assertEquals(1, wakeDispatchRows(human.getId().toString(), "notify"),
                "the durable notify row is the delivery fact (not just a 202)");
        assertEquals(0, wakeDispatchRows(human.getId().toString(), "skipped_muted"),
                "user ruling: TO is the important @ — muted must not swallow it");
        @SuppressWarnings("unchecked")
        List<String> runIds = (List<String>) body.get("runIds");
        assertNotNull(runIds);
        assertEquals(1, runIds.size(), "the AGENT target gets exactly one run: " + runIds);
        assertEquals(1, jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ? "
                                + "AND CAST(agent_principal_id AS VARCHAR) = ?", Integer.class,
                        sessionId, pair[2]),
                "the AGENT target owns a run; the HUMAN target must own none");
    }

    @Test
    void chat_ccAMutedHumanStillNotifies() {
        SessionParticipant human = seedHumanMember(SessionParticipant.RESPOND_MUTED);
        stubAgentSuccessReply();
        ResponseEntity<Map> response = postChatWithCc("抄送一条普通通知",
                List.of(human.getId().toString()));
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(),
                () -> "cc of a human must be accepted: " + response.getBody());
        await().atMost(java.time.Duration.ofSeconds(20)).untilAsserted(() -> {
            assertEquals(1, wakeDispatchRows(human.getId().toString(), "notify"),
                    "user ruling: CC is an ordinary notification, not swallowed by muted");
            assertEquals(0, wakeDispatchRows(human.getId().toString(), "skipped_muted"));
        });
    }

    @Test
    void chat_ccWithoutToRidesAnAcceptedRun() {
        SessionParticipant human = seedHumanMember(SessionParticipant.RESPOND_MUTED);
        stubAgentSuccessReply();
        ResponseEntity<Map> response = postChatWithCcOnly("抄送但不明示 TO",
                List.of(human.getId().toString()));
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(),
                () -> "CC without TO must be accepted: " + response.getBody());
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        assertNotNull(body.get("runId"), "CC needs a Run id to bind its notify round");
        await().atMost(java.time.Duration.ofSeconds(20)).untilAsserted(() ->
                assertEquals(1, wakeDispatchRows(human.getId().toString(), "notify"),
                        "the durable notify row proves the CC audience was reached"));
    }

    @Test
    void chat_toHumanFirstAndAgentSecond_answersLikeAgentFirst() {
        SessionParticipant human = seedHumanMember(SessionParticipant.RESPOND_ALWAYS);
        String[] pair = seedMentionPair("HumanFirstToE");
        stubAgentSuccessReply();
        ResponseEntity<Map> agentFirst = postChatWithTo("先 agent 后真人",
                List.of(pair[1], human.getId().toString()));
        assertEquals(HttpStatus.ACCEPTED, agentFirst.getStatusCode(),
                () -> "agent-first baseline: " + agentFirst.getBody());
        ResponseEntity<Map> humanFirst = postChatWithTo("先真人后 agent",
                List.of(human.getId().toString(), pair[1]));
        assertEquals(HttpStatus.ACCEPTED, humanFirst.getStatusCode(),
                () -> "task-87: human-first must not 403 — same set, order-independent answer: "
                        + humanFirst.getBody());
        assertEquals(1, runIds(humanFirst.getBody()).size(),
                "the AGENT target answers exactly once: " + humanFirst.getBody().get("runIds"));
        assertNull(humanFirst.getBody().get("failedTargets"), "a human target is never a failure");
        assertEquals(1, notifiedTargets(humanFirst.getBody()).size());
        assertEquals(human.getId().toString(),
                notifiedTargets(humanFirst.getBody()).get(0).get("participantId"));
        assertEquals("notify", notifiedTargets(humanFirst.getBody()).get(0).get("reason"));
        assertEquals(runIds(agentFirst.getBody()).size(), runIds(humanFirst.getBody()).size(),
                "ordering must not change how many targets answer");
        assertEquals(notifiedTargets(agentFirst.getBody()).size(),
                notifiedTargets(humanFirst.getBody()).size());
        await().atMost(java.time.Duration.ofSeconds(20)).untilAsserted(() ->
                assertEquals(2, wakeDispatchRows(human.getId().toString(), "notify"),
                        "each request notifies the human exactly once"));
        assertEquals(2, jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ? "
                                + "AND CAST(agent_principal_id AS VARCHAR) = ?", Integer.class,
                        sessionId, pair[2]),
                "one answering run per request, both owned by the AGENT target");
    }

    @Test
    void chat_toHumansOnly_notifiesAndSuppressesTheRun() {
        SessionParticipant human = seedHumanMember(SessionParticipant.RESPOND_MUTED);
        stubAgentSuccessReply();
        ResponseEntity<Map> response = postChatWithTo("只发给真人的重要通知",
                List.of(human.getId().toString()));
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(),
                () -> "human-only TO: " + response.getBody());
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        assertEquals(List.of(), runIds(body), "no AGENT target ⇒ nobody answers");
        assertEquals(1, notifiedTargets(body).size(), "the addressed human still hears about it");
        assertEquals(human.getId().toString(), notifiedTargets(body).get(0).get("participantId"));
        assertEquals(ChatController.SUPPRESSED_NO_RESPONDER, body.get("terminalOutcome"));
        assertEquals(1, wakeDispatchRows(human.getId().toString(), "notify"));
        assertEquals(0, wakeDispatchRows(human.getId().toString(), "skipped_muted"),
                "TO outranks muted even when no agent answers");
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM messages WHERE CAST(session_id AS VARCHAR) = ? "
                        + "AND role = 'ASSISTANT'", Integer.class, sessionId),
                "the PRIMARY must not answer a TO set it was not part of");
    }

    @Test
    void chat_mistypedMentionFromAHuman_isProjectedOnItsOwnMessageAndAudited() {
        seedMentionPair("VisiblePeerG");
        stubAgentSuccessReply();
        ResponseEntity<Map> response = postChat("这件事我交给 @GhostWriterZ 处理吧");
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        String delivery = jdbcTemplate.queryForObject(
                "SELECT delivery::text FROM messages WHERE CAST(id AS VARCHAR) = ?", String.class,
                String.valueOf(body.get("messageId")));
        java.util.Objects.requireNonNull(delivery,
                "②：发送者自己那条消息必须带上投影；NULL 就是改之前那种「只有日志」的静默行为");
        delivery = compactJson(delivery);
        assertTrue(delivery.contains("\"unresolved\""),
                "打错的名字必须出现在发送者那条消息上，实际=" + delivery);
        assertTrue(delivery.contains("@GhostWriterZ"),
                "投影的是原文 token（不是 id、不是猜出来的名字），实际=" + delivery);
        await().atMost(java.time.Duration.ofSeconds(20)).untilAsserted(() -> {
            java.util.List<String> refused = wakeDispatchPayloads().stream()
                    .filter(payload -> payload.contains("\"outcome\":\"refused\"")
                            && payload.contains("\"reason\":\"mention_unresolved\"")
                            && payload.contains("\"triggerSource\":\"mention\""))
                    .toList();
            assertEquals(1, refused.size(),
                    "人路径的 miss 现在必须留下一条 durable 拒绝行（改之前只有日志，查不到任何行）");
            assertTrue(refused.get(0).contains("\"participantId\":\"\""),
                    "未解析 token 点名不了任何人：participantId 必须是空串，与 ① 同口径");
            assertFalse(refused.get(0).contains("GhostWriterZ"),
                    "原文 token 不许进事件流 —— 它会被喂回上下文（task-63 边界不放宽）");
        });
    }

    @Test
    void chat_resolvedMentionFromAHuman_projectsNothingAndRefusesNothing() {
        seedMentionPair("VisiblePeerH");
        stubAgentSuccessReply();
        ResponseEntity<Map> response = postChat("请 @VisiblePeerH 来看一下这条");
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        String delivery = jdbcTemplate.queryForObject(
                "SELECT delivery::text FROM messages WHERE CAST(id AS VARCHAR) = ?", String.class,
                String.valueOf(body.get("messageId")));
        assertFalse(delivery != null && delivery.contains("unresolved"),
                "点名成功 ⇒ 不造空标记，实际=" + delivery);
        await().atMost(java.time.Duration.ofSeconds(20))
                .until(() -> !wakeDispatchPayloads().isEmpty());
        assertTrue(wakeDispatchPayloads().stream().noneMatch(p -> p.contains("mention_unresolved")),
                "没有 miss ⇒ 不许留下 mention_unresolved 行");
    }

    @Test
    void chat_toTheCallersOwnParticipantIsRejectedWithAnExplicitCode() {
        SessionParticipant self = seedSelfHumanMember(5);
        stubAgentSuccessReply();
        ResponseEntity<Map> response = postChatWithTo("给未来的自己留一条",
                List.of(self.getId().toString()));
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode(),
                () -> "self-delivery must be refused, not accepted: " + response.getBody());
        assertEquals("PARTICIPANT_SELF_TARGET",
                java.util.Objects.requireNonNull(response.getBody()).get("code"));
        assertEquals(0, sessionRunCount(), "the refusal happens before any run row exists");
        assertEquals(0, sessionMessageCount(), "and before the user message is persisted");
        assertEquals(0, wakeDispatchRows(self.getId().toString(), "notify"),
                "nobody was notified — least of all the caller");
    }

    @Test
    void chat_toSelfTogetherWithAnAgentTargetRefusesTheWholeRequest() {
        String[] pair = seedMentionPair("ToSelfPlusAgentI");
        SessionParticipant self = seedSelfHumanMember(5);
        stubAgentSuccessReply();
        ResponseEntity<Map> response = postChatWithTo("通知一个智能体，顺便通知自己",
                List.of(self.getId().toString(), pair[1]));
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode(),
                () -> "a mixed self+agent set is refused whole: " + response.getBody());
        assertEquals("PARTICIPANT_SELF_TARGET",
                java.util.Objects.requireNonNull(response.getBody()).get("code"));
        assertEquals(0, sessionRunCount(), "no partial delivery: the agent target gets no run either");
        assertEquals(0, wakeDispatchRows(pair[1], "notify"));
        assertEquals(0, wakeDispatchRows(self.getId().toString(), "notify"));
    }

    @Test
    void chat_asTheAgentWhoseRowIsAlsoTheTarget_staysAccepted() {
        String[] pair = seedMentionPair("ToSelfAgentOwnerK");
        stubAgentSuccessReply();
        ResponseEntity<Map> response = postChatWithTo("以 Primary 身份发给 Primary",
                List.of(pair[0]));
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(),
                () -> "as == TO[0] for an AGENT is the normal shape: " + response.getBody());
        Map body = java.util.Objects.requireNonNull(response.getBody());
        assertEquals(1, runIds(body).size());
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ?",
                Integer.class, sessionId));
    }

    @Test
    void chat_mentioningOwnNameDoesNotNotifyTheCaller() {
        seedAgentParticipant(primaryPrincipal(), SessionParticipant.ROLE_MEMBER,
                SessionParticipant.RESPOND_ALWAYS, 10, true);
        AgentPrincipal member = seedMentionablePrincipal("MentionTargetSelfJ");
        seedAgentParticipant(member, SessionParticipant.ROLE_MEMBER,
                SessionParticipant.RESPOND_WHEN_MENTIONED, 20);
        SessionParticipant self = seedSelfHumanMember(0);
        stubAgentSuccessReply();
        ResponseEntity<Map> response =
                postChat("@" + selfDisplayName() + " @" + member.getName() + " 先记一下");
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(),
                () -> "a display name in the body is text, not an error: " + response.getBody());
        assertWakeRunAndReply(member.getId().toString());
        assertEquals(0, wakeDispatchRows(self.getId().toString(), "notify"),
                "no durable notify for the person who wrote the message");
        assertEquals(0, wakeDispatchRows(self.getId().toString(), "skipped_muted"));
    }

    @Test
    void chat_ccOwnParticipantIsIgnoredInsteadOfNotifyingTheCaller() {
        SessionParticipant self = seedSelfHumanMember(5);
        stubAgentSuccessReply();
        ResponseEntity<Map> response = postChatWithCc("抄送给自己",
                List.of(self.getId().toString()));
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(),
                () -> "cc stays lenient: " + response.getBody());
        assertEquals(0, wakeDispatchRows(self.getId().toString(), "notify"),
                "cc to yourself carries no information — it must not become a notify row");
    }

    @Test
    void chat_absentTo_persistsMessageWithoutCreatingARun() {
        seedAgentParticipant(primaryPrincipal(), SessionParticipant.ROLE_MEMBER,
                SessionParticipant.RESPOND_ALWAYS, 0, true);
        clearDefaultTo();
        ResponseEntity<Map> response = postChatWithTo("普通消息谁答", null);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        assertEquals("message_only", body.get("status"));
        assertNotNull(body.get("messageId"));
        assertNull(body.get("runId"), "message-only carries no Run id");
        assertEquals(0, sessionRunCount(), "an absent TO field must not create a Run");
        assertEquals(1, sessionMessageCount(), "the ordinary message is still persisted");
    }

    @Test
    void chat_messageOnlyDoesNotConsultLlmReadiness() {
        seedAgentParticipant(primaryPrincipal(), SessionParticipant.ROLE_MEMBER,
                SessionParticipant.RESPOND_ALWAYS, 0, true);
        clearDefaultTo();
        Session session = sessionRepository.findById(UUID.fromString(sessionId)).orElseThrow();
        session.setModelProvider(null);
        session.setModelName(null);
        session.setProviderConnectionId(null);
        session.setConnectionRevision(null);
        sessionRepository.saveAndFlush(session);
        AGENT_HEALTH.set("{\"status\":\"degraded\",\"liveness\":\"up\",\"llmReady\":\"missing_credentials\",\"configRevision\":\"test-revision\"}");
        try {
            healthMonitor.pollHealth();
            ResponseEntity<Map> response = postChatWithTo("no model needed for message-only", null);
            assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(), String.valueOf(response.getBody()));
            assertEquals("message_only", response.getBody().get("status"));
            assertNull(response.getBody().get("runId"));
        } finally {
            AGENT_HEALTH.set("{\"status\":\"ok\",\"liveness\":\"up\",\"llmReady\":\"ready\",\"configRevision\":\"test-revision\"}");
            AGENT_AVAILABLE.set(true);
            healthMonitor.pollHealth();
        }
    }

    @Test
    void chat_messageOnlyDoesNotRequireAContextTemplateBinding() {
        seedAgentParticipant(primaryPrincipal(), SessionParticipant.ROLE_MEMBER,
                SessionParticipant.RESPOND_ALWAYS, 0, true);
        clearDefaultTo();
        Session session = sessionRepository.findById(UUID.fromString(sessionId)).orElseThrow();
        session.setContextTemplateLayer(null);
        session.setContextTemplateId(null);
        session.setContextTemplateVersion(null);
        sessionRepository.saveAndFlush(session);
        ResponseEntity<Map> response = postChatWithTo("message-only without a context template", null);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals("message_only", response.getBody().get("status"));
        assertNull(response.getBody().get("runId"));
        assertEquals(1, sessionMessageCount(), "the user message is still persisted");
    }

    @Test
    void chat_pureChatWithoutTo_persistsMessageOnly() {
        String pureSessionId = UUID.randomUUID().toString();
        Session pure = new Session(null, userId, "Pure Chat");
        pure.setId(UUID.fromString(pureSessionId));
        pure.setConfigSnapshot(objectMapper.createObjectNode());
        ChatBindingTestSupport.bind(pure, chatConnection(), apiRequestTemplates);
        sessionRepository.save(pure);
        bindPrimaryParticipant(pureSessionId, sessionPrincipal.getId().toString());
        clearDefaultTo(pureSessionId);
        String pureBranchId = branchPathService.ensureRootBranchId(pureSessionId);
        Map<String, Object> request = new java.util.LinkedHashMap<>();
        request.put("sessionId", pureSessionId);
        request.put("content", "纯 chat 无 TO 面");
        request.put("userId", userId);
        request.put("branchId", pureBranchId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        assertEquals("message_only", body.get("status"));
        assertNotNull(body.get("messageId"));
        assertNull(body.get("runId"), "message-only carries no Run id");
        assertEquals(0, jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ?",
                        Integer.class, pureSessionId),
                "pure-chat with no TO must not create a Run");
        assertEquals(1, jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM messages WHERE CAST(session_id AS VARCHAR) = ?",
                        Integer.class, pureSessionId),
                "the ordinary message is still persisted");
        Mockito.verify(wakeFanOutService, Mockito.never()).fanOut(Mockito.any(), Mockito.anyString(),
                Mockito.anyString(), Mockito.anyString(), Mockito.anyString(), Mockito.any(), Mockito.any());
    }

    @Test
    void chat_withoutTo_mentioningAnother_treatsTheMentionAsTheTurnTarget() {
        String[] pair = seedMentionPair("MentionTargetG");
        clearDefaultTo();
        stubAgentSuccessReply();
        ResponseEntity<Map> response = postChatWithoutTo("@MentionTargetG 你来答这个");
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        Map body = java.util.Objects.requireNonNull(response.getBody());
        assertNotNull(body.get("runId"), "the mentioned Agent owns the turn");
        assertRunAndReply((String) body.get("runId"), pair[2]);
        assertEquals(2, sessionMessageCount(), "user message + the mentioned Agent's reply");
    }

    @Test
    void chat_whenTheHandoffCannotBeEnqueued_fallsBackToAnsweringInsteadOfLosingTheMessage() {
        seedMentionPair("MentionTargetH");
        Mockito.when(wakeFanOutService.fanOut(Mockito.any(), Mockito.anyString(),
                        Mockito.anyString(), Mockito.anyString(), Mockito.anyString(), Mockito.any(),
                        Mockito.any()))
                .thenReturn(WakeFanOutService.WakeHandoff.skipped("no_recipients"));
        stubAgentSuccessReply();
        ResponseEntity<Map> response = postChat("@MentionTargetH 你来答这个");
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        assertNull(body.get("terminalOutcome"),
                "a hand-off that could not be enqueued must not suppress the answer");
    }

    @Test
    void mentionRosterFailureIsLoggedWithCorrelationAndDispatchStillAccepted() {
        ch.qos.logback.classic.Logger controllerLogger =
                (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(ChatController.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        controllerLogger.addAppender(appender);
        try {
            doThrow(new RuntimeException("roster-down"))
                    .when(sessionParticipantService)
                    .list(anyString(), anyString(), anyString());
            HttpHeaders headers = new HttpHeaders();
            headers.setBearerAuth(authToken);
            headers.setContentType(MediaType.APPLICATION_JSON);
            ResponseEntity<Map> response = restClient.exchange(baseUrl + "/api/v1/chat",
                    HttpMethod.POST,
                    chatEntity(Map.of("sessionId", sessionId, "branchId", branchId,
                            "content", "@Ghost 看一下", "workspaceId", workspaceId,
                            "userId", userId), headers),
                    Map.class);
            assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(),
                    "roster 故障必须降级放行，不能 500");
            assertTrue(appender.list.stream().anyMatch(event -> {
                String message = event.getFormattedMessage();
                return message.contains("event=participant_roster_unavailable")
                        && message.contains("sessionId=" + sessionId)
                        && message.contains("requestId=")
                        && !message.contains("requestId=null");
            }), () -> "warn 缺失或不带关联 id: " + appender.list);
        } finally {
            controllerLogger.detachAppender(appender);
            reset(sessionParticipantService);
        }
    }
}
