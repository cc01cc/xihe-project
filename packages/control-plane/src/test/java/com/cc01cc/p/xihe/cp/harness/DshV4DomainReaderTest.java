package com.cc01cc.p.xihe.cp.harness;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DshV4DomainReaderTest {

    @TempDir
    Path temp;

    @Test
    void readsRootTreeTasksTodosEventsAndDiffSources() throws Throwable {
        Path file = temp.resolve("sessions/--H-test--/root");
        HarnessZstdFixture.write(file.resolve("session.v4.jsonl.zstd"),
                header("root", "", "", 0),
                "{\"type\":\"session/title\",\"seq\":1,\"data\":{\"title\":\"Root work\"}}",
                "{\"type\":\"user/message\",\"seq\":2,"
                        + "\"data\":{\"source\":{\"kind\":\"user\"},"
                        + "\"content\":[{\"type\":\"text\",\"text\":\"plan it\"}]}}",
                task(3, "team-1", "t1", 1, "pending", false),
                task(4, "team-1", "t1", 2, "in_progress", false),
                task(5, "team-1", "t2", 1, "deleted", true),
                "{\"type\":\"todo/write\",\"seq\":10,\"data\":{\"todos\":["
                        + "{\"content\":\"old\",\"status\":\"pending\"}]}}",
                "{\"type\":\"todo/write\",\"seq\":20,\"data\":{\"todos\":["
                        + "{\"content\":\"latest\",\"status\":\"completed\"}]}}",
                "{\"type\":\"subagent/catalog\",\"seq\":21,\"data\":{"
                        + "\"childId\":\"child\",\"label\":\"Worker\",\"mode\":\"builder\"}}",
                "{\"type\":\"approval/asked\",\"seq\":22,\"data\":{\"id\":\"a1\"}}",
                "{\"type\":\"approval/decided\",\"seq\":23,\"data\":{\"id\":\"a1\"}}",
                "{\"type\":\"job/registered\",\"seq\":24,\"data\":{\"id\":\"j1\"}}",
                "{\"type\":\"job/settled\",\"seq\":25,\"data\":{\"id\":\"j1\"}}",
                "{\"type\":\"workspace/changes\",\"seq\":26,\"data\":{\"turn\":7}}",
                "{\"type\":\"tool/ptc-dispatch\",\"seq\":27,\"data\":{\"name\":\"edit\","
                        + "\"meta\":{\"diffs\":[{\"path\":\"a.txt\"}]}}}",
                "{\"type\":\"assistant/message\",\"seq\":28,\"data\":{\"message\":{"
                        + "\"content\":[{\"type\":\"text\",\"text\":\"done\"}]}}}");

        DshV4Domain domain = new DshV4DomainReader()
                .read(file.resolve("session.v4.jsonl.zstd"), "root");

        assertEquals("root", domain.sourceSessionId());
        assertEquals("", domain.session().parentSessionId());
        assertEquals(0, domain.session().delegationDepth());
        assertEquals("Root work", domain.session().title());
        assertEquals(2, domain.tasks().size());
        DshV4Domain.Task task = domain.tasks().stream()
                .filter(row -> row.taskId().equals("t1")).findFirst().orElseThrow();
        assertEquals(2, task.revision());
        assertEquals("in_progress", task.status());
        assertTrue(task.sourceSeqFirst() <= task.sourceSeqLast());
        assertTrue(domain.tasks().stream()
                .filter(row -> row.taskId().equals("t2")).findFirst().orElseThrow().deleted());
        assertEquals(1, domain.todos().size());
        assertEquals("latest", domain.todos().getFirst().content());
        assertEquals(20, domain.todos().getFirst().snapshotSeq());
        assertEquals(1, domain.subagents().size());
        assertEquals("child", domain.subagents().getFirst().childSessionId());
        assertTrue(domain.events().stream()
                .anyMatch(event -> event.eventType().equals("approval/asked")));
        assertTrue(domain.events().stream()
                .anyMatch(event -> event.eventType().equals("job/settled")));
        DshV4Domain.Event changes = domain.events().stream()
                .filter(event -> event.eventType().equals("workspace/changes"))
                .findFirst().orElseThrow();
        assertTrue(changes.dataJson().contains("\"turn\""));
        assertFalse(changes.dataJson().contains("diffs"));
        DshV4Domain.Event tool = domain.events().stream()
                .filter(event -> event.eventType().equals("tool/ptc-dispatch"))
                .findFirst().orElseThrow();
        assertTrue(tool.dataJson().contains("diffs"));
        assertTrue(tool.contentText().contains("diffs"));
    }

    @Test
    void childAndGrandchildKeepHeaderTreeFields() throws Throwable {
        Path child = temp.resolve("sessions/--H-test--/child");
        HarnessZstdFixture.write(child.resolve("session.v4.jsonl.zstd"),
                header("child", "root", "subagent", 1));
        Path grandchild = temp.resolve("sessions/--H-test--/grandchild");
        HarnessZstdFixture.write(grandchild.resolve("session.v4.jsonl.zstd"),
                header("grandchild", "child", "subagent", 2));

        DshV4Domain childDomain = new DshV4DomainReader()
                .read(child.resolve("session.v4.jsonl.zstd"), "child");
        DshV4Domain grandchildDomain = new DshV4DomainReader()
                .read(grandchild.resolve("session.v4.jsonl.zstd"), "grandchild");

        assertEquals("root", childDomain.session().parentSessionId());
        assertEquals("subagent", childDomain.session().origin());
        assertEquals(1, childDomain.session().delegationDepth());
        assertEquals(1, childDomain.edges().size());
        assertEquals("root", childDomain.edges().getFirst().parentSessionId());
        assertEquals(2, grandchildDomain.session().delegationDepth());
    }

    private static String header(String id, String parent, String origin, int depth) {
        return "{\"type\":\"session\",\"version\":4,\"id\":\"" + id + "\","
                + (parent.isBlank() ? "" : "\"parentSession\":\"" + parent + "\","
                        + "\"origin\":\"" + origin + "\",")
                + "\"delegationDepth\":" + depth + ",\"createdAt\":1000,"
                + "\"cwd\":\"H:/work\",\"agentPreset\":\"lead\"}";
    }

    private static String task(
            long seq, String teamId, String taskId, long revision,
            String status, boolean deleted) {
        return "{\"type\":\"team/task\",\"seq\":" + seq + ",\"data\":{\"version\":2,"
                + "\"teamId\":\"" + teamId + "\",\"task\":{\"id\":\"" + taskId + "\","
                + "\"revision\":" + revision + ",\"subject\":\"S " + taskId + "\","
                + "\"description\":\"D\",\"status\":\"" + status + "\","
                + "\"blockedBy\":[],\"writeScopes\":[\"src/\"]}}}";
    }
}
