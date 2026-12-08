package com.cc01cc.p.xihe.cp.support;

import com.cc01cc.p.xihe.cp.egress.OutboundUrlPolicy;
import com.cc01cc.p.xihe.cp.egress.TestOutboundUrlPolicies;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * Integration contexts must not depend on the host resolver: a corporate/DNS-proxy sinkhole maps
 * every fixture hostname into a private range the egress policy correctly blocks. The policy
 * classification itself stays pinned by {@code OutboundUrlPolicyTest}; every other test gets the
 * same fixed public answer (loopback and literal RFC1918 addresses keep their real value).
 */
@TestConfiguration
public class TestEgressConfiguration {

    @Bean
    @Primary
    OutboundUrlPolicy testOutboundUrlPolicy(
            @Value("${cp.egress.allowed-hosts:}") String allowedHosts,
            @Value("${cp.egress.allow-loopback:false}") boolean allowLoopback,
            @Value("${cp.egress.web-fetch-allowed-hosts:}") String webFetchAllowedHosts) {
        return TestOutboundUrlPolicies.publicResolver(
                allowedHosts, allowLoopback, webFetchAllowedHosts);
    }
}
