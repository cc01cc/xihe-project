package com.cc01cc.p.xihe.cp.chat;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1200 requirement 1: the chat run worker must be a virtual thread.
 *
 * <p>A behavioural assertion is not available here: a virtual thread cannot be observed through
 * {@code Thread.getAllStackTraces()} (it simply is not in that set), and asserting "the thread is
 * virtual" from inside the worker would prove nothing about the next edit. So this gate reads the
 * production source and fails if the worker factory regresses to a platform thread — the same
 * mechanically reproducible check the counter-proof in the evidence directory runs.</p>
 */
class ChatControllerRunWorkerThreadTest {

    private static final Path SOURCE =
            Path.of("src/main/java/com/cc01cc/p/xihe/cp/chat/ChatController.java");
    private static final Path PROPERTIES = Path.of("src/main/resources/application.properties");

    @Test
    void theRunWorkerIsAVirtualThreadAndThePlatformFactoryIsGone() throws IOException {
        String source = Files.readString(SOURCE, StandardCharsets.UTF_8);

        assertTrue(source.contains("Thread.ofVirtual()"),
                "requirement 1: the run worker must be built with Thread.ofVirtual()");
        assertTrue(Pattern.compile("Thread\\.ofVirtual\\(\\)\\s*\\.name\\(\"xihe-chat-\"")
                        .matcher(source).find(),
                "the worker keeps its per-run name so a stack dump still identifies the run");
        assertFalse(Pattern.compile("new Thread\\s*\\(").matcher(source).find(),
                "no platform thread factory may remain in ChatController (counter-proof: restore "
                        + "`new Thread(...)` and this gate goes red)");
    }

    @Test
    void theContainerRunsRequestsOnVirtualThreadsSoTheWorkerShareNoPinnedPlatformPool() throws IOException {
        String properties = Files.readString(PROPERTIES, StandardCharsets.UTF_8);

        assertTrue(properties.contains("spring.threads.virtual.enabled=true"),
                "health/config requests must be serviced by virtual threads, otherwise a bounded "
                        + "platform pool would put them behind the run workers");
    }
}
