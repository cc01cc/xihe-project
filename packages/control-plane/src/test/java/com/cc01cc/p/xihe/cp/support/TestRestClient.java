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
    }

    public void setLenientStatusHandling(boolean lenientStatusHandling) {
        this.lenientStatusHandling = lenientStatusHandling;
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
            builder.defaultStatusHandler(status -> status.is4xxClientError(), (request, response) -> {
            });
        } else if (errorHandler != null) {
            builder.defaultStatusHandler(errorHandler);
        } else {
            builder.defaultStatusHandler(new DefaultResponseErrorHandler());
        }
        return builder;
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
        return request.retrieve().toEntity(responseType);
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
        return request.retrieve().toEntity(responseType);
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
        return request.retrieve().toEntity(responseType);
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
        return request.retrieve().toEntity(responseType);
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
        return request.retrieve().toEntity(responseType);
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
        return request.retrieve().toEntity(responseType);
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
