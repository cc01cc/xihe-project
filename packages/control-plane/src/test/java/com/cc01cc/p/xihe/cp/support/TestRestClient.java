package com.cc01cc.p.xihe.cp.support;

import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.lang.Nullable;
import org.springframework.web.client.DefaultResponseErrorHandler;
import org.springframework.web.client.ResponseErrorHandler;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Test-side synchronous HTTP client backed by Spring's RestClient.
 *
 * <p>Keeps the small synchronous convenience surface used by the CP integration
 * tests while every request is executed by RestClient. Error handling and
 * interceptors can be configured before a request; the client is rebuilt for
 * each call so those test fixtures stay simple and deterministic.</p>
 */
public final class TestRestClient implements RestClient {

    private final List<ClientHttpRequestInterceptor> interceptors = new ArrayList<>();
    private ClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
    private ResponseErrorHandler errorHandler;
    private boolean lenientStatusHandling;
    private boolean failOnServerErrorsOnly;

    public TestRestClient() {
    }

    public TestRestClient(ClientHttpRequestFactory requestFactory) {
        this.requestFactory = requestFactory;
    }

    public static RestClient.Builder builder() {
        return RestClient.builder().requestFactory(new SimpleClientHttpRequestFactory());
    }

    public List<ClientHttpRequestInterceptor> getInterceptors() {
        return interceptors;
    }

    public void setErrorHandler(ResponseErrorHandler errorHandler) {
        this.errorHandler = errorHandler;
        this.lenientStatusHandling = false;
        this.failOnServerErrorsOnly = false;
    }

    public void setLenientStatusHandling(boolean lenientStatusHandling) {
        this.lenientStatusHandling = lenientStatusHandling;
        this.failOnServerErrorsOnly = false;
        this.errorHandler = null;
    }

    /**
     * Return every 4xx response as a ResponseEntity while keeping 5xx failures as exceptions.
     * This is the shape most controller tests need: they assert on 400/401/403/404/409 bodies,
     * while an unexpected upstream 5xx should still fail loudly.
     */
    public void setFailOnServerErrorsOnly() {
        this.failOnServerErrorsOnly = true;
        this.lenientStatusHandling = false;
        this.errorHandler = null;
    }

    public void setRequestFactory(ClientHttpRequestFactory requestFactory) {
        this.requestFactory = requestFactory;
    }

    public RestClient restClient() {
        return restClientBuilder().build();
    }

    public RestClient.Builder restClientBuilder() {
        RestClient.Builder builder = RestClient.builder().requestFactory(requestFactory);
        for (ClientHttpRequestInterceptor interceptor : interceptors) {
            builder.requestInterceptor(interceptor);
        }
        if (lenientStatusHandling) {
            // 4xx/5xx must come back as a ResponseEntity the test can assert on. A no-op
            // ErrorHandler does not suppress the throw in this Spring version; the pair
            // predicate (status, headers) => false is what marks the response as non-error.
            builder.defaultStatusHandler(response -> false, (request, response) -> {
            });
        } else if (failOnServerErrorsOnly) {
            // Spring 7 appends its built-in throwing handler after custom defaults, so a
            // selective default predicate cannot stop 4xx from throwing. Suppress status errors
            // here, then re-add the 5xx throw per response spec where the body is read.
            builder.defaultStatusHandler(new ResponseErrorHandler() {
                @Override
                public boolean hasError(org.springframework.http.client.ClientHttpResponse response) {
                    return false;
                }

                @Override
                public void handleError(java.net.URI url, HttpMethod method,
                                        org.springframework.http.client.ClientHttpResponse response) {
                }
            });
        } else if (errorHandler != null) {
            // Spring 7 evaluates defaultStatusHandlers first and then appends its own throwing
            // handler, so a custom predicate that answers true for a status ends the chain (no
            // throw); one that answers false does NOT — the built-in throw still runs. The
            // "noErrorClient" idiom therefore needs a positive match on every status when its
            // hasError(...) says "not an error". hasError=true stops at the custom status handler
            // and never reaches the built-in throw.
            builder.defaultStatusHandler(
                    status -> !hasError(errorHandler, status),
                    (request, response) -> {
                    });
        } else {
            builder.defaultStatusHandler(new DefaultResponseErrorHandler());
        }
        return builder;
    }

    private RestClient.ResponseSpec retrieve(RestClient.RequestHeadersSpec<?> request) {
        if (lenientStatusHandling) {
            return request.retrieve().onStatus(status -> true, (httpRequest, response) -> {
            });
        }
        if (!failOnServerErrorsOnly) {
            return request.retrieve();
        }
        return request.retrieve().onStatus(
                status -> true,
                (httpRequest, response) -> {
                    if (!response.getStatusCode().is5xxServerError()) {
                        return;
                    }
                    byte[] body = response.getBody().readAllBytes();
                    throw org.springframework.web.client.HttpServerErrorException.create(
                            response.getStatusCode(), response.getStatusText(), response.getHeaders(),
                            body, java.nio.charset.StandardCharsets.UTF_8);
                });
    }

    @Override
    public RequestHeadersUriSpec<?> get() {
        return restClient().get();
    }

    @Override
    public RequestHeadersUriSpec<?> head() {
        return restClient().head();
    }

    @Override
    public RequestBodyUriSpec post() {
        return restClient().post();
    }

    @Override
    public RequestBodyUriSpec put() {
        return restClient().put();
    }

    @Override
    public RequestBodyUriSpec patch() {
        return restClient().patch();
    }

    @Override
    public RequestHeadersUriSpec<?> delete() {
        return restClient().delete();
    }

    @Override
    public RequestHeadersUriSpec<?> options() {
        return restClient().options();
    }

    @Override
    public RequestBodyUriSpec method(HttpMethod method) {
        return restClient().method(method);
    }

    @Override
    public Builder mutate() {
        return restClient().mutate();
    }

    public <T> ResponseEntity<T> exchange(
            String url,
            HttpMethod method,
            @Nullable HttpEntity<?> requestEntity,
            Class<T> responseType,
            Object... uriVariables) {
        RestClient.RequestBodySpec request = restClient()
                .method(method)
                .uri(url, uriVariables);
        applyRequestEntity(request, requestEntity);
        return retrieve(request).toEntity(responseType);
    }

    public <T> ResponseEntity<T> exchange(
            String url,
            HttpMethod method,
            @Nullable HttpEntity<?> requestEntity,
            ParameterizedTypeReference<T> responseType,
            Object... uriVariables) {
        RestClient.RequestBodySpec request = restClient()
                .method(method)
                .uri(url, uriVariables);
        applyRequestEntity(request, requestEntity);
        return retrieve(request).toEntity(responseType);
    }

    public <T> ResponseEntity<T> exchange(
            String url,
            HttpMethod method,
            @Nullable HttpEntity<?> requestEntity,
            Class<T> responseType,
            Map<String, ?> uriVariables) {
        RestClient.RequestBodySpec request = restClient()
                .method(method)
                .uri(url, uriVariables);
        applyRequestEntity(request, requestEntity);
        return retrieve(request).toEntity(responseType);
    }

    public <T> ResponseEntity<T> exchange(
            String url,
            HttpMethod method,
            @Nullable HttpEntity<?> requestEntity,
            ParameterizedTypeReference<T> responseType,
            Map<String, ?> uriVariables) {
        RestClient.RequestBodySpec request = restClient()
                .method(method)
                .uri(url, uriVariables);
        applyRequestEntity(request, requestEntity);
        return retrieve(request).toEntity(responseType);
    }

    public <T> ResponseEntity<T> exchange(
            URI url,
            HttpMethod method,
            @Nullable HttpEntity<?> requestEntity,
            Class<T> responseType) {
        RestClient.RequestBodySpec request = restClient()
                .method(method)
                .uri(url);
        applyRequestEntity(request, requestEntity);
        return retrieve(request).toEntity(responseType);
    }

    public <T> ResponseEntity<T> exchange(
            URI url,
            HttpMethod method,
            @Nullable HttpEntity<?> requestEntity,
            ParameterizedTypeReference<T> responseType) {
        RestClient.RequestBodySpec request = restClient()
                .method(method)
                .uri(url);
        applyRequestEntity(request, requestEntity);
        return retrieve(request).toEntity(responseType);
    }

    public <T> ResponseEntity<T> getForEntity(String url, Class<T> responseType, Object... uriVariables) {
        return exchange(url, HttpMethod.GET, null, responseType, uriVariables);
    }

    public <T> ResponseEntity<T> getForEntity(
            String url,
            Class<T> responseType,
            Map<String, ?> uriVariables) {
        return exchange(url, HttpMethod.GET, null, responseType, uriVariables);
    }

    public <T> T getForObject(String url, Class<T> responseType, Object... uriVariables) {
        return getForEntity(url, responseType, uriVariables).getBody();
    }

    public <T> ResponseEntity<T> postForEntity(
            String url,
            @Nullable Object request,
            Class<T> responseType,
            Object... uriVariables) {
        return exchange(url, HttpMethod.POST, asEntity(request), responseType, uriVariables);
    }

    public <T> T postForObject(
            String url,
            @Nullable Object request,
            Class<T> responseType,
            Object... uriVariables) {
        return postForEntity(url, request, responseType, uriVariables).getBody();
    }

    private static HttpEntity<?> asEntity(@Nullable Object request) {
        return request instanceof HttpEntity<?> entity ? entity : new HttpEntity<>(request);
    }

    private static boolean hasError(ResponseErrorHandler handler,
                                    org.springframework.http.HttpStatusCode status) {
        try {
            return handler.hasError(new StatusOnlyClientHttpResponse(status));
        } catch (java.io.IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
    }

    /**
     * The status predicate only needs the status code. Tests write {@code hasError} against
     * either {@code HttpStatusCode} or {@code ClientHttpResponse}; this proxy satisfies both
     * without re-reading the body or closing the real response.
     */
    private static final class StatusOnlyClientHttpResponse
            implements org.springframework.http.client.ClientHttpResponse {

        private final org.springframework.http.HttpStatusCode status;

        StatusOnlyClientHttpResponse(org.springframework.http.HttpStatusCode status) {
            this.status = status;
        }

        @Override
        public org.springframework.http.HttpStatusCode getStatusCode() {
            return status;
        }

        @Override
        public String getStatusText() {
            return "";
        }

        @Override
        public void close() {
        }

        @Override
        public org.springframework.http.HttpHeaders getHeaders() {
            return new org.springframework.http.HttpHeaders();
        }

        @Override
        public java.io.InputStream getBody() {
            return java.io.InputStream.nullInputStream();
        }
    }

    private static void applyRequestEntity(
            RestClient.RequestBodySpec request,
            @Nullable HttpEntity<?> requestEntity) {
        if (requestEntity == null) {
            return;
        }
        HttpHeaders headers = requestEntity.getHeaders();
        if (!headers.isEmpty()) {
            request.headers(target -> target.addAll(headers));
        }
        if (requestEntity.getBody() != null) {
            request.body(requestEntity.getBody());
        }
    }
}
