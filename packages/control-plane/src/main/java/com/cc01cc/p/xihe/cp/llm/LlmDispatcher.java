package com.cc01cc.p.xihe.cp.llm;

import com.cc01cc.p.xihe.cp.egress.OutboundHttpExecutor;
import com.cc01cc.p.xihe.cp.egress.OutboundHttpResponse;
import com.cc01cc.p.xihe.cp.llm.LlmDispatchResolver.AttemptContext;
import tools.jackson.databind.ObjectMapper;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntConsumer;

@Service
public class LlmDispatcher {
    private static final int CHUNK = 8192;
    private static final int MAX_ERROR_BODY = 64 * 1024;
    private static final String OPERATION_CHAT = "chat";
    private static final String OPERATION_EMBEDDING = "embedding";
    private final LlmDispatchResolver resolver;
    private final LlmDispatchRecorder recorder;
    private final ObjectMapper mapper;
    private final long timeoutSeconds;
    private final LlmRetrySettings retrySettings;
    private final OutboundHttpExecutor httpExecutor;
    @Autowired
    public LlmDispatcher(LlmDispatchResolver resolver,
                         LlmDispatchRecorder recorder,
                         ObjectMapper mapper,
                         @Value("${cp.llm.dispatch-timeout-seconds:60}") long timeoutSeconds,
                         @Value("${cp.llm.retry.max-attempts:3}") int retryMaxAttempts,
                         @Value("${cp.llm.retry.budget-ms:20000}") long retryBudgetMs,
                         @Value("${cp.llm.retry.initial-backoff-ms:500}") long retryInitialBackoffMs,
                         @Value("${cp.llm.retry.max-backoff-ms:8000}") long retryMaxBackoffMs,
                         @Value("${cp.llm.retry.multiplier:2.0}") double retryMultiplier,
                         OutboundHttpExecutor httpExecutor) {
        this(resolver, recorder, mapper, timeoutSeconds,
                new LlmRetrySettings(retryMaxAttempts, retryBudgetMs, retryInitialBackoffMs,
                        retryMaxBackoffMs, retryMultiplier).normalized(), httpExecutor);
    }
    LlmDispatcher(LlmDispatchResolver resolver,
                  LlmDispatchRecorder recorder,
                  ObjectMapper mapper,
                  long timeoutSeconds,
                  LlmRetrySettings retrySettings,
                  OutboundHttpExecutor httpExecutor) {
        this.resolver = resolver;
        this.recorder = recorder;
        this.mapper = mapper;
        this.timeoutSeconds = timeoutSeconds;
        this.retrySettings = retrySettings;
        this.httpExecutor = httpExecutor;
    }
    public LlmDispatchResult dispatch(LlmDispatchRequest request, IntConsumer statusSink, OutputStream out)
            throws IOException, InterruptedException {
        return forward(request, statusSink, out, OPERATION_CHAT);
    }
    public LlmDispatchResult embed(LlmDispatchRequest request, IntConsumer statusSink, OutputStream out)
            throws IOException, InterruptedException {
        return forward(request, statusSink, out, OPERATION_EMBEDDING);
    }
    private LlmDispatchResult forward(LlmDispatchRequest request, IntConsumer statusSink,
                                      OutputStream out, String expectedOperation)
            throws IOException, InterruptedException {
        AttemptContext ctx = resolver.resolve(request, expectedOperation);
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
        } catch (Throwable failure) { // OK: 兜住 retry 包装的受检异常，四个分支全部重抛或转结构化错误，无吞没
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
    private LlmDispatchResult attempt(AttemptContext ctx, IntConsumer statusSink, OutputStream out,
                                      int attemptNo, long deadlineNanos,
                                      AtomicLong retryAfter) throws IOException, InterruptedException {
        long start = System.nanoTime();
        byte[] payload = ctx.payload();
        OutboundHttpResponse response;
        try {
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("Content-Type", "application/json");
            headers.put("Accept", ctx.stream() ? "text/event-stream" : "application/json");
            headers.putAll(ctx.transportHeaders());
            headers.putAll(ctx.authHeaders());
            response = httpExecutor.execute(ctx.target(), ctx.proxySelection(), "POST", headers, payload,
                    Duration.ofSeconds(10), Duration.ofSeconds(timeoutSeconds));
        } catch (IOException transportFailure) {
            long totalMs = elapsedMs(start);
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
                                                    OutboundHttpResponse response, int status,
                                                    long start, long deadlineNanos,
                                                    AtomicLong retryAfter) throws IOException {
        byte[] errorBody = readBounded(response.body());
        long totalMs = elapsedMs(start);
        record(ctx, attemptNo, status, false, 0, totalMs, LlmUsage.EMPTY, "http_" + status);
        Long after = parseRetryAfter(response.firstHeader("Retry-After"));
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
    private LlmDispatchResult relay(AttemptContext ctx, OutputStream out, int attemptNo,
                                    OutboundHttpResponse response, int status, long start)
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
        if (ctx.run() != null) {
            recorder.recordAttempt(ctx.run(), ctx.apiTypeId(), ctx.apiTypeVersion(), ctx.model(),
                    ctx.payload(), status, streamed, ttftMs, totalMs, usage, ctx.schemeToken(),
                    attemptNo, outcome);
        } else {
            recorder.recordLeaseAttempt(ctx.leaseIdentity(), ctx.apiTypeId(), ctx.apiTypeVersion(),
                    ctx.model(), ctx.payload(), status, streamed, ttftMs, totalMs, usage,
                    ctx.schemeToken(), attemptNo, outcome);
        }
    }
    private boolean canRetry(int attemptNo, long deadlineNanos) {
        return attemptNo < retrySettings.maxAttempts() && System.nanoTime() < deadlineNanos;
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
            return null;
        }
    }
    private static long elapsedMs(long startNanos) {
        return Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
    }
}
