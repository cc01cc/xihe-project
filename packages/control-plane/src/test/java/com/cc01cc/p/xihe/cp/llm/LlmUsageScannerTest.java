package com.cc01cc.p.xihe.cp.llm;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1201: CP's self-scan must map all three provider families (and cache counters) onto the same
 * four normalized names the Agent reports, with "absent" distinct from "zero".
 */
class LlmUsageScannerTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private LlmUsage scan(String shape, String usageJson) {
        try {
            return LlmUsageScanner.fromUsageNode(shape, mapper.readTree(usageJson));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void chatCompletionsMapsPromptCompletionAndCached() {
        LlmUsage usage = scan("chat-completions",
                "{\"prompt_tokens\":12,\"completion_tokens\":34,"
                        + "\"prompt_tokens_details\":{\"cached_tokens\":7}}");
        assertEquals(12L, usage.inputTokens());
        assertEquals(34L, usage.outputTokens());
        assertEquals(7L, usage.cacheReadInputTokens());
        assertNull(usage.cacheWriteInputTokens());
    }

    @Test
    void anthropicMapsCacheReadAndWrite() {
        LlmUsage usage = scan("anthropic-messages",
                "{\"input_tokens\":100,\"output_tokens\":20,"
                        + "\"cache_read_input_tokens\":30,\"cache_creation_input_tokens\":5}");
        assertEquals(100L, usage.inputTokens());
        assertEquals(20L, usage.outputTokens());
        assertEquals(30L, usage.cacheReadInputTokens());
        assertEquals(5L, usage.cacheWriteInputTokens());
    }

    @Test
    void responsesMapsInputOutputAndCached() {
        LlmUsage usage = scan("responses",
                "{\"input_tokens\":40,\"output_tokens\":8,"
                        + "\"input_tokens_details\":{\"cached_tokens\":16}}");
        assertEquals(40L, usage.inputTokens());
        assertEquals(8L, usage.outputTokens());
        assertEquals(16L, usage.cacheReadInputTokens());
    }

    @Test
    void dashscopeMapsInputOutput() {
        LlmUsage usage = scan("dashscope-multimodal-embedding",
                "{\"input_tokens\":9,\"output_tokens\":0}");
        assertEquals(9L, usage.inputTokens());
        assertEquals(0L, usage.outputTokens());
        assertTrue(usage.cacheReadInputTokens() == null);
    }

    @Test
    void absentCountersStayNullNotZero() {
        LlmUsage usage = scan("chat-completions", "{}");
        assertTrue(usage.isEmpty());
    }

    // task-1252: the embedding family reports the input side under two different names and never
    // produces an output side. A zero outputTokens would be read downstream as "model generated 0
    // tokens", so it must stay null.
    @Test
    void openaiEmbeddingsMapsPromptTokensAndKeepsOutputNull() {
        LlmUsage usage = scan("openai-embeddings", "{\"prompt_tokens\":7}");
        assertEquals(7L, usage.inputTokens());
        assertTrue(usage.outputTokens() == null, "an embedding has no completion side");
        assertEquals(7L, usage.totalTokens());
    }

    @Test
    void openaiEmbeddingsFallsBackToInputTokensAndCacheNames() {
        LlmUsage usage = scan("openai-embeddings",
                "{\"input_tokens\":11,\"cache_read_input_tokens\":4}");
        assertEquals(11L, usage.inputTokens());
        assertEquals(4L, usage.cacheReadInputTokens());
        assertTrue(usage.outputTokens() == null);
    }

    @Test
    void openaiEmbeddingsWithoutUsageStaysEmpty() {
        LlmUsage usage = scan("openai-embeddings", "{}");
        assertTrue(usage.isEmpty());
        assertTrue(usage.totalTokens() == null);
    }

    @Test
    void streamScannerReadsUsageFromDataLinesOnly() {
        LlmUsageScanner.StreamScanner scanner = new LlmUsageScanner.StreamScanner("chat-completions", mapper);
        feed(scanner, "event: message\n");
        feed(scanner, "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\n");
        feed(scanner, "data: {\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":6}}\n\n");
        feed(scanner, "data: [DONE]\n\n");
        scanner.finish();
        assertEquals(5L, scanner.latest().inputTokens());
        assertEquals(6L, scanner.latest().outputTokens());
    }

    @Test
    void streamScannerSurvivesChunksSplitMidLine() {
        LlmUsageScanner.StreamScanner scanner = new LlmUsageScanner.StreamScanner("anthropic-messages", mapper);
        feed(scanner, "data: {\"usage\":{\"input_tokens\":");
        feed(scanner, "3,\"output_tokens\":4}}\n\n");
        scanner.finish();
        assertEquals(3L, scanner.latest().inputTokens());
        assertEquals(4L, scanner.latest().outputTokens());
    }

    @Test
    void streamScannerDecodesEveryUtf8ByteBoundary() {
        String text = "data: {\"note\":\"中🙂é\",\"usage\":"
                + "{\"prompt_tokens\":11,\"completion_tokens\":22}}\n\n";
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        LlmUsageScanner.StreamScanner whole = new LlmUsageScanner.StreamScanner("chat-completions", mapper);
        feed(whole, text);
        whole.finish();
        assertEquals(11L, whole.latest().inputTokens());
        for (int split = 1; split < bytes.length; split++) {
            LlmUsageScanner.Utf8StreamDecoder decoder = new LlmUsageScanner.Utf8StreamDecoder();
            String decoded = decoder.feed(bytes, 0, split)
                    + decoder.feed(bytes, split, bytes.length - split)
                    + decoder.finish();
            assertEquals(text, decoded, "decoded split at byte " + split);
            LlmUsageScanner.StreamScanner scanner = new LlmUsageScanner.StreamScanner("chat-completions", mapper);
            scanner.feed(bytes, 0, split);
            scanner.feed(bytes, split, bytes.length - split);
            scanner.finish();
            assertEquals(11L, scanner.latest().inputTokens(), "split at byte " + split);
            assertEquals(22L, scanner.latest().outputTokens(), "split at byte " + split);
        }
    }

    @Test
    void utf8DecoderPreservesMultibyteCharactersAcrossEveryByteBoundary() {
        String text = "ASCII|中|🙂|é|终";
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        for (int split = 1; split < bytes.length; split++) {
            LlmUsageScanner.Utf8StreamDecoder decoder = new LlmUsageScanner.Utf8StreamDecoder();
            String first = decoder.feed(bytes, 0, split);
            String second = decoder.feed(bytes, split, bytes.length - split);
            assertEquals(text, first + second + decoder.finish(), "split at byte " + split);
        }
    }

    @Test
    void streamScannerDecodesOneByteChunks() {
        String text = "data: {\"note\":\"中🙂é\",\"usage\":"
                + "{\"prompt_tokens\":31,\"completion_tokens\":41}}\n\n";
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        LlmUsageScanner.StreamScanner scanner = new LlmUsageScanner.StreamScanner("chat-completions", mapper);
        for (int i = 0; i < bytes.length; i++) {
            scanner.feed(bytes, i, 1);
        }
        scanner.finish();
        assertEquals(31L, scanner.latest().inputTokens());
        assertEquals(41L, scanner.latest().outputTokens());
    }

    private void feed(LlmUsageScanner.StreamScanner scanner, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        scanner.feed(bytes, 0, bytes.length);
    }
}
