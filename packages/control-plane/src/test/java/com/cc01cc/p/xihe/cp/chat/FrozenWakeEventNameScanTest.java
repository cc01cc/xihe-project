package com.cc01cc.p.xihe.cp.chat;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FrozenWakeEventNameScanTest {
    private static final Path MAIN_SOURCES = Path.of("src/main/java");
    private static final List<Path> SCANNED = List.of(
            Path.of("com/cc01cc/p/xihe/cp/chat/WakeChainService.java"),
            Path.of("com/cc01cc/p/xihe/cp/chat/WakeFanOutService.java"),
            Path.of("com/cc01cc/p/xihe/cp/chat/service/WakeDispatchService.java"));
    private static final Set<String> FROZEN_EVENT_NAMES = Set.of(
            "to_target_deferred",
            "to_target_dispatch_failed",
            "user_channel_push_failed",
            "wake_await_already_terminal",
            "wake_await_interrupted",
            "wake_await_raced_terminal",
            "wake_await_timeout",
            "wake_chain_depth_invalid",
            "wake_chain_depth_unreadable",
            "wake_chain_link",
            "wake_chain_refused",
            "wake_dispatch",
            "wake_handoff_completed",
            "wake_handoff_deferred",
            "wake_handoff_dropped",
            "wake_handoff_enqueued",
            "wake_handoff_queued",
            "wake_handoff_skipped",
            "wake_judge_failed",
            "wake_mention_unresolved",
            "wake_observe_failed",
            "wake_roster_unreadable",
            "wake_to_handoff",
            "to_target_notified",
            "to_target_suppressed",
            "to_target_already_targeted");
    private static final Set<String> RETIRED_EVENT_NAMES = Set.of(
            "notify_undeliverable",
            "wake_chain_ancestor_missing",
            "wake_chain_root_principal_missing",
            "wake_chain_policy_unreadable",
            "wake_chain_parent_invalid",
            "wake_chain_duplicate_refused",
            "wake_cc_ignored",
            "wake_cc_failed",
            "wake_cc_notify");
    private static final Pattern EVENT_TOKEN = Pattern.compile("event=([a-z][a-z0-9_]*)");
    @Test
    void emittedEventNamesAreTheFrozenSet() throws IOException {
        Map<String, Set<String>> namesByFile = new LinkedHashMap<>();
        for (Path relative : SCANNED) {
            Path file = MAIN_SOURCES.resolve(relative);
            assertTrue(Files.isRegularFile(file), "scanned source must exist: " + file.toAbsolutePath());
            namesByFile.put(relative.getFileName().toString(), eventNamesIn(
                    Files.readString(file, StandardCharsets.UTF_8)));
        }
        Set<String> actual = new LinkedHashSet<>();
        namesByFile.values().forEach(actual::addAll);
        assertEquals(FROZEN_EVENT_NAMES, actual,
                "a new event name is a contract change (design §7: 零新事件名) — carry the cause in the "
                        + "existing event's reason/outcome field instead; per file: " + namesByFile);
        Set<String> retiredStillEmitted = new LinkedHashSet<>(actual);
        retiredStillEmitted.retainAll(RETIRED_EVENT_NAMES);
        assertTrue(retiredStillEmitted.isEmpty(),
                "these names were collapsed by the V12 fix and must never come back: " + retiredStillEmitted);
    }
    private static Set<String> eventNamesIn(String source) {
        Set<String> names = new LinkedHashSet<>();
        Matcher matcher = EVENT_TOKEN.matcher(source);
        while (matcher.find()) {
            names.add(matcher.group(1));
        }
        return names;
    }
}
