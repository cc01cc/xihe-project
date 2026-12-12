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

public final class LlmUsageScanner {
    private LlmUsageScanner() {}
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
            }
        }
    }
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
