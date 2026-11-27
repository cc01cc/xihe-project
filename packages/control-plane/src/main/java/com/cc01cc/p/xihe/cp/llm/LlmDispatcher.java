package com.cc01cc.p.xihe.cp.llm;

import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.provider.ApiInputTypeService;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;
import com.cc01cc.p.xihe.cp.provider.ProviderCredentialAccess;
import com.cc01cc.p.xihe.cp.repository.ChatRunRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntConsumer;

/**
 * CP-side LLM passthrough (task-1201) with a bounded, three-condition retry gate (task-1233).
 *
 * <p><b>Retryable:</b> (1) the connection fails before any response byte exists; (2) the provider
 * answers 429/5xx <i>before</i> generation starts. <b>Never retryable:</b> once the request bytes have
 * left us — a started stream, or any failure after the connection was accepted — a failure stays a
 * failure, because replaying it risks billing for work the provider may already have done.</p>
 *
 * <p><b>Body is still read-only:</b> every attempt sends the same {@code payload} array, so each
 * attempt carries the identical sha256 the Agent rendered.</p>
 *
 * <p><b>No buffering:</b> the successful attempt flushes each chunk as it is read.</p>
 */
@Service
public class LlmDispatcher {

    private static final int CHUNK = 8192;
    private static final int MAX_ERROR_BODY = 64 * 1024;
    /** Registry {@code operation} values (task-1252): an endpoint may only dispatch its own family. */
    private static final String OPERATION_CHAT = "chat";
    private static final String OPERATION_EMBEDDING = "embedding";

    private final ChatRunRepository chatRuns;
    private final ProviderConnectionService connections;
    private final ProviderCredentialAccess credentials;
    private final ApiInputTypeService apiTypes;
    private final LlmDispatchRecorder recorder;
    private final ObjectMapper mapper;
    private final long timeoutSeconds;
    private final LlmRetrySettings retrySettings;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @Autowired
    public LlmDispatcher(ChatRunRepository chatRuns,
                         ProviderConnectionService connections,
                         ProviderCredentialAccess credentials,
                         ApiInputTypeService apiTypes,
                         LlmDispatchRecorder recorder,
                         ObjectMapper mapper,
                         @Value("${cp.llm.dispatch-timeout-seconds:60}") long timeoutSeconds,
                         @Value("${cp.llm.retry.max-attempts:3}") int retryMaxAttempts,
                         @Value("${cp.llm.retry.budget-ms:20000}") long retryBudgetMs,
                         @Value("${cp.llm.retry.initial-backoff-ms:500}") long retryInitialBackoffMs,
                         @Value("${cp.llm.retry.max-backoff-ms:8000}") long retryMaxBackoffMs,
                         @Value("${cp.llm.retry.multiplier:2.0}") double retryMultiplier) {
        this(chatRuns, connections, credentials, apiTypes, recorder, mapper, timeoutSeconds,
                new LlmRetrySettings(retryMaxAttempts, retryBudgetMs, retryInitialBackoffMs,
                        retryMaxBackoffMs, retryMultiplier).normalized());
    }

    /** Test seam: the retry settings are passed in already normalized. */
    LlmDispatcher(ChatRunRepository chatRuns,
                  ProviderConnectionService connections,
                  ProviderCredentialAccess credentials,
                  ApiInputTypeService apiTypes,
                  LlmDispatchRecorder recorder,
                  ObjectMapper mapper,
                  long timeoutSeconds,
                  LlmRetrySettings retrySettings) {
        this.chatRuns = chatRuns;
        this.connections = connections;
        this.credentials = credentials;
        this.apiTypes = apiTypes;
        this.recorder = recorder;
        this.mapper = mapper;
        this.timeoutSeconds = timeoutSeconds;
        this.retrySettings = retrySettings;
    }

    /** Forward one dispatch, retrying only while the three-condition gate allows it. */
    public LlmDispatchResult dispatch(LlmDispatchRequest request, IntConsumer statusSink, OutputStream out)
            throws IOException, InterruptedException {
        return forward(request, statusSink, out, OPERATION_CHAT);
    }

    /**
     * Forward one embedding request (task-1252). Same body-read-only, same credential handling, same
     * three-condition retry gate as {@link #dispatch}: the only differences are that the apiType must
     * be declared {@code operation=embedding} and that a streaming body is rejected (the embedding
     * wire family has no stream shape, so accepting one would relay a partial body as if complete).
     */
    public LlmDispatchResult embed(LlmDispatchRequest request, IntConsumer statusSink, OutputStream out)
            throws IOException, InterruptedException {
        return forward(request, statusSink, out, OPERATION_EMBEDDING);
    }

    private LlmDispatchResult forward(LlmDispatchRequest request, IntConsumer statusSink,
                                      OutputStream out, String expectedOperation)
            throws IOException, InterruptedException {
        AttemptContext ctx = resolve(request, expectedOperation);
        AtomicInteger attemptNo = new AtomicInteger();
        AtomicLong retryAfter = new AtomicLong(-1L);
        long deadlineNanos = System.nanoTime()
                + (retrySettings.enabled() ? retrySettings.budgetMs() : 0L) * 1_000_000L;
        if (!retrySettings.enabled()) {
            return attempt(ctx, statusSink, out, 1, deadlineNanos, retryAfter);
        }
        RetryConfig config = RetryConfig.<LlmDispatchResult>custom()
                .maxAttempts(retrySettings.maxAttempts())
                .failAfterMaxAttempts(false)
                .intervalFunction(retrySettings.backoff(deadlineNanos, retryAfter))
                .retryOnException(t -> t instanceof RetryableAttemptException)
                .build();
        Retry retry = Retry.of("cp-llm-dispatch", config);
        try {
            return retry.executeCheckedSupplier(() -> attempt(ctx, statusSink, out,
                    attemptNo.incrementAndGet(), deadlineNanos, retryAfter));
        } catch (Throwable failure) {
            if (failure instanceof RetryableAttemptException exhausted) {
                return relayFinalError(exhausted, statusSink, out);
            }
            if (failure instanceof IOException io) {
                throw io;
            }
            if (failure instanceof InterruptedException interrupted) {
                throw interrupted;
            }
            if (failure instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("LLM dispatch failed", failure);
        }
    }

    /** Run exactly one outbound attempt and record it (success or failure). */
    private LlmDispatchResult attempt(AttemptContext ctx, IntConsumer statusSink, OutputStream out,
                                      int attemptNo, long deadlineNanos,
                                      AtomicLong retryAfter) throws IOException, InterruptedException {
        long start = System.nanoTime();
        byte[] payload = ctx.payload();
        HttpResponse<InputStream> response;
        try {
            response = http.send(buildRequest(ctx, payload), HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException transportFailure) {
            long totalMs = elapsedMs(start);
            /*
             * Condition 1 is "the connection failed", not "send() threw". A dead port never wrote a
             * request byte; a request that was accepted and then timed out (or died mid-header) may
             * already have been consumed by the provider, so replaying it risks double billing.
             * Measured on JDK 25 (evidence/…/send-failure-taxonomy.txt): a dead port surfaces as
             * ConnectException, while an abort after the request was written surfaces as
             * IOException("HTTP/1.1 header parser received no bytes") or HttpTimeoutException.
             */
            boolean neverConnected = connectionNeverEstablished(transportFailure);
            record(ctx, attemptNo, 0, false, 0, totalMs, LlmUsage.EMPTY,
                    neverConnected ? "connect_failed" : "transport_failed");
            if (neverConnected && canRetry(attemptNo, deadlineNanos)) {
                throw new RetryableAttemptException(0, new byte[0], null, totalMs,
                        "connect failed", transportFailure);
            }
            throw transportFailure;
        }
        int status = response.statusCode();
        if (status == 429 || status >= 500) {
            return handleRetryableStatus(ctx, statusSink, out, attemptNo, response, status,
                    start, deadlineNanos, retryAfter);
        }
        statusSink.accept(status);
        return relay(ctx, out, attemptNo, response, status, start);
    }

    /** True only when no request byte can have reached the provider (D-1954 condition 1). */
    private static boolean connectionNeverEstablished(IOException failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConnectException
                    || cause instanceof HttpConnectTimeoutException
                    || cause instanceof NoRouteToHostException
                    || cause instanceof UnknownHostException) {
                return true;
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return false;
    }

    private LlmDispatchResult handleRetryableStatus(AttemptContext ctx, IntConsumer statusSink,
                                                    OutputStream out, int attemptNo,
                                                    HttpResponse<InputStream> response, int status,
                                                    long start, long deadlineNanos,
                                                    AtomicLong retryAfter) throws IOException {
        byte[] errorBody = readBounded(response.body());
        long totalMs = elapsedMs(start);
        record(ctx, attemptNo, status, false, 0, totalMs, LlmUsage.EMPTY, "http_" + status);
        Long after = parseRetryAfter(response.headers().firstValue("Retry-After").orElse(null));
        if (canRetry(attemptNo, deadlineNanos)) {
            if (after != null) {
                retryAfter.set(after);
            }
            throw new RetryableAttemptException(status, errorBody, after, totalMs,
                    "provider answered " + status + " before generation");
        }
        statusSink.accept(status);
        out.write(errorBody);
        out.flush();
        return new LlmDispatchResult(status, false, 0, totalMs, LlmUsage.EMPTY);
    }

    /** Relay a started response byte-for-byte. A failure here is terminal (never retried). */
    private LlmDispatchResult relay(AttemptContext ctx, OutputStream out, int attemptNo,
                                    HttpResponse<InputStream> response, int status, long start)
            throws IOException {
        LlmUsageScanner.StreamScanner scanner =
                new LlmUsageScanner.StreamScanner(ctx.shape(), mapper);
        long ttftMs = -1;
        byte[] buffer = new byte[CHUNK];
        try (InputStream in = response.body()) {
            int read;
            while ((read = in.read(buffer)) > 0) {
                if (ttftMs < 0) {
                    ttftMs = elapsedMs(start);
                }
                out.write(buffer, 0, read);
                out.flush();
                scanner.feed(buffer, 0, read);
            }
        } catch (IOException midStream) {
            record(ctx, attemptNo, status, true, Math.max(ttftMs, 0), elapsedMs(start),
                    LlmUsage.EMPTY, "stream_aborted");
            throw midStream;
        }
        scanner.finish();
        LlmDispatchResult result = new LlmDispatchResult(status, ctx.stream(),
                Math.max(ttftMs, 0), elapsedMs(start), scanner.latest());
        record(ctx, attemptNo, status, true, result.ttftMs(), result.totalMs(), result.usage(), "streamed");
        return result;
    }

    private LlmDispatchResult relayFinalError(RetryableAttemptException exhausted,
                                              IntConsumer statusSink, OutputStream out)
            throws IOException {
        if (exhausted.transportCause() != null) {
            throw exhausted.transportCause();
        }
        statusSink.accept(exhausted.httpStatus());
        out.write(exhausted.errorBody());
        out.flush();
        return new LlmDispatchResult(exhausted.httpStatus(), false, 0, exhausted.elapsed(),
                LlmUsage.EMPTY);
    }

    private void record(AttemptContext ctx, int attemptNo, int status, boolean streamed,
                        long ttftMs, long totalMs, LlmUsage usage, String outcome) {
        recorder.recordAttempt(ctx.run(), ctx.apiTypeId(), ctx.apiTypeVersion(), ctx.model(),
                ctx.payload(), status, streamed, ttftMs, totalMs, usage, ctx.schemeToken(),
                attemptNo, outcome);
    }

    private boolean canRetry(int attemptNo, long deadlineNanos) {
        return attemptNo < retrySettings.maxAttempts() && System.nanoTime() < deadlineNanos;
    }

    private HttpRequest buildRequest(AttemptContext ctx, byte[] payload) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(ctx.uri())
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("Content-Type", "application/json")
                .header("Accept", ctx.stream() ? "text/event-stream" : "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload));
        ctx.authHeaders().forEach(builder::header);
        return builder.build();
    }

    private AttemptContext resolve(LlmDispatchRequest request, String expectedOperation) {
        if (request == null || isBlank(request.runId())) {
            throw new LlmDispatchException(HttpStatus.BAD_REQUEST, "LLM_DISPATCH_RUN_REQUIRED",
                    "runId is required");
        }
        if (isBlank(request.apiTypeId()) || request.apiTypeVersion() == null
                || request.connectionRevision() == null) {
            throw new LlmDispatchException(HttpStatus.BAD_REQUEST, "LLM_DISPATCH_FIELDS_REQUIRED",
                    "apiTypeId, apiTypeVersion and connectionRevision are required");
        }
        ChatRun run;
        try {
            run = chatRuns.findById(UUID.fromString(request.runId()))
                    .orElseThrow(() -> new LlmDispatchException(HttpStatus.NOT_FOUND,
                            "LLM_DISPATCH_RUN_NOT_FOUND", "run not found"));
        } catch (IllegalArgumentException badUuid) {
            throw new LlmDispatchException(HttpStatus.BAD_REQUEST, "LLM_DISPATCH_RUN_INVALID",
                    "runId is not a UUID");
        }
        if (isBlank(run.getProviderConnectionId())) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "PROVIDER_CONNECTION_UNAVAILABLE",
                    "run has no bound provider connection");
        }
        ProviderConnection connection;
        try {
            connection = connections.requireUsableForOwner(
                    run.getProviderConnectionId(), run.getUserId(), run.getWorkspaceId());
        } catch (IllegalArgumentException notUsable) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "PROVIDER_CONNECTION_UNAVAILABLE",
                    "provider connection is not ready or not accessible");
        }
        long revision = request.connectionRevision();
        if ((run.getConnectionRevision() != null && run.getConnectionRevision() != revision)
                || connection.getRevision() != revision) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "STALE_PROVIDER_CONNECTION",
                    "provider connection revision mismatch");
        }
        if (!request.apiTypeId().equals(connection.getApiTypeId())
                || connection.getApiTypeVersion() != request.apiTypeVersion()) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "API_TYPE_MISMATCH",
                    "provider connection is bound to a different API Type");
        }
        Map<String, Object> definition = apiTypes.require(request.apiTypeId(), request.apiTypeVersion());
        // The endpoint chooses the wire family; the registry is the authority on the apiType. A chat
        // apiType must not be sent to /embed and vice versa, otherwise a caller could push an
        // embedding body at a chat endpoint and get a relayed 4xx counted as embedding usage.
        String operation = String.valueOf(definition.get("operation"));
        if (!expectedOperation.equals(operation)) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "API_TYPE_OPERATION_MISMATCH",
                    "apiType " + request.apiTypeId() + " is operation=" + operation
                            + ", this endpoint serves " + expectedOperation);
        }
        String shape = String.valueOf(definition.get("shape"));
        String path = String.valueOf(definition.get("path"));
        String requiredSuffix = String.valueOf(definition.get("requiredBaseSuffix"));
        LlmAuthScheme scheme;
        try {
            scheme = LlmAuthScheme.parse(String.valueOf(definition.get("authScheme")));
        } catch (IllegalArgumentException badScheme) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "API_TYPE_AUTH_SCHEME_INVALID",
                    badScheme.getMessage());
        }
        String baseUrl = connection.getBaseUrl();
        if (isBlank(baseUrl) || !baseUrl.stripTrailing().endsWith(requiredSuffix)) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "PROVIDER_BASE_URL_INVALID",
                    "provider base URL does not end with " + requiredSuffix);
        }
        byte[] payload = request.bodyBytes();
        if (payload.length == 0) {
            throw new LlmDispatchException(HttpStatus.BAD_REQUEST, "LLM_DISPATCH_BODY_REQUIRED",
                    "rendered request body is empty");
        }
        if (OPERATION_EMBEDDING.equals(expectedOperation) && readBoolean(payload, "stream")) {
            // The embedding family has no streamShape; relaying a half-body as a complete vector
            // response would be worse than refusing it.
            throw new LlmDispatchException(HttpStatus.BAD_REQUEST, "LLM_EMBED_STREAM_UNSUPPORTED",
                    "embedding requests must not set stream=true");
        }
        String apiKey = connection.getCredentialId() == null
                ? null
                : credentials.decryptForDelivery(connection.getCredentialId());
        return new AttemptContext(run, request.apiTypeId(), request.apiTypeVersion(),
                shape, readString(payload, "model"), readBoolean(payload, "stream"), payload,
                URI.create(baseUrl.stripTrailing() + path), scheme.headers(apiKey), scheme.token());
    }

    private static byte[] readBounded(InputStream stream) throws IOException {
        try (stream) {
            ByteArrayOutputStream sink = new ByteArrayOutputStream();
            byte[] buffer = new byte[CHUNK];
            int read;
            while (sink.size() < MAX_ERROR_BODY && (read = stream.read(buffer)) > 0) {
                sink.write(buffer, 0, read);
            }
            return sink.toByteArray();
        }
    }

    private static Long parseRetryAfter(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            long seconds = Long.parseLong(value.trim());
            return seconds < 0 ? null : seconds * 1000L;
        } catch (NumberFormatException notNumeric) {
            // HTTP-date form is not produced by the providers we target; fall back to backoff.
            return null;
        }
    }

    private String readString(byte[] payload, String field) {
        JsonNode node = parseQuietly(payload);
        JsonNode value = node == null ? null : node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }

    private boolean readBoolean(byte[] payload, String field) {
        JsonNode node = parseQuietly(payload);
        JsonNode value = node == null ? null : node.get(field);
        return value != null && value.isBoolean() && value.asBoolean();
    }

    private JsonNode parseQuietly(byte[] payload) {
        try {
            return mapper.readTree(payload);
        } catch (IOException notJson) {
            return null;
        }
    }

    private static long elapsedMs(long startNanos) {
        return Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /** Everything one dispatch needs, resolved once and reused by every attempt. */
    private record AttemptContext(
            ChatRun run,
            String apiTypeId,
            int apiTypeVersion,
            String shape,
            String model,
            boolean stream,
            byte[] payload,
            URI uri,
            Map<String, String> authHeaders,
            String schemeToken) {}
}
