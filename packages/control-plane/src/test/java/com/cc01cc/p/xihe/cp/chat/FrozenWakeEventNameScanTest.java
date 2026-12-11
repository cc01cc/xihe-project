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

/**
 * PLAN-0630 V12 (design §7, D30-12): <b>零新事件名</b> as a static gate.
 *
 * <p>The verification finding was that M3/M5b emitted eight brand-new event names, each of which
 * would have to be synced into {@code spec/protocol/event-stream.md} and every consumer/alert rule.
 * The fix collapsed them into the pre-existing {@code [LIFECYCLE] service=cp event=…} envelope plus
 * a {@code reason}/{@code outcome} field, so the observable name set is the one that existed before
 * the PLAN.</p>
 *
 * <p>This gate scans the three source files that own the wake surface and pins the exact set of
 * {@code event=} tokens. Anything new fails here, which is the point: a new event name is a contract
 * change and must be argued in {@code design.md} first, then added to this list with that
 * justification. Runtime call-site assertions cannot catch this (log lines are not mockable
 * contracts); the durable append name is independently pinned by
 * {@link WakeChainServiceTest#onlyExistingEventNamesAreAppended()}.</p>
 *
 * <p>{@code wake_roster_unreadable} predates the M3/M5b work in this PLAN (PLAN-0630 M1-B, the
 * swallowed-roster-read diagnostic required by the exception-audit rule), so it is part of the
 * frozen baseline rather than a retired name.</p>
 */
class FrozenWakeEventNameScanTest {

    /** Surefire runs with the module directory as the working directory. */
    private static final Path MAIN_SOURCES = Path.of("src/main/java");

    private static final List<Path> SCANNED = List.of(
            Path.of("com/cc01cc/p/xihe/cp/chat/WakeChainService.java"),
            Path.of("com/cc01cc/p/xihe/cp/chat/WakeFanOutService.java"),
            Path.of("com/cc01cc/p/xihe/cp/chat/service/WakeDispatchService.java"));

    /**
     * The frozen observable event-name surface.
     *
     * <p>Baseline = the eleven names that existed before PLAN-0630 M3/M5b. PLAN-0660 M1/M2
     * (wake handoff / deferred delivery / user-channel push diagnostics, 2026-11-04) deliberately
     * added the {@code wake_handoff_*} / {@code to_target_*} / {@code wake_to_handoff} /
     * {@code user_channel_push_failed} / {@code wake_observe_failed} /
     * {@code wake_await_*_terminal} names; they are <b>registered here explicitly</b> — the gate's
     * purpose is that a new name is a contract change which has to be argued and recorded, not that
     * the set can never grow. The same change renamed {@code wake_recipient_failed} to
     * {@code to_target_dispatch_failed}.</p>
     */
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
            // D-1571 (task-190) registrations: these two split "not a failure" out of failedTargets[]
            // (task-60 suppression / task-53 HUMAN notify). Collapsing them back into
            // to_target_dispatch_failed would reintroduce the exact defect those cards fixed — an
            // ERROR-level "failed" line for a target that deliberately was not woken / was reached by
            // a notification — so the names are registered here with this justification instead.
            "to_target_notified",
            "to_target_suppressed",
            // task-2232: a duplicate hand-off is a delivered fact, not a failure or suppression.
            // WakeFanOutService keeps it in its own alreadyTargeted bucket so the model cannot say
            // "WorkerA did not start" when WorkerA's run already exists. Fold it back only with a
            // design change that restores that lost visibility.
            "to_target_already_targeted");

    /**
     * Names that must never come back.
     *
     * <p>The first eight are the ones the implementation invented; V12 collapsed every one of them.
     * {@code notify_undeliverable} is the D-1571 (task-190) fold-back: task-65's intent was visibility
     * (warn -&gt; error), not a rename, and spec/session/chat-session.md:43 requires new semantics to
     * reuse the existing envelope's outcome/reason fields — so that line is the frozen
     * {@code user_channel_push_failed} token at ERROR level with {@code reason=user_channel_absent |
     * principal_missing}, and the invented name must not return.</p>
     */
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
