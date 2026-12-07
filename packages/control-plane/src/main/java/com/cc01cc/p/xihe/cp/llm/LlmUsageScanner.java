package com.cc01cc.p.xihe.cp.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Extracts provider usage from the raw response while the bytes are relayed byte-for-byte
 * (task-1201). Never mutates or re-serializes the body.
 *
 * <p>The three wire families carry usage under different keys. Mapping mirrors the Agent's
 * {@code _reported(...)} tables in {@code llm/api_sender.py} so CP self-scanning and the Agent's
 * report land on the same four normalized counter names:</p>
 * <ul>
 *   <li>{@code chat-completions}: {@code prompt_tokens}/{@code completion_tokens}, cache in
 *       {@code prompt_tokens_details.cached_tokens};</li>
 *   <li>{@code anthropic-messages}: {@code input_tokens}/{@code output_tokens}, cache in
 *       {@code cache_read_input_tokens}/{@code cache_creation_input_tokens};</li>
 *   <li>{@code responses}: {@code input_tokens}/{@code output_tokens}, cache in
 *       {@code input_tokens_details.cached_tokens};</li>
 *   <li>{@code dashscope-multimodal-embedding}: {@code input_tokens}/{@code output_tokens}.</li>
 *   <li>{@code openai-embeddings}: {@code prompt_tokens} only — an embedding call has no
 *       completion side, so {@code output_tokens} stays null rather than 0 (task-1252).</li>
 * </ul>
 */
public final class LlmUsageScanner {

    private LlmUsageScanner() {}

    /** Map one provider {@code usage} node to the normalized four-counter record. */
    public static LlmUsage fromUsageNode(String shape, JsonNode usage) {
        if (usage == null || !usage.isObject()) {
            return LlmUsage.EMPTY;
        }
        return switch (shape == null ? "" : shape) {
            case "chat-completions" -> new LlmUsage(
                    counter(usage, "prompt_tokens"),
                    counter(usage, "completion_tokens"),
                    counter(usage.path("prompt_tokens_details"), "cached_tokens"),
                    null);
            case "anthropic-messages" -> new LlmUsage(
                    counter(usage, "input_tokens"),
                    counter(usage, "output_tokens"),
                    counter(usage, "cache_read_input_tokens"),
                    counter(usage, "cache_creation_input_tokens"));
            case "responses" -> new LlmUsage(
                    counter(usage, "input_tokens"),
                    counter(usage, "output_tokens"),
                    counter(usage.path("input_tokens_details"), "cached_tokens"),
                    null);
            /*
             * Embeddings report the input side under two different names depending on family, and
             * never produce output tokens. Reading only one name would silently record null usage
             * for the other family, so both are accepted and the missing one stays null.
             */
            case "openai-embeddings" -> {
                Long input = counter(usage, "prompt_tokens");
                if (input == null) {
                    input = counter(usage, "input_tokens");
                }
                Long cacheRead = counter(usage.path("prompt_tokens_details"), "cached_tokens");
                if (cacheRead == null) {
                    cacheRead = counter(usage, "cache_read_input_tokens");
                }
                yield new LlmUsage(input, null, cacheRead, null);
            }
            default -> new LlmUsage(
                    counter(usage, "input_tokens"),
                    counter(usage, "output_tokens"),
                    counter(usage, "cache_read_input_tokens"),
                    counter(usage, "cache_write_input_tokens"));
        };
    }

    private static Long counter(JsonNode node, String field) {
        if (node == null || node.isMissingNode()) {
            return null;
        }
        JsonNode value = node.path(field);
        return value.isNumber() ? value.asLong() : null;
    }

    /**
     * Incremental SSE scanner. Bytes are handed in exactly as read off the wire; the scanner keeps a
     * line buffer purely to locate {@code data:} payloads and never touches what is forwarded.
     * The last observed usage wins (streamed responses repeat the cumulative counter).
     */
    public static final class StreamScanner {

        private final String shape;
        private final ObjectMapper mapper;
        private final Utf8StreamDecoder decoder = new Utf8StreamDecoder();
        private final StringBuilder line = new StringBuilder();
        private LlmUsage latest = LlmUsage.EMPTY;

        public StreamScanner(String shape, ObjectMapper mapper) {
            this.shape = shape;
            this.mapper = mapper;
        }

        /** Feed forwarded bytes; parsing failures are ignored (usage is best-effort, never fatal). */
        public void feed(byte[] buffer, int offset, int length) {
            consume(decoder.feed(buffer, offset, length));
        }

        private void consume(String text) {
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c == '\n') {
                    consumeLine();
                } else if (c != '\r') {
                    line.append(c);
                }
            }
        }

        /** Flush any trailing partial line (a non-SSE body arrives as one unterminated blob). */
        public void finish() {
            consume(decoder.finish());
            if (line.length() > 0) {
                consumeLine();
            }
        }

        public LlmUsage latest() {
            return latest;
        }

        private void consumeLine() {
            String raw = line.toString();
            line.setLength(0);
            String trimmed = raw.stripLeading();
            String json;
            if (trimmed.startsWith("data:")) {
                json = trimmed.substring("data:".length()).trim();
            } else if (trimmed.startsWith("{")) {
                json = trimmed;
            } else {
                return;
            }
            if (json.isEmpty() || "[DONE]".equals(json)) {
                return;
            }
            try {
                JsonNode node = mapper.readTree(json);
                JsonNode usage = node.path("usage");
                LlmUsage mapped = fromUsageNode(shape, usage);
                if (!mapped.isEmpty()) {
                    latest = mapped;
                }
            } catch (Exception ignored) {
                // best-effort: a non-JSON data line is not a usage carrier
            }
        }
    }

    /**
     * Incremental UTF-8 decoder. A chunk may end in the middle of a multi-byte code point, so the
     * unconsumed tail is carried into the next {@link #feed(byte[], int, int)} call.
     */
    static final class Utf8StreamDecoder {

        private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        private byte[] pending = new byte[0];

        String feed(byte[] buffer, int offset, int length) {
            Objects.checkFromIndexSize(offset, length, buffer.length);
            ByteBuffer input = inputWithPending(buffer, offset, length);
            CharBuffer output = CharBuffer.allocate(input.remaining() + 1);
            CoderResult result = decoder.decode(input, output, false);
            throwIfError(result);
            pending = remainingBytes(input);
            output.flip();
            return output.toString();
        }

        String finish() {
            ByteBuffer input = inputWithPending(new byte[0], 0, 0);
            CharBuffer output = CharBuffer.allocate(input.remaining() + 1);
            CoderResult result = decoder.decode(input, output, true);
            throwIfError(result);
            result = decoder.flush(output);
            throwIfError(result);
            pending = remainingBytes(input);
            output.flip();
            return output.toString();
        }

        private ByteBuffer inputWithPending(byte[] buffer, int offset, int length) {
            if (pending.length == 0) {
                return ByteBuffer.wrap(buffer, offset, length);
            }
            ByteBuffer input = ByteBuffer.allocate(pending.length + length);
            input.put(pending);
            input.put(buffer, offset, length);
            input.flip();
            return input;
        }

        private static byte[] remainingBytes(ByteBuffer input) {
            byte[] remaining = new byte[input.remaining()];
            input.get(remaining);
            return remaining;
        }

        private static void throwIfError(CoderResult result) {
            if (!result.isError()) {
                return;
            }
            try {
                result.throwException();
            } catch (CharacterCodingException e) {
                throw new IllegalStateException("Unexpected UTF-8 decoding failure", e);
            }
        }
    }
}
