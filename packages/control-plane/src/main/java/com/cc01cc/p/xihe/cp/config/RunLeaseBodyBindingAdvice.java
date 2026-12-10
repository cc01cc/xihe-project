package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.auth.AgentRunTokenAuthentication;
import com.cc01cc.p.xihe.cp.auth.RunTokenContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdvice;

import java.lang.reflect.Method;
import java.util.Optional;
import java.util.Set;

/**
 * Binds body-carried run ids to the run Lease that authenticated the request.
 *
 * <p>{@code /internal/v1/llm/dispatch} and
 * {@code /internal/v1/provider-leases/redeem} carry their run id in the JSON
 * body. The request filter can authenticate the Lease but cannot trust a body
 * that has not been deserialized yet; without this advice a Lease for run A
 * could name run B in the body. Connection-scoped service-token calls and user
 * JWTs are untouched.</p>
 */
@ControllerAdvice
public class RunLeaseBodyBindingAdvice implements RequestBodyAdvice {

    private static final Set<String> BODY_RUN_SURFACES = Set.of(
            "/internal/v1/llm/dispatch",
            "/internal/v1/llm/embed",
            "/internal/v1/provider-leases/redeem");

    @Override
    public boolean supports(MethodParameter methodParameter, java.lang.reflect.Type targetType,
                            Class<? extends HttpMessageConverter<?>> converterType) {
        return true;
    }

    @Override
    public HttpInputMessage beforeBodyRead(HttpInputMessage inputMessage,
                                           MethodParameter parameter,
                                           java.lang.reflect.Type targetType,
                                           Class<? extends HttpMessageConverter<?>> converterType) {
        return inputMessage;
    }

    @Override
    public Object afterBodyRead(Object body, HttpInputMessage inputMessage,
                                MethodParameter parameter,
                                java.lang.reflect.Type targetType,
                                Class<? extends HttpMessageConverter<?>> converterType) {
        HttpServletRequest request = requestOf();
        if (request == null || !BODY_RUN_SURFACES.contains(request.getRequestURI())) {
            return body;
        }
        Optional<RunTokenContext> context = AgentRunTokenAuthentication.contextOf(
                SecurityContextHolder.getContext().getAuthentication());
        if (context.isEmpty()) {
            // Explicit connection-scoped service token, or a human JWT.
            return body;
        }
        String bodyRunId = runIdOf(body);
        if (bodyRunId == null || !context.get().coversRun(bodyRunId)) {
            throw new CpApiException(org.springframework.http.HttpStatus.FORBIDDEN,
                    "RUN_LEASE_SCOPE_DENIED",
                    "Body runId is outside the authenticated run Lease");
        }
        return body;
    }

    @Override
    public Object handleEmptyBody(Object body, HttpInputMessage inputMessage,
                                  MethodParameter parameter,
                                  java.lang.reflect.Type targetType,
                                  Class<? extends HttpMessageConverter<?>> converterType) {
        return body;
    }

    private static HttpServletRequest requestOf() {
        if (RequestContextHolder.getRequestAttributes()
                instanceof ServletRequestAttributes attributes) {
            return attributes.getRequest();
        }
        return null;
    }

    private static String runIdOf(Object body) {
        if (body == null) {
            return null;
        }
        try {
            Method accessor = body.getClass().getMethod("runId");
            Object value = accessor.invoke(body);
            return value instanceof String text && !text.isBlank() ? text : null;
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return null;
        }
    }
}
