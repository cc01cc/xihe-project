package com.cc01cc.p.xihe.cp;

import com.cc01cc.p.xihe.cp.logging.RequestIdFilter;
import org.slf4j.MDC;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import java.time.Duration;

@Configuration
public class AppConfig {
    private static SimpleClientHttpRequestFactory runtimeRequestFactory(int readTimeoutSeconds) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(2));
        factory.setReadTimeout(Duration.ofSeconds(readTimeoutSeconds));
        return factory;
    }
    private static RestClient.Builder restClientBuilder(int readTimeoutSeconds) {
        RestClient.Builder builder = RestClient.builder()
                .requestFactory(runtimeRequestFactory(readTimeoutSeconds));
        builder.requestInterceptor((request, body, execution) -> {
            String requestId = MDC.get(RequestIdFilter.MDC_KEY);
            if (requestId != null && !requestId.isBlank()) {
                request.getHeaders().set(RequestIdFilter.HEADER, requestId);
            }
            return execution.execute(request, body);
        });
        return builder;
    }
    @Bean
    @Primary
    public RestClient.Builder runtimeRestClientBuilder() {
        return restClientBuilder(10);
    }
    @Bean
    @Primary
    public RestClient restClient(RestClient.Builder runtimeRestClientBuilder) {
        return runtimeRestClientBuilder.build();
    }
    @Bean
    public RestClient runtimeCleanupRestClient(RestClient.Builder runtimeRestClientBuilder) {
        return runtimeRestClientBuilder.clone()
                .requestFactory(runtimeRequestFactory(30))
                .build();
    }
    public RestClient primaryTestClient() {
        return restClient(runtimeRestClientBuilder());
    }
}
